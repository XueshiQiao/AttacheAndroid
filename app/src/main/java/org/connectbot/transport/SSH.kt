/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2007-2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.transport

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.attache.tailscale.TailscaleManager
import org.connectbot.R
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.KeyStorageType
import org.connectbot.data.entity.PortForward
import org.connectbot.data.entity.Pubkey
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.DisconnectReason
import org.connectbot.service.TerminalBridge
import org.connectbot.service.TerminalManager
import org.connectbot.service.requestBiometricAuth
import org.connectbot.service.requestBooleanPrompt
import org.connectbot.service.requestHostKeyFingerprintPrompt
import org.connectbot.service.requestStringPrompt
import org.connectbot.sshlib.AgentProvider
import org.connectbot.sshlib.AgentResult
import org.connectbot.sshlib.AgentSignatureFlags
import org.connectbot.sshlib.AgentSigningContext
import org.connectbot.sshlib.AlgorithmCategory
import org.connectbot.sshlib.AlgorithmPolicyWarning
import org.connectbot.sshlib.AuthHandler
import org.connectbot.sshlib.AuthPublicKey
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.ConnectionInfo
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyFingerprint
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PortForwarder
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig
import org.connectbot.sshlib.SshCryptoPolicy
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.SshSession
import org.connectbot.sshlib.SshSigning
import org.connectbot.sshlib.transport.IpVersion
import org.connectbot.sshlib.transport.TransportFactory
import org.connectbot.util.CryptoProviderState
import org.connectbot.util.HostConstants
import org.connectbot.util.PubkeyUtils
import org.connectbot.util.SshKeyType
import org.connectbot.util.UrlUtils
import org.connectbot.util.titleRes
import timber.log.Timber
import java.io.IOException
import java.math.BigInteger
import java.net.NoRouteToHostException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyStore
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * @author Kenny Root
 */
open class SSH : AbsTransport {

    @JvmField
    protected var compressionEnabled = false

    @Volatile
    protected var authenticated = false

    @Volatile
    protected var connected = false

    @Volatile
    protected var sessionOpen = false

    @Volatile
    private var localIpAddress: String? = null

    private val tailscaleForwarderPorts = mutableSetOf<Int>()

    @Volatile
    private var routedViaTailscale = false

    private suspend fun resolveDialEndpoint(targetHost: Host): Pair<String, Int> {
        if (TailscaleManager.shouldRouteViaTailscale(targetHost.hostname)) {
            val localPort = TailscaleManager.openForwarder(targetHost.hostname, targetHost.port)
            if (localPort > 0) {
                synchronized(tailscaleForwarderPorts) {
                    tailscaleForwarderPorts.add(localPort)
                }
                routedViaTailscale = true
                bridge?.outputLine("Routing ${targetHost.hostname}:${targetHost.port} via embedded Tailscale (tsnet)...")
                return "127.0.0.1" to localPort
            } else {
                bridge?.outputLine("Tailscale (tsnet) not ready (code $localPort); falling back to direct connection...")
            }
        }
        return targetHost.hostname to targetHost.port
    }

    @Volatile
    private var lastConnectionInfo: ConnectionInfo? = null
    private val policyDetails = ConcurrentHashMap<UUID, SshPolicyDetails>()
    private val policyClients = ConcurrentHashMap<SshClient, Host>()

    override fun getSshPolicyDetails(): List<SshPolicyDetails> = policyDetails.values.toList()

    private fun outputPolicyWarnings(currentHost: Host, warnings: List<AlgorithmPolicyWarning>) {
        warnings.forEach { warning ->
            val res = manager?.res ?: return@forEach
            bridge?.outputLine(res.getString(R.string.crypto_connection_warning, currentHost.nickname.ifBlank { currentHost.hostname }, res.getString(warning.category.titleRes()), warning.algorithm, res.getString(warning.reason.titleRes())))
        }
    }

    private fun capturePolicyWarnings(sshClient: SshClient, currentHost: Host) {
        recordPolicyWarnings(currentHost, sshClient.policyWarnings)
    }

    private fun recordPolicyWarnings(currentHost: Host, warnings: List<AlgorithmPolicyWarning>) {
        var additional = emptyList<AlgorithmPolicyWarning>()
        policyDetails.computeIfPresent(currentHost.id) { _, existing ->
            additional = warnings.distinct().filterNot { it in existing.warnings }
            existing.copy(warnings = existing.warnings + additional)
        }
        outputPolicyWarnings(currentHost, additional)
    }

    internal suspend fun resolveCryptoPolicy(currentHost: Host, dispatchers: CoroutineDispatchers): SshCryptoPolicy? = try {
        val policy = withContext(dispatchers.default) { currentHost.crypto.resolve() }
        val emptyCategory = policy.algorithms.entries.firstOrNull { it.value.isEmpty() }?.key
        val error = emptyCategory?.let { manager?.res?.getString(R.string.crypto_no_algorithms, manager?.res?.getString(it.titleRes())) ?: "No usable algorithms: $it" }
        policyDetails[currentHost.id] = SshPolicyDetails(currentHost.nickname.ifBlank { currentHost.hostname }, currentHost.crypto.preset, policy.minimumRsaBits, policy.minimumDhBits, policy.warnings, error)
        outputPolicyWarnings(currentHost, policy.warnings)
        if (error != null) {
            bridge?.outputLine(error)
            null
        } else {
            policy
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        val error = manager?.res?.getString(R.string.crypto_policy_failed, currentHost.nickname.ifBlank { currentHost.hostname }, e.message.orEmpty()) ?: e.message.orEmpty()
        policyDetails[currentHost.id] = SshPolicyDetails(currentHost.hostname, currentHost.crypto.preset, error = error)
        bridge?.outputLine(error)
        null
    }

    private fun policyHostKeyOrder(currentHost: Host, policy: SshCryptoPolicy): String {
        val names = policy.algorithms.getValue(AlgorithmCategory.HOST_KEY)
        val expression = currentHost.crypto.takeIf { it.preset == "CUSTOM" }?.hostKey
        if (expression.isNullOrBlank()) return preferredHostKeyAlgorithms(currentHost, names.joinToString(","))
        val rules = expression.split(',').map { it.trim() }
        if (rules.first().first() !in "^+-") return names.joinToString(",")
        val explicit = rules.map { it.drop(1) }.toSet()
        val inherited = names.filter { it !in explicit }
        val reordered = preferredHostKeyAlgorithms(currentHost, inherited.joinToString(",")).split(',').filter { it.isNotEmpty() }
        val prepend = rules.filter { it.startsWith('^') }.map { it.drop(1) }.filter { it in names }
        val append = rules.filter { it.startsWith('+') }.map { it.drop(1) }.filter { it in names }
        return (prepend + reordered + append).joinToString(",")
    }

    protected var client: SshClient? = null
    private var session: SshSession? = null
    private val jumpClients = mutableListOf<SshClient>()

    /** Attaché: what a file transfer needs to open a connection of its own,
     * and the transfer connections open right now, so close() ends them. */
    @Volatile
    private var transferPolicy: SshCryptoPolicy? = null
    private val transferClients = mutableSetOf<SshClient>()

    /** The Timing flow this connection's steps go to: `host:<id>`. */
    @Volatile
    private var timingKey: String? = null

    private val savedPasswordsTried = mutableSetOf<UUID>()

    // Advertised methods alone do not mean the server will accept credentials for them.
    private val credentialMethods = mutableSetOf<String>()
    private val keyUseDecisions = mutableMapOf<Pair<SshClient, TerminalManager.KeyHolder>, Boolean>()
    private var loginCancelled = false
    private var jumpFailureReason = DisconnectReason.IO_ERROR

    @Volatile
    private var outputDrained: CompletableDeferred<Unit>? = null

    @Volatile
    private var connectionLossCause: Throwable? = null

    @Volatile
    private var locallyClosed = false

    private class LoginCancelled : Exception()

    private suspend fun requestLoginPrompt(instructions: String?, prompt: String?, password: Boolean): String = try {
        bridge?.promptManager?.requestStringPrompt(instructions, prompt, password) ?: run {
            loginCancelled = true
            throw LoginCancelled()
        }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        loginCancelled = true
        throw LoginCancelled()
    }

    private var readBuffer: ByteArray? = null
    private var readBufferOffset: Int = 0

    private val portForwards = mutableListOf<PortForward>()

    protected var columns: Int = 0
    protected var rows: Int = 0

    protected var width: Int = 0
    protected var height: Int = 0

    private var useAuthAgent = HostConstants.AUTHAGENT_NO

    @Volatile
    private var agentLockPassphrase: String? = null

    private val scope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.IO +
            CoroutineExceptionHandler { _, throwable ->
                Timber.w(throwable, "Unhandled coroutine exception in SSH transport scope")
            },
    )

    constructor() : super()

    constructor(host: Host?, bridge: TerminalBridge?, manager: TerminalManager?) : super(host, bridge, manager)

    @VisibleForTesting
    fun handleAuthBanner(sourceName: String, banner: String?, languageTag: String?) {
        val trimmedBanner = banner?.trim()
        if (trimmedBanner.isNullOrEmpty()) return

        val header = manager?.res?.getString(R.string.terminal_auth_banner_header, sourceName)
            ?: "[$sourceName] Authentication message:"
        bridge?.outputLine(header)
        bridge?.outputLine(trimmedBanner)

        val urls = UrlUtils.extractUrls(trimmedBanner)
        if (urls.isNotEmpty()) {
            bridge?.enqueueAuthBanner(sourceName, trimmedBanner, urls, languageTag)
        }
    }

    private fun Host.authBannerSourceName(): String {
        if (nickname.isNotBlank()) return nickname

        val userPrefix = username.takeIf { it.isNotBlank() }?.let { "$it@" } ?: ""
        return if (port == DEFAULT_PORT) {
            "$userPrefix$hostname"
        } else {
            "$userPrefix$hostname:$port"
        }
    }

    internal fun preferredHostKeyAlgorithms(currentHost: Host, supported: String): String {
        val known = manager?.hostRepository?.getHostKeyAlgorithmsForHostBlocking(currentHost.id).orEmpty().toSet()
        // Keep the library's security policy and relative preference within each group.
        // Other algorithms must remain enabled so authenticated host key updates can learn them.
        return supported.split(',').sortedBy { it !in known }.joinToString(",")
    }

