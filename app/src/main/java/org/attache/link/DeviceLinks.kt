/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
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

package org.attache.link

import android.content.Context
import android.os.Build
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import org.connectbot.BuildConfig
import timber.log.Timber
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs `command` on a channel of a second SSH connection to the host and
 * hands the channel's stdout, a writer and its stderr's text so far to
 * the block; false when the connection or the channel could not be had.
 */
typealias SideChannel = suspend (
    command: String,
    block: suspend (stdout: ReceiveChannel<ByteArray>, write: suspend (ByteArray) -> Unit, stderr: () -> String) -> Unit,
) -> Boolean

/**
 * Keeps each host's second connection to its daemon (`attache-host
 * connect`) up for as long as that host's main connection is:
 *
 * ```
 * when attache-host is installed on the host (TmuxControl):
 *     loop until the main connection ends (the caller's job is cancelled):
 *         open the second connection, run connect, be a DeviceLink on it
 *         it ended: wait 2 s, doubling up to 60 s, and open it again;
 *         a link that lasted a minute starts the wait from 2 s again
 * ```
 *
 * Which log line each host has been sent is kept per host for the life of
 * the process, so a reconnect sends only what it missed.
 */
object DeviceLinks {
    private val sentUpTo = ConcurrentHashMap<String, MutableMap<String, Long>>()

    /** Each host's link as `state` reports it: up since when, or how the last one ended. */
    private val status = ConcurrentHashMap<String, String>()

    init {
        StateParts.put("links") { org.json.JSONObject(status.toSortedMap() as Map<*, *>) }
    }

    suspend fun keep(context: Context, hostKey: String, attacheHost: String, side: SideChannel) {
        val device = deviceInfo(context)
        val command = "'" + attacheHost.replace("'", "'\"'\"'") + "' connect"
        var wait = 2_000L
        try {
            while (true) {
            val sent = sentUpTo.getOrPut(hostKey) { ConcurrentHashMap() }
            val link = DeviceLink(device, listOf(AppLog.app, Timing), sent) { Diagnostics.enabled.value }
            Timing.start("link:$hostKey", "open device link")
            val started = System.currentTimeMillis()
            var why = "could not open the second connection"
            status[hostKey] = "connecting"
            val opened = side(command) { stdout, write, stderr ->
                status[hostKey] = "up since ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}"
                Timing.end("link:$hostKey")
                why = link.run(stdout, write)
                val err = stderr().trim()
                if (err.isNotEmpty()) why += " ($err)"
            }
            if (!opened) Timing.fail("link:$hostKey", "not opened")
            val lasted = System.currentTimeMillis() - started
            Timber.i("device link to host %s ended after %d ms: %s", hostKey, lasted, if (opened) why else "not opened")
            if (lasted > 60_000) wait = 2_000L
            status[hostKey] = "down: " + (if (opened) why else "not opened") + ", next try in ${wait / 1000} s"
            delay(wait)
            wait = minOf(wait * 2, 60_000L)
            }
        } finally {
            // The main connection ended: this host is not reported any more.
            status.remove(hostKey)
        }
    }

    /** This phone's id (random, made once, kept), its model and the app's version. */
    fun deviceInfo(context: Context): DeviceInfo {
        val prefs = context.applicationContext.getSharedPreferences("attache_device", Context.MODE_PRIVATE)
        val id = prefs.getString("id", null) ?: ByteArray(8).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
            .also { prefs.edit().putString("id", it).apply() }
        val build = BuildConfig.VERSION_CODE - 12_000_000
        return DeviceInfo(id, "${Build.MANUFACTURER} ${Build.MODEL}".trim(), "Attaché ${BuildConfig.VERSION_NAME.substringBefore(" (")} (b$build)")
    }
}