    inner class ConnectBotHostKeyVerifier(private val verifyHost: Host? = host) : HostKeyVerifier {
        override suspend fun verify(key: org.connectbot.sshlib.PublicKey): Boolean {
            val hostId = verifyHost?.id ?: return false
            val knownHostsList = manager?.hostRepository?.getKnownHostsForHostBlocking(hostId) ?: emptyList()

            val serverHostKeyAlgorithm = key.type
            val serverHostKey = key.encoded
            val hostname = verifyHost.hostname
            val port = verifyHost.port

            val algorithmName = getKeyType(serverHostKeyAlgorithm)
            val sha256 = KeyFingerprint.sha256(serverHostKey)
            val md5 = KeyFingerprint.md5(serverHostKey)
            val fingerprint = buildString {
                append("\nMD5:")
                append(md5)
                append("\n")
                append(sha256)
            }

            val matchingKey = knownHostsList.find {
                it.hostKeyAlgo == serverHostKeyAlgorithm && it.hostKey.contentEquals(serverHostKey)
            }

            return if (matchingKey != null) {
                bridge?.outputLine(manager?.res?.getString(R.string.terminal_sucess, algorithmName, fingerprint))
                true
            } else if (knownHostsList.none { it.hostKeyAlgo == serverHostKeyAlgorithm }) {
                // New key
                bridge?.outputLine(manager?.res?.getString(R.string.host_authenticity_warning, hostname))
                bridge?.outputLine(manager?.res?.getString(R.string.host_fingerprint, algorithmName, fingerprint))

                val keySize = getKeySizeFromAlgorithm(serverHostKeyAlgorithm, serverHostKey)
                val randomArt = KeyFingerprint.randomArt(
                    serverHostKey,
                    algorithmName ?: "UNKNOWN",
                    keySize,
                )
                val bubblebabble = KeyFingerprint.bubblebabble(serverHostKey)

                val result = bridge?.requestHostKeyFingerprintPrompt(
                    hostname = hostname,
                    keyType = algorithmName ?: "UNKNOWN",
                    keySize = keySize,
                    serverHostKey = serverHostKey,
                    randomArt = randomArt,
                    bubblebabble = bubblebabble,
                    sha256 = sha256,
                    md5 = md5,
                )

                if (result == null) {
                    return false
                }
                if (result) {
                    verifyHost.let {
                        manager?.hostRepository?.saveKnownHostBlocking(it, hostname, port, serverHostKeyAlgorithm, serverHostKey)
                    }
                }
                result
            } else {
                // Key has changed
                val header = String.format(
                    "@   %s   @",
                    manager?.res?.getString(R.string.host_verification_failure_warning_header),
                )
                val atsigns = CharArray(header.length) { '@' }
                val border = String(atsigns)

                bridge?.outputLine(border)
                bridge?.outputLine(header)
                bridge?.outputLine(border)
                bridge?.outputLine(manager?.res?.getString(R.string.host_verification_failure_warning))
                bridge?.outputLine(
                    String.format(
                        manager?.res?.getString(R.string.host_fingerprint) ?: "",
                        algorithmName,
                        fingerprint,
                    ),
                )

                val result = bridge?.requestBooleanPrompt(
                    null,
                    manager?.res?.getString(R.string.prompt_continue_connecting) ?: "",
                )
                if (result != null && result) {
                    verifyHost.let {
                        manager?.hostRepository?.saveKnownHostBlocking(it, hostname, port, serverHostKeyAlgorithm, serverHostKey)
                    }
                    true
                } else {
                    false
                }
            }
        }

        override suspend fun addKeys(keys: List<org.connectbot.sshlib.PublicKey>) {
            val currentHost = verifyHost ?: return
            for (key in keys) {
                manager?.hostRepository?.saveKnownHostBlocking(
                    currentHost,
                    currentHost.hostname,
                    currentHost.port,
                    key.type,
                    key.encoded,
                )
            }
        }

        override suspend fun removeKeys(keys: List<org.connectbot.sshlib.PublicKey>) {
            val hostId = verifyHost?.id ?: return
            for (key in keys) {
                manager?.hostRepository?.removeKnownHostBlocking(hostId, key.type, key.encoded)
            }
        }
    }

    internal open suspend fun authenticate(): AuthResult? {
        credentialMethods.clear()
        if (host?.username.isNullOrEmpty()) {
            val username = requestLoginPrompt(
                null,
                manager?.res?.getString(R.string.prompt_username),
                false,
            )
            if (username.isEmpty()) {
                bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_fail))
                loginCancelled = true
                throw LoginCancelled()
            }
            host = host?.copy(username = username)
        }

        val currentHost = host ?: return null
        val authBannerSourceName = currentHost.authBannerSourceName()
        var keyboardInteractiveStarted = false

        val loadedKeys = manager?.loadedKeypairs?.entries?.sortedBy { it.key }?.map { it.key to it.value }.orEmpty()
        val result = try {
            client?.authenticate(
                currentHost.username,
                object : AuthHandler {
                    private var uncachedKey: UncachedAuthenticationKey? = null

                    override suspend fun onAuthMethodsAvailable(methods: Set<String>) {
                        bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth))
                    }

                    override suspend fun onPublicKeysNeeded(): List<AuthPublicKey> {
                        val pubkeyId = currentHost.pubkeyId
                        if (pubkeyId == HostConstants.PUBKEYID_NEVER) return emptyList()

                        val keys = mutableListOf<AuthPublicKey>()

                        if (pubkeyId == HostConstants.PUBKEYID_ANY) {
                            bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_pubkey_any))
                            loadedKeys.forEach { entry ->
                                val keyPair = entry.second.pair ?: return@forEach
                                try {
                                    if (preparePublicKeyAuthentication(client, keyPair)) {
                                        keys.add(SshSigning.encodePublicKey(keyPair))
                                    }
                                } catch (e: Exception) {
                                    Timber.d(e, "Could not encode public key: ${entry.first}")
                                }
                            }
                        } else {
                            bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_pubkey_specific))
                            val pubkey = manager?.pubkeyRepository?.getByIdBlocking(pubkeyId)
                            if (pubkey == null) {
                                bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_pubkey_invalid))
                            } else {
                                val pair = getAuthenticationKey(pubkey)
                                if (pair != null) {
                                    uncachedKey = uncachedAuthenticationKey(pubkey, pair)
                                    try {
                                        if (preparePublicKeyAuthentication(client, pair)) {
                                            keys.add(SshSigning.encodePublicKey(pair))
                                        }
                                    } catch (e: Exception) {
                                        Timber.d(e, "Could not encode public key: ${pubkey.nickname}")
                                    }
                                }
                            }
                        }

                        return keys
                    }

                    override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray? {
                        val keyPair = confirmedAuthenticationKey(client, key, uncachedKey) ?: return null
                        return try {
                            SshSigning.signWithKeyPair(key.algorithmName, keyPair, dataToSign)
                        } catch (e: Exception) {
                            val cause = e.cause ?: e
                            val isKeyInvalidated = cause is KeyPermanentlyInvalidatedException ||
                                cause is UserNotAuthenticatedException ||
                                e is KeyPermanentlyInvalidatedException ||
                                e is UserNotAuthenticatedException
                            if (isKeyInvalidated) {
                                val nickname = findKeyNicknameForPublicKey(key)
                                val message = manager?.res?.getString(R.string.terminal_auth_biometric_invalidated, nickname)
                                    ?: "Biometric key has been invalidated."
                                Timber.e(e, message)
                                bridge?.outputLine(message)
                            } else {
                                Timber.e(e, "Signature request failed")
                            }
                            null
                        }
                    }

                    override suspend fun onKeyboardInteractivePrompt(
                        name: String,
                        instruction: String,
                        prompts: List<KeyboardInteractiveCallback.Prompt>,
                    ): List<String>? {
                        if (!keyboardInteractiveStarted) {
                            keyboardInteractiveStarted = true
                            bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_ki))
                        }
                        return prompts.map { prompt ->
                            credentialMethods.add("keyboard-interactive")
                            val isPassword = !prompt.echo

                            if (isPassword && currentHost.id !in savedPasswordsTried) {
                                val savedPassword = manager?.securePasswordStorage?.getPassword(currentHost.id)
                                if (savedPassword != null) {
                                    savedPasswordsTried.add(currentHost.id)
                                    bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_saved_password))
                                    return@map savedPassword
                                }
                            }

                            requestLoginPrompt(instruction, prompt.text, isPassword)
                        }
                    }

                    override suspend fun onPasswordNeeded(): String? {
                        credentialMethods.add("password")
                        val savedPassword = manager?.securePasswordStorage?.getPassword(currentHost.id)
                        if (savedPassword != null && currentHost.id !in savedPasswordsTried) {
                            savedPasswordsTried.add(currentHost.id)
                            bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_saved_password))
                            return savedPassword
                        }

                        bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_pass))
                        return requestLoginPrompt(
                            null,
                            manager?.res?.getString(R.string.prompt_password),
                            true,
                        )
                    }

                    override suspend fun onBanner(message: String) {
                        handleAuthBanner(authBannerSourceName, message, null)
                    }
                },
            )
        } finally {
            bridge?.dismissAuthBannersFrom(authBannerSourceName)
        }

        currentCoroutineContext().ensureActive()
        if (loginCancelled) throw LoginCancelled()
        if (result is AuthResult.Success) {
            bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_success))
        }
        outputAuthResult(result)
        return result
    }

    private fun outputAuthResult(result: AuthResult?) {
        when (result) {
            is AuthResult.Error -> bridge?.outputLine(result.message)

            is AuthResult.Failure -> {
                bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_fail))
                Timber.d("Authentication failed; allowed methods: ${result.allowedMethods}")
            }

            else -> Unit
        }
    }

    private class UncachedAuthenticationKey(val holder: TerminalManager.KeyHolder) {
        var approved: Boolean? = null
    }

    private fun uncachedAuthenticationKey(pubkey: Pubkey, pair: KeyPair): UncachedAuthenticationKey? {
        if (manager?.loadedKeypairs?.get(pubkey.nickname)?.pair === pair) return null
        // Remember-unlocked-keys can be disabled. Keep this key only in the auth handler.
        return UncachedAuthenticationKey(
            TerminalManager.KeyHolder().apply {
                this.pubkey = pubkey
                this.pair = pair
            },
        )
    }

    private suspend fun confirmedAuthenticationKey(
        authClient: SshClient?,
        key: AuthPublicKey,
        uncachedKey: UncachedAuthenticationKey? = null,
    ): KeyPair? {
        authClient ?: return null
        fun matches(holder: TerminalManager.KeyHolder): Boolean {
            val pair = holder.pair ?: return false
            return runCatching { SshSigning.encodePublicKey(pair).publicKeyBlob.contentEquals(key.publicKeyBlob) }
                .getOrDefault(false)
        }
        val entry = manager?.loadedKeypairs?.entries?.firstOrNull { matches(it.value) }
        val holder = entry?.value ?: uncachedKey?.holder?.takeIf(::matches)
        if (holder == null) {
            Timber.w("Cannot sign public-key authentication request: offered key is no longer available")
            return null
        }
        if (holder.pubkey?.confirmation == true) {
            suspend fun requestApproval(): Boolean = bridge?.promptManager?.requestBooleanPrompt(
                null,
                manager?.res?.getString(R.string.prompt_allow_agent_to_use_key, holder.pubkey?.nickname).orEmpty(),
            ) ?: false
            val approved = if (entry == null) {
                uncachedKey?.approved ?: requestApproval().also { uncachedKey?.approved = it }
            } else {
                keyUseDecisions.getOrPut(authClient to holder) { requestApproval() }
            }
            if (!approved) return null
        }
        // A key can be unloaded while the user is deciding whether to use it.
        if (entry != null && manager?.loadedKeypairs?.get(entry.key) !== holder) return null
        return holder.pair
    }

    private fun findKeyNicknameForPublicKey(key: AuthPublicKey): String? {
        manager?.loadedKeypairs?.entries?.forEach { entry ->
            val pair = entry.value.pair ?: return@forEach
            try {
                val encoded = SshSigning.encodePublicKey(pair)
                if (encoded.publicKeyBlob.contentEquals(key.publicKeyBlob)) {
                    return entry.key
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun getAuthenticationKey(pubkey: Pubkey): KeyPair? = try {
        getOrUnlockKey(pubkey)
    } catch (e: LoginCancelled) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w(e, "Unable to unlock public key '%s'", pubkey.nickname)
        bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_pubkey_fail, pubkey.nickname))
        null
    }

    private fun getOrUnlockKey(pubkey: Pubkey): KeyPair? {
        if (manager?.isKeyLoaded(pubkey.nickname) == true) {
            Timber.d("Found unlocked key '%s' already in-memory", pubkey.nickname)
            return manager?.getKey(pubkey.nickname)
        }

        if (pubkey.storageType == KeyStorageType.ANDROID_KEYSTORE) {
            val keystoreAlias = pubkey.keystoreAlias
            if (keystoreAlias == null) {
                val message = String.format("Keystore alias missing for key '%s'. Authentication failed.", pubkey.nickname)
                Timber.e(message)
                bridge?.outputLine(message)
                return null
            }

            bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_biometric, pubkey.nickname))

            val biometricSuccess = bridge?.requestBiometricAuth(pubkey.nickname, keystoreAlias) ?: false
            if (!biometricSuccess) {
                val message = String.format("Biometric authentication failed for key '%s'.", pubkey.nickname)
                Timber.e(message)
                bridge?.outputLine(message)
                return null
            }

            return try {
                val keyStore = KeyStore.getInstance("AndroidKeyStore")
                keyStore.load(null)
                val publicKey = keyStore.getCertificate(keystoreAlias)?.publicKey
                val privateKey = keyStore.getKey(keystoreAlias, null) as? PrivateKey

                if (publicKey == null || privateKey == null) {
                    val message = String.format("Failed to load key '%s' from Keystore.", pubkey.nickname)
                    Timber.e(message)
                    bridge?.outputLine(message)
                    return null
                }

                val pair = KeyPair(publicKey, privateKey)
                when (val result = manager?.addBiometricKey(pubkey, keystoreAlias, publicKey)) {
                    is TerminalManager.BiometricKeyResult.Success -> {
                        Timber.d("Unlocked biometric key '%s'", pubkey.nickname)
                        pair
                    }

                    is TerminalManager.BiometricKeyResult.KeyInvalidated -> {
                        bridge?.outputLine(result.message)
                        null
                    }

                    is TerminalManager.BiometricKeyResult.Error -> {
                        bridge?.outputLine(result.message)
                        null
                    }

                    null -> {
                        val message = String.format("Failed to add biometric key '%s' to cache.", pubkey.nickname)
                        Timber.e(message)
                        bridge?.outputLine(message)
                        null
                    }
                }
            } catch (e: Exception) {
                val message = String.format("Failed to load biometric key '%s': %s", pubkey.nickname, e.message)
                Timber.e(e, message)
                bridge?.outputLine(message)
                null
            }
        }

        var password: String? = null
        if (pubkey.encrypted) {
            password = bridge?.requestStringPrompt(
                null,
                manager?.res?.getString(R.string.prompt_pubkey_password, pubkey.nickname),
                true,
            )

            if (password == null) {
                throw LoginCancelled()
            }
        }

        val pair = if (pubkey.type == "IMPORTED") {
            val privateKey = pubkey.privateKey ?: return null
            SshKeys.decodePemPrivateKey(String(privateKey, StandardCharsets.UTF_8), password)
        } else {
            val privateKey = pubkey.privateKey ?: return null
            val privKey = try {
                PubkeyUtils.decodePrivate(privateKey, pubkey.type, password)
            } catch (e: Exception) {
                val message = String.format("Bad password for key '%s'. Authentication failed.", pubkey.nickname)
                Timber.e(e, message)
                bridge?.outputLine(message)
                return null
            }

            if (privKey == null) {
                val message = String.format("Failed to decode private key '%s'. Authentication failed.", pubkey.nickname)
                Timber.e(message)
                bridge?.outputLine(message)
                return null
            }

            val pubKey = PubkeyUtils.decodePublic(pubkey.publicKey, pubkey.type)

            KeyPair(pubKey, privKey).also {
                Timber.d("Unlocked key %s", PubkeyUtils.formatKey(pubKey))
            }
        }

        Timber.d("Unlocked key '%s'", pubkey.nickname)

        manager?.addKey(pubkey, pair)

        return pair
    }

    /** Attaché trial: the control channel this connection opened, if any.
     * Guarded by [tmuxLock] together with [locallyClosed], so a channel that
     * finishes opening after close() is closed rather than published. */
    private val tmuxLock = Any()
    private var tmuxControl: org.attache.tmux.TmuxControl? = null
    private var tmuxStart: Job? = null

    /** Attaché trial: a second channel on the same connection, running
     * `tmux -C`, beside the shell channel the terminal draws from. */
    private fun startTmuxControl(target: org.attache.tmux.TmuxTrial.Target) {
        val job = scope.launch {
            var channel: org.connectbot.sshlib.SshSession? = null
            try {
                channel = client?.openSession() ?: return@launch
                timingKey?.let { org.attache.link.Timing.mark(it, "tmux -C: channel open") }
                val accepted = channel.requestExec(org.attache.tmux.TmuxTrial.controlCommand(target))
                timingKey?.let { org.attache.link.Timing.mark(it, "tmux -C: attach started") }
                if (!accepted) {
                    Timber.w("tmux -C exec rejected")
                    return@launch
                }
                val currentBridge = bridge
                val control = org.attache.tmux.TmuxControl(
                    channel,
                    scope,
                    onEnded = { ended ->
                        synchronized(tmuxLock) { if (tmuxControl === ended) tmuxControl = null }
                        // Only this connection's own control is cleared: an old
                        // connection closing late must not take down the one a
                        // reconnect has just published on the same bridge.
                        currentBridge?.tmuxControl?.compareAndSet(ended, null)
                    },
                    exec = { command -> runOnce(command) },
                    stream = { command, onChunk -> streamOnce(command, onChunk) },
                    upload = { source, onProgress -> uploadFile(source, onProgress) },
                    download = { remotePath, output, onProgress -> downloadFile(remotePath, output, onProgress) },
                    tmuxSocket = target.socket,
                    hostChannel = { command, block -> mainChannel(command, block) },
                    sftp = { command -> sftpChannel(command) },
                    side = { command, block -> sideChannel(command, block) },
                    appContext = manager?.applicationContext,
                    hostKey = host?.id?.toString(),
                    routePath = {
                        if (!routedViaTailscale) "no tailscale" else host?.hostname?.let { TailscaleManager.pathTo(it) }
                    },
                )
                synchronized(tmuxLock) {
                    if (locallyClosed) return@launch
                    tmuxControl = control
                    channel = null
                    // Published under the lock, so a close() can only come
                    // after it — and then clears it through onEnded.
                    currentBridge?.tmuxControl?.value = control
                }
                control.start()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Timber.e(e, "Could not open the tmux control channel")
            } finally {
                channel?.close()
            }
        }
        synchronized(tmuxLock) { tmuxStart = job }
    }

    /** Attaché trial: one command on a channel of its own, its stdout. */
    private suspend fun runOnce(command: String): String? {
        val channel = client?.openSession() ?: return null
        org.attache.link.timingStep("channel open")
        return try {
            if (!channel.requestExec(command)) return null
            org.attache.link.timingStep("command started")
            val out = java.io.ByteArrayOutputStream()
            for (chunk in channel.stdout) {
                if (out.size() == 0) org.attache.link.timingStep("first bytes")
                out.write(chunk)
            }
            org.attache.link.timingStep("command done")
            out.toString(Charsets.UTF_8.name())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "exec failed: %s", command)
            null
        } finally {
            channel.close()
        }
    }

    /**
     * Attaché chat mode: runs [command] on its own exec channel and hands each
     * stdout chunk to [onChunk] as it arrives, until the command exits or the
     * caller is cancelled. False when the channel could not be opened.
     *
     * stderr is drained, not ignored: the follower's watchdog writes a byte
     * there every few seconds for as long as it runs, and an undrained
     * channel is a buffer that only ever grows.
     */
    private suspend fun streamOnce(command: String, onChunk: suspend (ByteArray) -> Unit): Boolean {
        val channel = client?.openSession() ?: return false
        org.attache.link.timingStep("channel open")
        return try {
            if (!channel.requestExec(command)) return false
            org.attache.link.timingStep("command started")
            kotlinx.coroutines.coroutineScope {
                val drain = launch { for (ignored in channel.stderr) Unit }
                var first = true
                for (chunk in channel.stdout) {
                    if (first) org.attache.link.timingStep("first bytes")
                    first = false
                    onChunk(chunk)
                }
                drain.cancel()
            }
            true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "stream failed")
            false
        } finally {
            channel.close()
        }
    }

    /**
     * Attaché: runs [block] on a second SSH connection to the same host, closed
     * afterwards; null when one could not be opened. A file never comes down
     * the connection the rail and the chat use: every channel on a connection
     * shares one TCP stream, and sshlib lets the server run 2 MB ahead on each
     * channel, so a download put up to 2 MB of file in front of every agent
     * list update and every tmux reply — over a relay of a few Mbit/s, seconds
     * of nothing per round trip, and a list that stayed blank.
     *
     * It goes the same way the main connection went (the same last jump host,
     * or a tsnet forwarder of its own) and signs in only with what the main
     * connection already holds: keys still loaded, the saved password. It
     * never prompts, because a download in the background is no reason to ask
     * for a passphrase, and a key marked for confirmation is not used at all.
     */
    /**
     * Opens and signs in a second connection to this host: the same way the
     * main one went (its last jump host, or a tsnet forwarder of its own),
     * only the keys already loaded or the saved password, never asking.
     * Null when it could not; the forwarder port is freed by whoever holds it.
     */
    private suspend fun openTransferClient(): Pair<SshClient, Int>? {
        val currentHost = host ?: return null
        val policy = transferPolicy ?: return null
        if (!authenticated) return null
        val lastJump = synchronized(jumpClients) { jumpClients.lastOrNull() }
        val forwarderPort = if (lastJump == null && routedViaTailscale) {
            TailscaleManager.openForwarder(currentHost.hostname, currentHost.port).also { if (it <= 0) return null }
        } else {
            0
        }
        val config = SshClientConfig {
            handshakeTimeoutMs = TRANSFER_HANDSHAKE_TIMEOUT_MS
            cryptoPolicy(policy)
            when {
                lastJump != null -> this.transportFactory = lastJump.openDirectTcpipTransport(currentHost.hostname, currentHost.port)

                forwarderPort > 0 -> {
                    this.host = "127.0.0.1"
                    this.port = forwarderPort
                }

                else -> {
                    this.host = currentHost.hostname
                    this.port = currentHost.port
                }
            }
            this.hostKeyAlgorithms = policyHostKeyOrder(currentHost, policy)
            this.hostKeyVerifier = TransferHostKeyVerifier(currentHost)
            this.enableCompression = compressionEnabled
            this.ipVersion = if (forwarderPort > 0) IpVersion.IPV4_ONLY else parseIpVersion(currentHost.ipVersion, currentHost.hostname)
            // The second connection lives as long as the main one; a NAT or
            // relay that dropped it silently is found out by this, not by
            // the next file minutes later.
            this.keepAliveIntervalMs = 30_000L
        }
        val transfer = SshClient(config)
        synchronized(transferClients) { transferClients.add(transfer) }
        var ok = false
        try {
            if (transfer.connect() !is ConnectResult.Success) {
                Timber.w("transfer connection to %s failed", currentHost.hostname)
                return null
            }
            val auth = transfer.authenticate(currentHost.username, TransferAuth(transfer, currentHost))
            if (auth !is AuthResult.Success) {
                Timber.w("transfer connection to %s could not sign in: %s", currentHost.hostname, auth)
                return null
            }
            ok = true
            return transfer to forwarderPort
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "transfer connection to %s failed", currentHost.hostname)
            return null
        } finally {
            if (!ok) {
                synchronized(transferClients) { transferClients.remove(transfer) }
                withContext(NonCancellable) { runCatching { transfer.disconnect() } }
                if (forwarderPort > 0) TailscaleManager.closeForwarder(forwarderPort)
            }
        }
    }

    /** [block] on a second connection of its own, closed after. */
    private suspend fun <T> withTransferConnection(block: suspend (SshClient) -> T): T? {
        val (transfer, forwarderPort) = openTransferClient() ?: return null
        return try {
            block(transfer)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "transfer connection failed")
            null
        } finally {
            synchronized(transferClients) { transferClients.remove(transfer) }
            withContext(NonCancellable) { runCatching { transfer.disconnect() } }
            if (forwarderPort > 0) TailscaleManager.closeForwarder(forwarderPort)
        }
    }

    private val sideLock = kotlinx.coroutines.sync.Mutex()

    @Volatile
    private var sideClient: SshClient? = null

    /**
     * The second connection, opened once and kept (docs/phone-connection.md,
     * "The second connection"): the device link and every file go on
     * channels of it, so a file no longer opens a connection of its own and
     * no longer shares the chat's. Opened again when it has dropped; closed
     * with the main one (its client is among [transferClients], its
     * forwarder among [tailscaleForwarderPorts]).
     */
    private suspend fun side(): SshClient? = sideLock.withLock {
        sideClient?.takeIf { it.isAuthenticated }?.let { return@withLock it }
        sideClient?.let { old ->
            synchronized(transferClients) { transferClients.remove(old) }
            withContext(NonCancellable) { runCatching { old.disconnect() } }
        }
        sideClient = null
        if (locallyClosed) return@withLock null
        val (client, forwarderPort) = openTransferClient() ?: return@withLock null
        if (forwarderPort > 0) synchronized(tailscaleForwarderPorts) { tailscaleForwarderPorts.add(forwarderPort) }
        org.attache.link.timingStep("second connection opened")
        sideClient = client
        client
    }

    /**
     * An SFTP session on the second connection: `command` (attache-host's
     * `sftp`) run on a channel of it, spoken to by our own client
     * ([org.attache.tmux.SftpChannel]). Null when it could not be had.
     */
    private suspend fun sftpChannel(command: String): org.attache.tmux.SftpChannel? {
        val session = side()?.openSession() ?: return null
        org.attache.link.timingStep("sftp channel open")
        return try {
            if (!session.requestExec(command)) {
                session.close()
                return null
            }
            // An undrained stderr is a buffer that only grows.
            val drain = scope.launch { for (ignored in session.stderr) Unit }
            org.attache.tmux.SftpChannel.start(session.stdout, { bytes -> session.write(bytes) }, onClose = {
                drain.cancel()
                session.close()
            }).also { org.attache.link.timingStep("sftp ready") }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "sftp did not start")
            session.close()
            null
        }
    }

    /**
     * Attaché: runs [command] on a channel of this connection for as long as
     * [block] runs: the daemon link (org.attache.link.HostLink), the chat
     * mode's one channel. False when the channel could not be opened.
     */
    private suspend fun mainChannel(
        command: String,
        block: suspend (ReceiveChannel<ByteArray>, suspend (ByteArray) -> Unit, () -> String) -> Unit,
    ): Boolean {
        val session = client?.openSession() ?: return false
        org.attache.link.timingStep("channel open")
        return try {
            if (!session.requestExec(command)) return false
            org.attache.link.timingStep("command started")
            val err = StringBuilder()
            kotlinx.coroutines.coroutineScope {
                val drain = launch {
                    for (chunk in session.stderr) synchronized(err) { if (err.length < 4096) err.append(chunk.toString(Charsets.UTF_8)) }
                }
                block(session.stdout, { bytes -> session.write(bytes) }, { synchronized(err) { err.toString() } })
                drain.cancel()
            }
            true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "daemon link channel failed")
            false
        } finally {
            session.close()
        }
    }

    /**
     * Attaché: runs [command] on a channel of a second connection to this
     * host (opened as [withTransferConnection] opens one), for as long as
     * [block] runs; the device link (org.attache.link) lives here, out of
     * the way of the chat's channels. False when it could not be opened.
     */
    private suspend fun sideChannel(
        command: String,
        block: suspend (ReceiveChannel<ByteArray>, suspend (ByteArray) -> Unit, () -> String) -> Unit,
    ): Boolean {
        val session = side()?.openSession() ?: return false
        return try {
            if (!session.requestExec(command)) return false
            val err = StringBuilder()
            kotlinx.coroutines.coroutineScope {
                val drain = launch {
                    for (chunk in session.stderr) synchronized(err) { if (err.length < 4096) err.append(chunk.toString(Charsets.UTF_8)) }
                }
                block(session.stdout, { bytes -> session.write(bytes) }, { synchronized(err) { err.toString() } })
                drain.cancel()
            }
            true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "second connection channel failed")
            false
        } finally {
            session.close()
        }
    }

    /** A transfer connection accepts only a host key already saved for this
     * host, and says nothing either way: the main connection is the one that
     * shows fingerprints and asks, and it has just done so. */
    private inner class TransferHostKeyVerifier(private val verifyHost: Host) : HostKeyVerifier {
        override suspend fun verify(key: org.connectbot.sshlib.PublicKey): Boolean = manager?.hostRepository?.getKnownHostsForHostBlocking(verifyHost.id).orEmpty()
            .any { it.hostKeyAlgo == key.type && it.hostKey.contentEquals(key.encoded) }
    }

    /** Signs a transfer connection in with what is already at hand, asking nothing. */
    private inner class TransferAuth(private val transfer: SshClient, private val currentHost: Host) : AuthHandler {
        private fun usableKeys(): List<KeyPair> {
            val pubkeyId = currentHost.pubkeyId
            if (pubkeyId == HostConstants.PUBKEYID_NEVER) return emptyList()
            return manager?.loadedKeypairs?.values.orEmpty()
                .filter { holder ->
                    holder.pubkey?.confirmation != true &&
                        (pubkeyId == HostConstants.PUBKEYID_ANY || holder.pubkey?.id == pubkeyId)
                }
                .mapNotNull { it.pair }
        }

        override suspend fun onPublicKeysNeeded(): List<AuthPublicKey> = usableKeys().mapNotNull { pair ->
            runCatching {
                if (preparePublicKeyAuthentication(transfer, pair)) SshSigning.encodePublicKey(pair) else null
            }.getOrNull()
        }

        override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray? {
            val pair = usableKeys().firstOrNull { pair ->
                runCatching { SshSigning.encodePublicKey(pair).publicKeyBlob.contentEquals(key.publicKeyBlob) }.getOrDefault(false)
            } ?: return null
            return runCatching { SshSigning.signWithKeyPair(key.algorithmName, pair, dataToSign) }.getOrNull()
        }

        override suspend fun onKeyboardInteractivePrompt(
            name: String,
            instruction: String,
            prompts: List<KeyboardInteractiveCallback.Prompt>,
        ): List<String>? {
            val saved = manager?.securePasswordStorage?.getPassword(currentHost.id) ?: return null
            if (prompts.any { it.echo }) return null
            return prompts.map { saved }
        }

        override suspend fun onPasswordNeeded(): String? = manager?.securePasswordStorage?.getPassword(currentHost.id)
    }

    /**
     * Attaché trial: stream a remote file over a dedicated SSH exec channel into [output]
     * with real-time byte progress. First line emitted is `SIZE:<bytes>\n` or `ERR:<reason>\n`.
     */
    private suspend fun downloadFile(
        remotePath: String,
        output: java.io.OutputStream,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Boolean {
        val trimmed = remotePath.trim()
        if (trimmed.isEmpty()) return false
        val quoted = "'" + trimmed.replace("'", "'\"'\"'") + "'"
        val command = "P=$quoted; case \"\$P\" in \"~\"/*) P=\"\$HOME/\${P#~/}\" ;; esac; " +
            "if [ ! -f \"\$P\" ]; then echo \"ERR:NOT_FOUND\"; exit 1; fi; " +
            "SIZE=\$(wc -c < \"\$P\" | tr -d ' \\t\\r\\n'); echo \"SIZE:\$SIZE\"; cat \"\$P\""
        val timing = "recv:$trimmed"
        org.attache.link.Timing.mark(timing, "transfer connection: opening")
        return withTransferConnection { transfer ->
            org.attache.link.Timing.mark(timing, "transfer connection: signed in")
            pullFile(transfer, trimmed, command, output, onProgress)
        } ?: false
    }

    private suspend fun pullFile(
        transfer: SshClient,
        trimmed: String,
        command: String,
        output: java.io.OutputStream,
        onProgress: (Long, Long) -> Unit,
    ): Boolean {
        val channel = transfer.openSession() ?: return false
        return try {
            if (!channel.requestExec(command)) return false
            var headerParsed = false
            var totalBytes = -1L
            var downloaded = 0L
            val headerBuf = java.io.ByteArrayOutputStream()
            for (chunk in channel.stdout) {
                currentCoroutineContext().ensureActive()
                if (!headerParsed) {
                    val nlIdx = chunk.indexOf('\n'.code.toByte())
                    if (nlIdx < 0) {
                        headerBuf.write(chunk)
                        if (headerBuf.size() > 1024) return false
                        continue
                    }
                    headerBuf.write(chunk, 0, nlIdx)
                    val headerLine = headerBuf.toString(Charsets.UTF_8.name()).trim()
                    if (!headerLine.startsWith("SIZE:")) {
                        Timber.w("downloadFile remote error for %s: %s", trimmed, headerLine)
                        return false
                    }
                    totalBytes = headerLine.removePrefix("SIZE:").trim().toLongOrNull() ?: return false
                    headerParsed = true
                    org.attache.link.Timing.mark("recv:$trimmed", "first bytes (size known)")
                    onProgress(0L, totalBytes)
                    val remaining = chunk.size - (nlIdx + 1)
                    if (remaining > 0) {
                        output.write(chunk, nlIdx + 1, remaining)
                        downloaded += remaining
                        onProgress(downloaded, totalBytes)
                    }
                } else {
                    output.write(chunk)
                    downloaded += chunk.size
                    onProgress(downloaded, totalBytes)
                }
            }
            output.flush()
            headerParsed && totalBytes >= 0L && downloaded == totalBytes
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "downloadFile failed: %s", trimmed)
            false
        } finally {
            channel.close()
        }
    }

    /**
     * Streams a picked file to `/tmp/attache-<timestamp>-<4hex>-<name>` on the
     * remote host, reading it a chunk at a time so a large video never has to
     * fit in memory. The host acknowledges every write, which is both the
     * progress shown and the brake that keeps a slow relay from buffering the
     * whole file on the phone.
     */
    private suspend fun uploadFile(
        source: org.attache.tmux.UploadSource,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): String? {
        // The name was made safe by safeRemoteName; checked again here
        // because it goes into a single-quoted shell word.
        val name = source.remoteName.takeIf { n -> n.isNotEmpty() && n.none { it == '\'' || it == '/' || it.isISOControl() } } ?: "file"
        val total = source.size
        val ts = System.currentTimeMillis()
        val rand = "%04x".format(kotlin.random.Random.nextInt(0x10000))
        val remotePath = "/tmp/attache-$ts-$rand-$name"
        val command = "if command -v perl >/dev/null 2>&1; then " +
            "perl -e '\$|=1; open(F,\">\",\$ARGV[0]) or exit 1; \$t=0; " +
            "while((\$n=sysread(STDIN,\$b,8192))>0){ syswrite(F,\$b)==\$n or exit 1; \$t+=\$n; print \"\$t\\n\"; } " +
            "close(F) or exit 1; print \"DONE:\$t\\n\"' '$remotePath'; " +
            "else cat > '$remotePath' && echo \"DONE:\$(wc -c < '$remotePath')\"; fi"
        val input = try {
            source.open()
        } catch (e: Exception) {
            Timber.w(e, "uploadFile could not open the picked file")
            null
        } ?: return null
        val channel = client?.openSession() ?: return null.also { input.close() }
        org.attache.link.timingStep("channel open")
        var completed = false

        // What the progress bar is measured against: the size the provider
        // gave, or, when it gave none, a bar that only says "going".
        fun report(done: Long) = onProgress(if (total > 0) done.coerceIn(0L, total) else done, total)
        return try {
            if (!channel.requestExec(command)) return null
            org.attache.link.timingStep("command started")
            report(0L)
            val confirmedBytes = java.util.concurrent.atomic.AtomicLong(0L)
            val doneBytes = CompletableDeferred<Long?>()
            val readerJob = scope.launch {
                val lineBuf = StringBuilder()
                try {
                    for (chunk in channel.stdout) {
                        lineBuf.append(chunk.toString(Charsets.UTF_8))
                        var nl = lineBuf.indexOf('\n')
                        while (nl >= 0) {
                            val line = lineBuf.substring(0, nl).trim()
                            lineBuf.delete(0, nl + 1)
                            if (line.startsWith("DONE:")) {
                                doneBytes.complete(line.removePrefix("DONE:").trim().toLongOrNull())
                            } else {
                                line.toLongOrNull()?.let { acked ->
                                    confirmedBytes.set(acked)
                                    report(acked)
                                }
                            }
                            nl = lineBuf.indexOf('\n')
                        }
                    }
                    if (!doneBytes.isCompleted) {
                        val tail = lineBuf.toString().trim()
                        if (tail.startsWith("DONE:")) {
                            doneBytes.complete(tail.removePrefix("DONE:").trim().toLongOrNull())
                        } else {
                            doneBytes.complete(confirmedBytes.get().takeIf { it > 0L })
                        }
                    }
                } catch (_: Exception) {
                    if (!doneBytes.isCompleted) doneBytes.complete(null)
                }
            }
            try {
                val buffer = ByteArray(8192)
                val maxInFlight = 65536L
                var sent = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    channel.write(buffer.copyOf(n))
                    sent += n
                    if (confirmedBytes.get() == 0L) report(sent * 9 / 10)
                    var waitedMs = 0
                    while (sent - confirmedBytes.get() > maxInFlight && waitedMs < 400) {
                        delay(10)
                        waitedMs += 10
                    }
                    kotlinx.coroutines.yield()
                }
                channel.sendEof()
                org.attache.link.timingStep("all bytes written")
                val written = withTimeoutOrNull(15_000L) { doneBytes.await() }
                org.attache.link.timingStep("host confirmed")
                // An empty file is a file too; a short write is not.
                if (written == sent && (total < 0 || sent == total)) {
                    onProgress(sent, if (total > 0) total else sent)
                    completed = true
                    remotePath
                } else {
                    Timber.w("uploadFile wrote %s of %s bytes (expected %s): %s", written, sent, total, remotePath)
                    null
                }
            } finally {
                readerJob.cancel()
            }
        } catch (e: CancellationException) {
            Timber.i("uploadFile cancelled: %s", remotePath)
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Timber.w(e, "uploadFile failed: %s", remotePath)
            null
        } finally {
            runCatching { input.close() }
            channel.close()
            if (!completed) {
                scope.launch { runOnce("rm -f '$remotePath'") }
            }
        }
    }

    private fun closeTmuxControl() {
        val (start, control) = synchronized(tmuxLock) {
            (tmuxStart to tmuxControl).also {
                tmuxStart = null
                tmuxControl = null
            }
        }
        start?.cancel()
        control?.close()
    }

    protected open suspend fun finishConnection() {
        authenticated = true

        for (portForward in portForwards) {
            if (!portForward.startEnabled) continue
            try {
                enablePortForward(portForward)
                bridge?.outputLine(manager?.res?.getString(R.string.terminal_enable_portfoward, portForward.getDescription()))
            } catch (e: Exception) {
                Timber.e(e, "Error setting up port forward during connect")
            }
        }

        val currentHost = host ?: return
        if (!currentHost.wantSession) {
            bridge?.outputLine(manager?.res?.getString(R.string.terminal_no_session))
            bridge?.onConnected()
            return
        }

        try {
            if (useAuthAgent != HostConstants.AUTHAGENT_NO) {
                client?.enableAgentForwarding(ConnectBotAgentProvider())
            }

            val openedSession = client?.openSession()
            timingKey?.let { org.attache.link.Timing.mark(it, "ssh: shell channel open") }
            if (openedSession == null) {
                bridge?.outputLine(manager?.res?.getString(R.string.terminal_session_failed))
                onDisconnect(DisconnectReason.IO_ERROR)
                return
            }
            session = openedSession
            outputDrained = CompletableDeferred()
            val failure = when {
                !openedSession.requestPty(getEmulation() ?: "xterm", columns, rows, width, height) -> R.string.terminal_pty_rejected
                !openedSession.requestShell() -> R.string.terminal_shell_rejected
                else -> null
            }
            if (failure != null) {
                bridge?.outputLine(manager?.res?.getString(failure))
                openedSession.close()
                session = null
                outputDrained?.complete(Unit)
                onDisconnect(DisconnectReason.IO_ERROR)
                return
            }

            sessionOpen = true
            timingKey?.let { org.attache.link.Timing.mark(it, "ssh: shell ready (pty and shell granted)") }

            org.attache.tmux.TmuxTrial.targetFor(currentHost)?.let { target ->
                openedSession.write((org.attache.tmux.TmuxTrial.attachCommand(target) + "\r").toByteArray())
                startTmuxControl(target)
            }

            bridge?.onConnected()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            outputDrained?.complete(Unit)
            Timber.e(e, "Problem while trying to create PTY in finishConnection()")
            onDisconnect()
        }
    }

    private suspend fun connectToJumpHost(jumpHost: Host, destination: Host, jumpTransportFactory: TransportFactory?, dispatchers: CoroutineDispatchers): TransportFactory? {
        bridge?.outputLine(manager?.res?.getString(R.string.terminal_connecting_via_jump, jumpHost.nickname))

        val policy = resolveCryptoPolicy(jumpHost, dispatchers) ?: return null
        val (dialJumpHost, dialJumpPort) = if (jumpTransportFactory == null) {
            resolveDialEndpoint(jumpHost)
        } else {
            jumpHost.hostname to jumpHost.port
        }
        val config = SshClientConfig {
            // Interactive host-key approval and slow servers must not have a fixed deadline.
            handshakeTimeoutMs = 0L
            cryptoPolicy(policy)
            algorithmWarningHandler = { recordPolicyWarnings(jumpHost, listOf(it)) }
            if (jumpTransportFactory != null) {
                this.transportFactory = jumpTransportFactory
            } else {
                this.host = dialJumpHost
                this.port = dialJumpPort
            }
            this.hostKeyAlgorithms = policyHostKeyOrder(jumpHost, policy)
            this.hostKeyVerifier = ConnectBotHostKeyVerifier(jumpHost)
            this.enableCompression = jumpHost.compression
            this.ipVersion = if (dialJumpHost == "127.0.0.1") IpVersion.IPV4_ONLY else parseIpVersion(jumpHost.ipVersion, jumpHost.hostname)
        }

        jumpFailureReason = DisconnectReason.IO_ERROR
        val jumpClient = SshClient(config)
        policyClients[jumpClient] = jumpHost
        synchronized(jumpClients) { jumpClients.add(jumpClient) }
        val connectResult = jumpClient.connect()
        if (connectResult !is ConnectResult.Success) {
            Timber.e("Failed to connect to jump host: ${jumpHost.nickname}")
            bridge?.outputLine(
                manager?.res?.getString(
                    R.string.terminal_jump_failed,
                    jumpHost.nickname,
                    describeConnectResult(connectResult),
                ),
            )
            return null
        }
        updateLocalIpAddress(jumpClient)

        bridge?.outputLine(manager?.res?.getString(R.string.terminal_jump_connected, jumpHost.nickname))

        if (!authenticateJumpHost(jumpClient, jumpHost)) {
            bridge?.outputLine(manager?.res?.getString(R.string.terminal_jump_auth_failed, jumpHost.nickname))
            synchronized(jumpClients) { jumpClients.remove(jumpClient) }
            jumpClient.disconnect()
            return null
        }

        bridge?.outputLine(manager?.res?.getString(R.string.terminal_jump_authenticated, jumpHost.nickname))

        return jumpClient.openDirectTcpipTransport(destination.hostname, destination.port)
    }

    private fun preparePublicKeyAuthentication(client: SshClient?, pair: KeyPair): Boolean {
        if (pair.public !is RSAPublicKey || pair.private.encoded != null) return true
        return client != null && RsaSignatureAlgorithmPolicy.prepareForAuthentication(client)
    }

    internal suspend fun authenticateJumpHost(jumpClient: SshClient, jumpHost: Host): Boolean {
        val authBannerSourceName = jumpHost.authBannerSourceName()
        try {
            val username = jumpHost.username.ifEmpty {
                requestLoginPrompt(null, manager?.res?.getString(R.string.prompt_username), false)
            }
            repeat(AUTH_TRIES) { attempt ->
                val credentialMethods = mutableSetOf<String>()
                val result = jumpClient.authenticate(
                    username,
                    object : AuthHandler {
                        private var uncachedKey: UncachedAuthenticationKey? = null

                        override suspend fun onPublicKeysNeeded(): List<AuthPublicKey> {
                            val pubkeyId = jumpHost.pubkeyId
                            if (pubkeyId == HostConstants.PUBKEYID_NEVER) return emptyList()

                            val keys = mutableListOf<AuthPublicKey>()
                            if (pubkeyId == HostConstants.PUBKEYID_ANY) {
                                manager?.loadedKeypairs?.entries?.forEach { entry ->
                                    val keyPair = entry.value.pair ?: return@forEach
                                    try {
                                        if (preparePublicKeyAuthentication(jumpClient, keyPair)) {
                                            keys.add(SshSigning.encodePublicKey(keyPair))
                                        }
                                    } catch (_: Exception) {
                                        Timber.d("Jump host: could not encode key ${entry.key}")
                                    }
                                }
                            } else {
                                val pubkey = manager?.pubkeyRepository?.getByIdBlocking(pubkeyId)
                                if (pubkey != null) {
                                    val pair = getAuthenticationKey(pubkey)
                                    if (pair != null) {
                                        uncachedKey = uncachedAuthenticationKey(pubkey, pair)
                                        try {
                                            if (preparePublicKeyAuthentication(jumpClient, pair)) {
                                                keys.add(SshSigning.encodePublicKey(pair))
                                            }
                                        } catch (_: Exception) {
                                            Timber.d("Jump host: could not encode specific key")
                                        }
                                    }
                                }
                            }
                            return keys
                        }

                        override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray? {
                            val keyPair = confirmedAuthenticationKey(jumpClient, key, uncachedKey) ?: return null
                            return try {
                                SshSigning.signWithKeyPair(key.algorithmName, keyPair, dataToSign)
                            } catch (e: Exception) {
                                Timber.d(e, "Jump host signature request failed")
                                null
                            }
                        }

                        override suspend fun onKeyboardInteractivePrompt(
                            name: String,
                            instruction: String,
                            prompts: List<KeyboardInteractiveCallback.Prompt>,
                        ): List<String>? = prompts.map { prompt ->
                            credentialMethods.add("keyboard-interactive")
                            val isPassword = !prompt.echo
                            if (isPassword && jumpHost.id !in savedPasswordsTried) {
                                val savedPassword = manager?.securePasswordStorage?.getPassword(jumpHost.id)
                                if (savedPassword != null) {
                                    savedPasswordsTried.add(jumpHost.id)
                                    bridge?.outputLine(manager?.res?.getString(R.string.terminal_auth_saved_password))
                                    return@map savedPassword
                                }
                            }
                            val promptPrefix = manager?.res?.getString(R.string.terminal_jump_prompt, jumpHost.nickname) ?: ""
                            requestLoginPrompt(
                                instruction,
                                "$promptPrefix ${prompt.text}",
                                isPassword,
                            )
                        }

                        override suspend fun onPasswordNeeded(): String? {
                            credentialMethods.add("password")
                            val savedPassword = manager?.securePasswordStorage?.getPassword(jumpHost.id)
                            if (savedPassword != null && jumpHost.id !in savedPasswordsTried) {
                                savedPasswordsTried.add(jumpHost.id)
                                return savedPassword
                            }

                            val passwordPrompt = manager?.res?.getString(R.string.terminal_jump_password, jumpHost.nickname)
                            return requestLoginPrompt(null, passwordPrompt, true)
                        }

                        override suspend fun onBanner(message: String) {
                            handleAuthBanner(authBannerSourceName, message, null)
                        }
                    },
                )

                capturePolicyWarnings(jumpClient, jumpHost)
                currentCoroutineContext().ensureActive()
                if (loginCancelled) throw LoginCancelled()
                jumpFailureReason = if (result is AuthResult.Failure) DisconnectReason.AUTH_FAIL else DisconnectReason.IO_ERROR
                outputAuthResult(result)
                when (result) {
                    is AuthResult.Success -> return true
                    is AuthResult.Error -> return false
                    is AuthResult.Failure -> if (result.allowedMethods.none { it in credentialMethods }) return false
                }
                if (attempt < AUTH_TRIES - 1) delay(1000)
            }
            return false
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            jumpFailureReason = if (e is LoginCancelled || loginCancelled) DisconnectReason.USER_REQUESTED else DisconnectReason.IO_ERROR
            Timber.e(e, "Error during jump host authentication")
            return false
        } finally {
            bridge?.dismissAuthBannersFrom(authBannerSourceName)
        }
    }

    override suspend fun connect(scope: CoroutineScope, dispatchers: CoroutineDispatchers, encoding: String) {
        locallyClosed = false
        policyDetails.clear()
        policyClients.clear()
        manager?.let { CryptoProviderState.ensureLoaded(it, dispatchers) }
        lastConnectionInfo = null
        connectionLossCause = null
        outputDrained = null
        savedPasswordsTried.clear()
        keyUseDecisions.clear()
        loginCancelled = false
        jumpFailureReason = DisconnectReason.IO_ERROR
        // A connection nobody tapped for (a reconnect) is timed as one too.
        timingKey = host?.id?.let { "host:$it" }?.also { org.attache.link.Timing.ensure(it, "reconnect host") }
        timingKey?.let { org.attache.link.Timing.markOnce(it, "ssh: starting") }
        val currentHost = host ?: return

        val jumpHosts = try {
            resolveJumpHostChain(currentHost) { manager?.hostRepository?.findHostByIdBlocking(it) }
        } catch (e: JumpHostChainException) {
            bridge?.outputLine(manager?.res?.getString(e.messageResId))
            onDisconnect()
            return
        }
        var transportFactory: TransportFactory? = null
        for (index in jumpHosts.indices.reversed()) {
            val destination = if (index == 0) currentHost else jumpHosts[index - 1]
            transportFactory = connectToJumpHost(jumpHosts[index], destination, transportFactory, dispatchers) ?: run {
                close()
                if (bridge?.isDisconnected != true) onDisconnect(jumpFailureReason)
                return
            }
        }

        val policy = resolveCryptoPolicy(currentHost, dispatchers) ?: run {
            close()
            onDisconnect()
            return
        }
        transferPolicy = policy
        timingKey?.let { org.attache.link.Timing.mark(it, "ssh: crypto policy read") }
        val (dialHost, dialPort) = if (transportFactory == null) {
            val key = timingKey
            if (key == null) resolveDialEndpoint(currentHost) else withContext(org.attache.link.TimingContext(key, "tailscale")) { resolveDialEndpoint(currentHost) }
        } else {
            currentHost.hostname to currentHost.port
        }
        timingKey?.let {
            org.attache.link.Timing.mark(it, "ssh: route chosen")
            org.attache.link.Timing.attr(it, "route", if (routedViaTailscale) "tailscale" else if (transportFactory != null) "jump host" else "direct")
        }
        val config = SshClientConfig {
            // Interactive host-key approval and slow servers must not have a fixed deadline.
            handshakeTimeoutMs = 0L
            cryptoPolicy(policy)
            algorithmWarningHandler = { recordPolicyWarnings(currentHost, listOf(it)) }
            if (transportFactory != null) {
                this.transportFactory = transportFactory
            } else {
                this.host = dialHost
                this.port = dialPort
            }
            this.hostKeyAlgorithms = policyHostKeyOrder(currentHost, policy)
            this.hostKeyVerifier = ConnectBotHostKeyVerifier(currentHost)
            this.enableCompression = compressionEnabled
            this.ipVersion = if (dialHost == "127.0.0.1") IpVersion.IPV4_ONLY else parseIpVersion(currentHost.ipVersion, currentHost.hostname)
            // The bridge owns teardown after the session's output has been read.
            // Mosh also needs its launcher channel to close without ending the handoff.
            this.autoDisconnectOnLastChannelClose = false
        }

        val maxConnectAttempts = if (routedViaTailscale) 6 else 1
        var connectedSuccessfully = false
        for (attempt in 0 until maxConnectAttempts) {
            currentCoroutineContext().ensureActive()
            if (locallyClosed) return
            client = SshClient(config)
            client?.let { policyClients[it] = currentHost }

            try {
                timingKey?.let { org.attache.link.Timing.mark(it, if (attempt == 0) "ssh: dialling" else "ssh: dialling again ($attempt)") }
                when (val connectResult = client?.connect()) {
                    is ConnectResult.Success -> {
                        timingKey?.let { key ->
                            org.attache.link.Timing.mark(key, "ssh: connected (handshake done)")
                            // tsnet's side of it, from a minute before the tap: its
                            // start, state changes, the dial and the path it took.
                            if (routedViaTailscale) {
                                val since = (org.attache.link.Timing.startWall(key) ?: 0L) - 60_000L
                                for ((t, what) in TailscaleManager.events()) {
                                    if (t >= since) org.attache.link.Timing.markAt(key, "tsnet: $what", t)
                                }
                            }
                        }
                        lastConnectionInfo = client?.connectionInfo
                        updateLocalIpAddress(client)
                        connectedSuccessfully = true
                        break
                    }

                    else -> {
                        val isRetryable = routedViaTailscale &&
                            attempt < maxConnectAttempts - 1 &&
                            connectResult !is ConnectResult.HostKeyRejected &&
                            connectResult !is ConnectResult.AlgorithmMismatch
                        if (isRetryable) {
                            if (attempt == 0) {
                                bridge?.outputLine("Waiting for Tailscale (tsnet) tunnel to warm up...")
                            }
                            runCatching { client?.disconnect() }
                            TailscaleManager.refreshStatusNow()
                            delay(1200L)
                            continue
                        }
                        bridge?.outputLine(describeConnectResult(connectResult))
                        close()
                        onDisconnect()
                        return
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (routedViaTailscale && attempt < maxConnectAttempts - 1) {
                    if (attempt == 0) {
                        bridge?.outputLine("Waiting for Tailscale (tsnet) tunnel to warm up...")
                    }
                    runCatching { client?.disconnect() }
                    TailscaleManager.refreshStatusNow()
                    delay(1200L)
                    continue
                }
                Timber.e(e, "Problem in SSH connection thread during connect")

                var t: Throwable? = e
                while (t != null) {
                    val message = t.message
                    if (message != null) {
                        bridge?.outputLine(message)
                        if (t is NoRouteToHostException) {
                            bridge?.outputLine(manager?.res?.getString(R.string.terminal_no_route))
                        }
                    }
                    t = t.cause
                }

                close()
                onDisconnect()
                return
            }
        }
        if (!connectedSuccessfully) {
            close()
            onDisconnect()
            return
        }
        connected = true

        this.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client?.disconnectedFlow?.collect { reason ->
                handleConnectionLost(reason)
            }
        }

        authenticateConnection()
    }

    internal suspend fun authenticateConnection() {
        try {
            repeat(AUTH_TRIES) { attempt ->
                if (!connected) return
                val authenticatingClient = client
                timingKey?.let { org.attache.link.Timing.markOnce(it, "ssh: signing in") }
                val result = authenticate()
                authenticatingClient?.let { sshClient -> host?.let { capturePolicyWarnings(sshClient, it) } }
                currentCoroutineContext().ensureActive()
                when (result) {
                    is AuthResult.Success -> {
                        timingKey?.let { org.attache.link.Timing.mark(it, "ssh: signed in") }
                        finishConnection()
                        return
                    }

                    is AuthResult.Error -> {
                        disconnectAuthentication(DisconnectReason.IO_ERROR)
                        return
                    }

                    is AuthResult.Failure -> {
                        if (result.allowedMethods.none { it in credentialMethods }) {
                            disconnectAuthentication(DisconnectReason.AUTH_FAIL)
                            return
                        }
                    }

                    null -> {
                        disconnectAuthentication(DisconnectReason.IO_ERROR)
                        return
                    }
                }
                if (attempt < AUTH_TRIES - 1) delay(1000)
            }
            disconnectAuthentication(DisconnectReason.AUTH_FAIL)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (bridge?.isDisconnected == true) {
                // Connection loss also cancels prompts. Keep its disconnect reason.
                close()
                return
            }
            if (e is LoginCancelled || loginCancelled) {
                disconnectAuthentication(DisconnectReason.USER_REQUESTED)
            } else {
                Timber.e(e, "Problem in SSH connection thread during authentication")
                disconnectAuthentication(DisconnectReason.IO_ERROR)
            }
        }
    }

    private suspend fun disconnectAuthentication(reason: DisconnectReason) {
        // A user-requested disconnect can destroy the bridge immediately.
        // Release SSH resources before handing that decision to the UI.
        close()
        onDisconnect(reason)
    }

    override suspend fun close() {
        if (bridge?.isInGracePeriod() == true) {
            Timber.d("Deferring SSH close - bridge in network grace period")
            return
        }

        getSshConnectionInfo()
        policyClients.forEach { (sshClient, currentHost) -> capturePolicyWarnings(sshClient, currentHost) }
        policyClients.clear()
        synchronized(tmuxLock) { locallyClosed = true }
        closeTmuxControl()
        connected = false
        sessionOpen = false
        outputDrained?.complete(Unit)
        localIpAddress = null

        // Detach ownership before disconnecting: callbacks can re-enter close().
        val (closingSession, closingClient, closingJumps) = synchronized(jumpClients) {
            Triple(session, client, jumpClients.asReversed().toList()).also {
                session = null
                client = null
                jumpClients.clear()
            }
        }
        closingSession?.close()
        closingClient?.disconnect()
        synchronized(transferClients) { transferClients.toList().also { transferClients.clear() } }
            .forEach { runCatching { it.disconnect() } }
        closingJumps.forEach {
            try {
                it.disconnect()
            } catch (ignored: Exception) {
            }
        }
        val forwardersToClose = synchronized(tailscaleForwarderPorts) {
            tailscaleForwarderPorts.toList().also { tailscaleForwarderPorts.clear() }
        }
        forwardersToClose.forEach { TailscaleManager.closeForwarder(it) }
        routedViaTailscale = false
    }

    protected open fun onDisconnect(reason: DisconnectReason = DisconnectReason.IO_ERROR) {
        bridge?.dispatchDisconnect(reason)
    }

    @VisibleForTesting
    internal suspend fun handleConnectionLost(cause: Throwable?) {
        if (locallyClosed) return
        if (bridge?.isInGracePeriod() == true) {
            Timber.d("SSH connection lost during grace period (expected due to network loss)")
            return
        }
        Timber.d(cause, "SSH connection lost outside grace period - disconnecting")
        connectionLossCause = cause
        outputDrained?.let {
            // The relay owns EOF/error classification once it owns the output.
            it.await()
            return
        }
        val currentSession = session
        // The connection callback can precede the relay observing EOF. Preserve the
        // shell's exit status so a normal logout does not offer to reconnect.
        val reason = if (currentSession != null) {
            val sessionReason = getDisconnectReasonForClosedSession(currentSession)
            if (sessionReason == DisconnectReason.SESSION_EXIT || cause == null) {
                sessionReason
            } else {
                DisconnectReason.IO_ERROR
            }
        } else if (cause == null) {
            DisconnectReason.REMOTE_EOF
        } else {
            DisconnectReason.IO_ERROR
        }
        onDisconnect(reason)
    }

    @VisibleForTesting
    internal suspend fun getDisconnectReasonForClosedSession(session: SshSession): DisconnectReason {
        val exit = try {
            withTimeoutOrNull(250L) { session.exitInfo.await() }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // A failed exit report must not prevent EOF from reaching the bridge.
            null
        }
        return when (exit) {
            is SessionExit.Status -> DisconnectReason.SESSION_EXIT
            else -> DisconnectReason.REMOTE_EOF
        }
    }

    @Throws(IOException::class)
    override suspend fun flush() {
        // New library handles flushing internally
    }

    override fun getSshConnectionInfo(): ConnectionInfo? {
        client?.connectionInfo?.let { lastConnectionInfo = it }
        return lastConnectionInfo
    }

    override fun getOutputStreams(): List<ReceiveChannel<ByteArray>>? {
        val currentSession = session ?: return null
        if (outputDrained == null) outputDrained = CompletableDeferred()
        return listOf(currentSession.stdout, currentSession.stderr)
    }

    override suspend fun onOutputComplete() {
        try {
            val currentSession = session ?: return
            val reason = getDisconnectReasonForClosedSession(currentSession)
            if (bridge == null) {
                close()
            } else {
                onDisconnect(if (reason == DisconnectReason.SESSION_EXIT || connectionLossCause == null) reason else DisconnectReason.IO_ERROR)
            }
        } finally {
            outputDrained?.complete(Unit)
        }
    }

    override fun onOutputFailure(cause: Exception) {
        onDisconnect(DisconnectReason.IO_ERROR)
        outputDrained?.complete(Unit)
    }

    @Throws(IOException::class)
    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (readBuffer != null) {
            val available = readBuffer!!.size - readBufferOffset
            val toCopy = minOf(available, length)
            readBuffer!!.copyInto(buffer, offset, readBufferOffset, readBufferOffset + toCopy)
            readBufferOffset += toCopy
            if (readBufferOffset >= readBuffer!!.size) {
                readBuffer = null
                readBufferOffset = 0
            }
            return toCopy
        }

        val currentSession = session ?: run {
            onDisconnect(DisconnectReason.REMOTE_EOF)
            throw IOException("Remote end closed connection")
        }
        val data = try {
            currentSession.read()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            onOutputFailure(e)
            throw IOException("Unable to read from SSH session", e)
        }
        if (data == null) {
            onOutputComplete()
            throw IOException("Remote end closed connection")
        }
        if (data.size <= length) {
            data.copyInto(buffer, offset)
            return data.size
        }
        data.copyInto(buffer, offset, 0, length)
        readBuffer = data
        readBufferOffset = length
        return length
    }

    @Throws(IOException::class)
    override suspend fun write(buffer: ByteArray) {
        session?.write(buffer)
    }

    override fun getOptions(): Map<String, String> = mapOf("compression" to compressionEnabled.toString())

    override fun setOptions(options: Map<String, String>) {
        if (options.containsKey("compression")) {
            compressionEnabled = options["compression"]?.toBoolean() ?: false
        }
    }

    override fun isSessionOpen(): Boolean = sessionOpen

    override fun isConnected(): Boolean = connected

    override fun canForwardPorts(): Boolean = true

    override fun getPortForwards(): List<PortForward> = portForwards

    override fun addPortForward(portForward: PortForward): Boolean = portForwards.add(portForward)

    override suspend fun removePortForward(portForward: PortForward): Boolean {
        disablePortForward(portForward)
        return portForwards.remove(portForward)
    }

    override suspend fun enablePortForward(portForward: PortForward): Boolean {
        if (!portForwards.contains(portForward)) {
            Timber.e("Attempt to enable port forward not in list")
            return false
        }

        if (!authenticated) {
            return false
        }

        val forwarder: PortForwarder? = try {
            when (portForward.type) {
                HostConstants.PORTFORWARD_LOCAL ->
                    client?.localPortForward(portForward.sourcePort, portForward.destAddr ?: "", portForward.destPort)

                HostConstants.PORTFORWARD_REMOTE ->
                    client?.remotePortForward(
                        portForward.sourceAddr,
                        portForward.sourcePort,
                        portForward.destAddr ?: "",
                        portForward.destPort,
                    )

                HostConstants.PORTFORWARD_DYNAMIC5 ->
                    client?.dynamicPortForward(portForward.sourcePort)

                else -> {
                    Timber.e("attempt to forward unknown type %s", portForward.type)
                    null
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Could not create port forward")
            return false
        }

        if (forwarder == null) {
            return false
        }

        portForward.setIdentifier(forwarder)
        portForward.setEnabled(true)
        return true
    }

    override suspend fun disablePortForward(portForward: PortForward): Boolean {
        if (!portForwards.contains(portForward)) {
            Timber.e("Attempt to disable port forward not in list")
            return false
        }

        if (!authenticated) {
            return false
        }

        val forwarder = portForward.getIdentifier() as? PortForwarder

        if (!portForward.isEnabled() || forwarder == null) {
            Timber.d("Could not disable %s; it appears to be not enabled or have no handler", portForward.nickname)
            return false
        }

        portForward.setEnabled(false)
        forwarder.stop()
        return true
    }

    override fun setInitialDimensions(columns: Int, rows: Int, width: Int, height: Int) {
        this.columns = columns
        this.rows = rows
        this.width = width
        this.height = height
    }

    override suspend fun resize(columns: Int, rows: Int, width: Int, height: Int) {
        setInitialDimensions(columns, rows, width, height)

        if (sessionOpen) {
            try {
                session?.resizeTerminal(columns, rows, width, height)
            } catch (e: Exception) {
                Timber.e(e, "Couldn't send resize PTY packet")
            }
        }
    }

    override fun getDefaultPort(): Int = DEFAULT_PORT

    override fun getDefaultNickname(username: String?, hostname: String?, port: Int): String = if (port == DEFAULT_PORT) {
        String.format(Locale.US, "%s@%s", username, hostname)
    } else {
        String.format(Locale.US, "%s@%s:%d", username, hostname, port)
    }

    override fun createHost(uri: Uri): Host {
        val hostname = uri.host
        val username = uri.userInfo
        var port = uri.port
        if (port < 0) {
            port = DEFAULT_PORT
        }
        val nickname = getDefaultNickname(username, hostname, port)

        return Host.createSshHost(
            nickname,
            hostname ?: "",
            port,
            username ?: "",
        )
    }

    override fun getSelectionArgs(uri: Uri, selection: MutableMap<String, String>) {
        selection[HostConstants.FIELD_HOST_PROTOCOL] = PROTOCOL
        selection[HostConstants.FIELD_HOST_NICKNAME] = uri.fragment ?: ""
        selection[HostConstants.FIELD_HOST_HOSTNAME] = uri.host ?: ""

        var port = uri.port
        if (port < 0) {
            port = DEFAULT_PORT
        }
        selection[HostConstants.FIELD_HOST_PORT] = port.toString()
        selection[HostConstants.FIELD_HOST_USERNAME] = uri.userInfo ?: ""
    }

    override fun setCompression(compression: Boolean) {
        this.compressionEnabled = compression
    }

    override fun setUseAuthAgent(useAuthAgent: String) {
        this.useAuthAgent = useAuthAgent
    }

    private fun promptForPubkeyUse(nickname: String): Boolean {
        val result = bridge?.requestBooleanPrompt(
            null,
            manager?.res?.getString(R.string.prompt_allow_agent_to_use_key, nickname) ?: "",
        )
        return result ?: false
    }

    inner class ConnectBotAgentProvider : AgentProvider {
        override suspend fun addIdentity(keyPair: KeyPair, comment: String, confirmUse: Boolean, lifetimeSeconds: Long?): AgentResult<Boolean> {
            // Do not silently accept a lifetime constraint the cache cannot enforce.
            if (agentLockPassphrase != null || lifetimeSeconds != null) return AgentResult.Success(false)
            val terminalManager = manager ?: return AgentResult.Success(false)
            val pubkey = Pubkey(
                id = UUID.randomUUID(),
                nickname = comment,
                type = "IMPORTED",
                privateKey = byteArrayOf(),
                publicKey = keyPair.public.encoded,
                encrypted = false,
                startup = false,
                confirmation = confirmUse,
                createdDate = System.currentTimeMillis(),
                storageType = KeyStorageType.EXPORTABLE,
                allowBackup = true,
                keystoreAlias = null,
            )
            terminalManager.addKey(pubkey, keyPair)
            return AgentResult.Success(terminalManager.getKey(comment) === keyPair)
        }

        override suspend fun removeIdentity(publicKeyBlob: ByteArray): AgentResult<Boolean> = AgentResult.Success(agentLockPassphrase == null && manager?.removeKey(publicKeyBlob) == true)

        override suspend fun removeAllIdentities(): AgentResult<Boolean> {
            if (agentLockPassphrase != null) return AgentResult.Success(false)
            val terminalManager = manager ?: return AgentResult.Success(false)
            terminalManager.loadedKeypairs.keys.toList().forEach { terminalManager.removeKey(it) }
            return AgentResult.Success(true)
        }

        override suspend fun isLocked(): Boolean = agentLockPassphrase != null

        override suspend fun lock(passphrase: String): AgentResult<Boolean> = synchronized(this@SSH) {
            if (agentLockPassphrase != null) {
                AgentResult.Success(false)
            } else {
                agentLockPassphrase = passphrase
                AgentResult.Success(true)
            }
        }

        override suspend fun unlock(passphrase: String): AgentResult<Boolean> = synchronized(this@SSH) {
            if (agentLockPassphrase == null || agentLockPassphrase != passphrase) {
                AgentResult.Success(false)
            } else {
                agentLockPassphrase = null
                AgentResult.Success(true)
            }
        }

        override suspend fun getIdentities(): AgentResult<List<org.connectbot.sshlib.AgentIdentity>> {
            if (agentLockPassphrase != null) return AgentResult.Success(emptyList())
            val identities = manager?.loadedKeypairs?.entries?.mapNotNull { entry ->
                val pair = entry.value.pair ?: return@mapNotNull null
                try {
                    val encoded = SshSigning.encodePublicKey(pair)
                    org.connectbot.sshlib.AgentIdentity(encoded.publicKeyBlob, entry.key)
                } catch (e: Exception) {
                    Timber.d(e, "Could not encode key for agent: ${entry.key}")
                    null
                }
            } ?: emptyList()
            return AgentResult.Success(identities)
        }

        override suspend fun signData(context: AgentSigningContext): AgentResult<ByteArray?> {
            if (agentLockPassphrase != null) return AgentResult.Success(null)

            val nickname = manager?.getKeyNickname(context.publicKeyBlob) ?: return AgentResult.Success(null)

            if (useAuthAgent == HostConstants.AUTHAGENT_NO) return AgentResult.Success(null)
            val holder = manager?.loadedKeypairs?.get(nickname)
            if (useAuthAgent == HostConstants.AUTHAGENT_CONFIRM || holder?.pubkey?.confirmation == true) {
                if (!promptForPubkeyUse(nickname)) return AgentResult.Success(null)
            }
            if (agentLockPassphrase != null) return AgentResult.Success(null)

            val keyPair = manager?.getKey(nickname) ?: return AgentResult.Success(null)
            val algo = determineAlgorithm(keyPair, context.flags)
            return try {
                AgentResult.Success(SshSigning.signWithKeyPair(algo, keyPair, context.dataToSign))
            } catch (e: Exception) {
                Timber.e(e, "Agent signing failed for key: $nickname")
                AgentResult.Failure("Agent signing failed for key: $nickname", e)
            }
        }
    }

    internal fun determineAlgorithm(keyPair: KeyPair, flags: Int): String = when {
        keyPair.public is RSAPublicKey -> {
            when {
                flags and AgentSignatureFlags.RSA_SHA2_512 != 0 -> "rsa-sha2-512"
                flags and AgentSignatureFlags.RSA_SHA2_256 != 0 -> "rsa-sha2-256"
                else -> "ssh-rsa"
            }
        }

        keyPair.private is java.security.interfaces.DSAPrivateKey -> "ssh-dss"

        keyPair.private is java.security.interfaces.ECPrivateKey -> {
            val ecKey = keyPair.private as java.security.interfaces.ECPrivateKey
            when (ecKey.params.curve.field.fieldSize) {
                256 -> "ecdsa-sha2-nistp256"
                384 -> "ecdsa-sha2-nistp384"
                521 -> "ecdsa-sha2-nistp521"
                else -> "ecdsa-sha2-nistp256"
            }
        }

        else -> {
            // Ed25519 or other
            SshSigning.encodePublicKey(keyPair).algorithmName
        }
    }

    override fun usesNetwork(): Boolean = true

    override fun resetOnConnectionChange(): Boolean = !routedViaTailscale

    override fun getLocalIpAddress(): String? = localIpAddress

    @VisibleForTesting
    internal fun getKeyType(openSshKeyType: String): String? = SshKeyType.fromOpenSshType(openSshKeyType)?.storedName

    private fun describeConnectResult(result: ConnectResult?): String = when (result) {
        is ConnectResult.AlgorithmMismatch -> result.message

        is ConnectResult.HostKeyRejected -> manager?.res?.getString(R.string.terminal_failed).orEmpty()

        is ConnectResult.ProtocolError -> result.message

        is ConnectResult.TransportError ->
            result.cause.message
                ?: manager?.res?.getString(R.string.terminal_connection_failed).orEmpty()

        is ConnectResult.Success -> manager?.res?.getString(R.string.terminal_connected).orEmpty()

        null -> manager?.res?.getString(R.string.terminal_connection_failed).orEmpty()
    }

    private fun updateLocalIpAddress(sshClient: SshClient?) {
        localIpAddress = extractLocalIpAddress(sshClient) ?: localIpAddress
    }

    private fun extractLocalIpAddress(sshClient: SshClient?): String? {
        if (sshClient == null) return null

        return try {
            val transport = sshClient.readPrivateField("transport") ?: return null
            val transportSocket = transport.readPrivateField("socket") ?: return null
            val ktorSocket = transportSocket.readPrivateField("socket") ?: return null
            val localAddress = ktorSocket.javaClass.getMethod("getLocalAddress").invoke(ktorSocket)
            val javaAddress = localAddress.javaClass.getMethod("getAddress\$ktor_network").invoke(localAddress)
                as? java.net.InetSocketAddress
            javaAddress?.address?.hostAddress ?: javaAddress?.hostString
        } catch (e: ReflectiveOperationException) {
            Timber.d(e, "Could not determine SSH local IP address")
            null
        } catch (e: ClassCastException) {
            Timber.d(e, "Could not parse SSH local IP address")
            null
        }
    }

    private fun Any.readPrivateField(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /**
     * Returns the protocol name for this transport instance.
     * SSH returns "ssh", Mosh overrides to return "mosh".
     */
    open fun instanceProtocolName(): String = PROTOCOL

    companion object {
        /** A transfer connection has nobody to approve a host key: if it
         * cannot finish its handshake in this long it gives up. */
        private const val TRANSFER_HANDSHAKE_TIMEOUT_MS = 30_000L

        internal fun getKeySizeFromAlgorithm(algorithm: String, keyBlob: ByteArray): Int = when {
            algorithm == "ssh-rsa" || algorithm.startsWith("rsa-sha2-") -> {
                rsaModulusBitLength(keyBlob)
            }

            algorithm == "ssh-dss" -> 1024

            algorithm == "ssh-ed25519" -> 256

            algorithm == "ecdsa-sha2-nistp256" -> 256

            algorithm == "ecdsa-sha2-nistp384" -> 384

            algorithm == "ecdsa-sha2-nistp521" -> 521

            else -> 0
        }

        private fun rsaModulusBitLength(keyBlob: ByteArray): Int {
            val buffer = ByteBuffer.wrap(keyBlob)
            fun readField(): ByteArray {
                require(buffer.remaining() >= Int.SIZE_BYTES)
                val length = buffer.int
                require(length in 0..buffer.remaining())
                return ByteArray(length).also { buffer.get(it) }
            }
            return try {
                require(String(readField(), StandardCharsets.US_ASCII) == "ssh-rsa")
                readField() // Public exponent.
                val modulus = readField()
                require(modulus.isNotEmpty() && !buffer.hasRemaining())
                BigInteger(1, modulus).bitLength()
            } catch (_: IllegalArgumentException) {
                0
            }
        }

        private fun parseIpVersion(value: String, hostname: String): IpVersion {
            if (HostConstants.isIpAddress(hostname)) {
                return IpVersion.AUTO
            }
            return when (value) {
                HostConstants.IPVERSION_IPV4_ONLY -> IpVersion.IPV4_ONLY
                HostConstants.IPVERSION_IPV6_ONLY -> IpVersion.IPV6_ONLY
                else -> IpVersion.AUTO
            }
        }

        private const val PROTOCOL = "ssh"
        private const val DEFAULT_PORT = 22
        private const val AUTH_TRIES = 20

        protected val hostmask = Pattern.compile(
            "^(.+)@((?:[0-9a-z._-]+)|(?:\\[[a-f:0-9]+(?:%[-_.a-z0-9]+)?\\]))(?::(\\d+))?\$",
            Pattern.CASE_INSENSITIVE,
        )

        @JvmStatic
        fun getProtocolName(): String = PROTOCOL

        @JvmStatic
        fun getUri(input: String): Uri? {
            val matcher = hostmask.matcher(input)

            if (!matcher.matches()) {
                return null
            }

            val sb = StringBuilder()

            sb.append(PROTOCOL)
                .append("://")
                .append(Uri.encode(matcher.group(1)))
                .append('@')
                .append(Uri.encode(matcher.group(2)))

            val portString = matcher.group(3)
            var port = DEFAULT_PORT
            if (portString != null) {
                try {
                    port = portString.toInt()
                    if (port !in 1..65535) {
                        port = DEFAULT_PORT
                    }
                } catch (_: NumberFormatException) {
                    // Keep the default port
                }
            }

            if (port != DEFAULT_PORT) {
                sb.append(':')
                    .append(port)
            }

            sb.append("/#")
                .append(Uri.encode(input))

            return sb.toString().toUri()
        }

        @JvmStatic
        fun getFormatHint(context: Context): String = String.format(
            "%s@%s:%s",
            context.getString(R.string.format_username),
            context.getString(R.string.format_hostname),
            context.getString(R.string.format_port),
        )
    }
}
