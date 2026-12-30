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

package org.attache.tmux

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SshSession
import timber.log.Timber
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * Which tmux an SSH host attaches to. Every SSH host does, whatever its
 * name (the owner, 2026-12-17: the app is an attach, not a bare terminal);
 * a nickname can still name the session and the server:
 *
 *   `tmux <session>`            that session on the person's own server
 *   `tmux -L <socket> <session>` an isolated server, for testing — every
 *                               command then carries `-L`, so nothing can
 *                               reach the real server and the agents in it
 *   anything else               the session used last on the person's
 *                               server, else a new one called `main`
 */
object TmuxTrial {
    /** [session] null: the one used last, else `main` (see [SESSION_PICK]). */
    data class Target(val socket: String?, val session: String?) {
        val socketArg: String get() = socket?.let { "-L $it " } ?: ""

        /** The session as a shell word: the name, or `"$S"` set by [SESSION_PICK]. */
        internal val sessionWord: String get() = session?.let { "'$it'" } ?: "\"\$S\""
        internal val pick: String get() = if (session == null) "$SESSION_PICK; " else ""
    }

    // The session attached to last, by `session_last_attached`; `main` when
    // there is none. The terminal and the control channel each work it out
    // as they attach: the terminal, attached first, makes its session the
    // last one, so the control channel lands in the same.
    internal const val SESSION_PICK =
        "S=\$(tmux list-sessions -F '#{session_last_attached} #{session_name}' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-); [ -n \"\$S\" ] || S=main"

    private val NICKNAME = Regex("^tmux (?:-L ([A-Za-z0-9_-]+) )?([A-Za-z0-9_-]+)$")

    // A non-interactive exec channel does not read the login shell's profile,
    // so Homebrew's tmux is not on PATH there. Both commands assume an
    // sh-family login shell.
    private const val PATH_SETUP = "PATH=/opt/homebrew/bin:/usr/local/bin:\$PATH"

    /** The target of an SSH host; null for any other kind (a local shell,
     * telnet), which has no tmux. */
    fun targetFor(host: org.connectbot.data.entity.Host): Target? = if (host.protocol != "ssh") null else targetFor(host.nickname) ?: Target(null, null)

    /** The target a nickname names, or null when it names none. Names are
     * interpolated into command lines, so they are restricted to characters
     * no shell or tmux parser gives a meaning to. */
    fun targetFor(nickname: String): Target? {
        val m = NICKNAME.matchEntire(nickname.trim()) ?: return null
        return Target(m.groupValues[1].ifEmpty { null }, m.groupValues[2])
    }

    // `new-session -A` rather than `attach`: with `exec` a failed attach ends
    // the login shell, which ConnectBot answers by closing the page before
    // anything is shown.
    // `-u` because an exec channel carries no UTF-8 locale, and without one
    // tmux 3.6a replaces control bytes in replies with `_` — measured over
    // this exact channel: the \u0001 field separators came back as `_` and
    // the window list parsed to nothing.
    // Reap only true orphan `tmux -C` processes whose parent `sshd-session` has
    // died and been reparented to PID 1 (`PPID == 1`). Live `tmux -C` clients
    // from other connected devices (e.g. Phone + Pad simultaneously) have
    // `PPID > 1` (`sshd-session`) and are never touched.
    private const val ORPHAN_REAP =
        "ps -eo pid=,ppid=,command= 2>/dev/null | awk '\$2 == 1 && /tmux.*-C/ && !/attache-mobile-test/ { print \$1 }' | xargs kill -9 2>/dev/null || true"

    // `no-output` and `ignore-size` go on the attach itself, never in a
    // `refresh-client -f` sent after it. Measured and disassembled on tmux
    // 3.6a by the desktop app (its AGENTS.md, 2026-11-01): when more than
    // 8 KB of pane output arrives during the handshake, tmux queues it as
    // blocks on the client, and a later `refresh-client -f no-output` frees
    // the panes without unlinking those blocks; every reply after that waits
    // behind them forever, so the control channel goes silent for good.
    // Reproduced 4 runs in 5 that way, 0 in 5 with the flag on the attach.
    // `new-session` takes `-f` from tmux 3.2; an older one would refuse the
    // whole command and end the login shell, so it is asked for by version
    // and `start()` falls back to the old way only where the flag is missing.
    // Measured on 3.6a: `new-session -A -f no-output,ignore-size` reports
    // `ignore-size,no-output` in `#{client_flags}`, attaching or creating.
    private const val ATTACH_FLAGS =
        "case \"\$(tmux -V 2>/dev/null)\" in 'tmux 1.'*|'tmux 2.'*|'tmux 3.0'*|'tmux 3.1'*) F= ;; *) F='-f no-output,ignore-size' ;; esac"

    fun controlCommand(t: Target) = "export $PATH_SETUP; $ORPHAN_REAP; $ATTACH_FLAGS; ${t.pick}exec tmux -u ${t.socketArg}-C new-session -A \$F -s ${t.sessionWord}"

    // A host that only defaults to tmux may have none: there the terminal
    // stays the login shell instead of ending with a failed exec.
    fun attachCommand(t: Target) = if (t.session == null) {
        "export $PATH_SETUP; if command -v tmux >/dev/null 2>&1; then ${t.pick}exec tmux ${t.socketArg}new-session -A -s ${t.sessionWord}; fi"
    } else {
        "export $PATH_SETUP; exec tmux ${t.socketArg}new-session -A -s ${t.sessionWord}"
    }
}

/** [name] is what every client calls the window ([org.attache.chat.WindowName]):
 * the name a person gave its pane, its agent's topic or label, or the program
 * running. [tmuxName] is tmux's `window_name`, which is not shown. */
data class TmuxWindow(
    val id: String,
    val index: Int,
    val name: String,
    val active: Boolean,
    val tmuxName: String = name,
    /** The active pane, and the program running in it. */
    val paneId: String = "",
    val command: String = "",
    /** A person named the pane this window is named after. */
    val renamed: Boolean = false,
)

/** What [TmuxControl.tagRevisions] last heard; [heard] counts the reports, so
 * a report that repeats a value still reads as one more. */
data class TagRevisions(val list: String? = null, val windows: String? = null, val heard: Int = 0)

data class TmuxSession(val id: String, val name: String, val attached: Boolean, val windows: List<TmuxWindow>)

/** A pane of the active window, in that window's cell coordinates. */
data class TmuxPane(
    val id: String,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val active: Boolean,
    val inMode: Boolean,
    val mouseAnyFlag: Boolean = false,
    val mouseSgrFlag: Boolean = true,
    val alternateOn: Boolean = false,
)

/** Metadata of a file or directory discovered on the remote host for browsing and one-tap pull. */
data class RemoteFileEntry(
    val path: String,
    val name: String,
    val sizeBytes: Long,
    val modifiedEpochSec: Long,
    val isDirectory: Boolean = false,
)

/** A recently visited window across any tmux session on the server (MRU order, max 5). */
data class TmuxRecentWindow(
    val sessionName: String,
    val windowId: String,
    val windowIndex: Int,
    val windowName: String,
    val lastVisitedMs: Long = System.currentTimeMillis(),
)

internal const val MAX_RECENT_WINDOWS = 5

internal fun updateRecentWindows(
    existing: List<TmuxRecentWindow>,
    current: TmuxRecentWindow?,
    validSessions: List<TmuxSession> = emptyList(),
    seedFromSessionsIfEmpty: Boolean = false,
): List<TmuxRecentWindow> {
    val windowsBySessionName = if (validSessions.isNotEmpty()) {
        validSessions.associate { s -> s.name to s.windows.associateBy { it.id } }
    } else {
        emptyMap()
    }
    val pruned = if (windowsBySessionName.isNotEmpty()) {
        existing.mapNotNull { entry ->
            val sessionMap = windowsBySessionName[entry.sessionName] ?: return@mapNotNull null
            val liveWin = sessionMap[entry.windowId] ?: return@mapNotNull null
            entry.copy(windowIndex = liveWin.index, windowName = liveWin.name)
        }
    } else {
        existing
    }

    val updated = if (current == null) {
        pruned.take(MAX_RECENT_WINDOWS)
    } else {
        val head = pruned.firstOrNull()
        if (head != null && head.sessionName == current.sessionName && head.windowId == current.windowId) {
            buildList {
                add(head.copy(windowIndex = current.windowIndex, windowName = current.windowName))
                addAll(pruned.drop(1))
            }.take(MAX_RECENT_WINDOWS)
        } else {
            buildList {
                add(current)
                for (item in pruned) {
                    if (item.windowId != current.windowId) {
                        add(item)
                    }
                }
            }.take(MAX_RECENT_WINDOWS)
        }
    }

    if (!seedFromSessionsIfEmpty || existing.isNotEmpty() || validSessions.isEmpty()) {
        return updated
    }

    val result = updated.toMutableList()
    val seenWindowIds = result.mapTo(hashSetOf()) { it.windowId }
    val now = current?.lastVisitedMs ?: System.currentTimeMillis()
    for (s in validSessions) {
        if (result.size >= MAX_RECENT_WINDOWS) break
        val activeWin = s.windows.firstOrNull { it.active } ?: continue
        if (seenWindowIds.add(activeWin.id)) {
            result += TmuxRecentWindow(
                sessionName = s.name,
                windowId = activeWin.id,
                windowIndex = activeWin.index,
                windowName = activeWin.name,
                lastVisitedMs = now - result.size * 60_000L,
            )
        }
    }
    val orderedSessions = if (current != null) {
        validSessions.sortedByDescending { it.name == current.sessionName }
    } else {
        validSessions
    }
    for (s in orderedSessions) {
        for (w in s.windows) {
            if (result.size >= MAX_RECENT_WINDOWS) break
            if (seenWindowIds.add(w.id)) {
                result += TmuxRecentWindow(
                    sessionName = s.name,
                    windowId = w.id,
                    windowIndex = w.index,
                    windowName = w.name,
                    lastVisitedMs = now - result.size * 60_000L,
                )
            }
        }
    }
    return result
}

/** What tmux last reported. Nothing in it is authored here. */
data class TmuxState(
    /** The session this connection is showing. */
    val sessionId: String? = null,
    /** Every session on the server, each with its windows. */
    val sessions: List<TmuxSession> = emptyList(),
    /** The windows of [sessionId]. */
    val windows: List<TmuxWindow> = emptyList(),
    val panes: List<TmuxPane> = emptyList(),
    val zoomed: Boolean = false,
    /** Current working directory of the active pane, if known. */
    val activePanePath: String = "",
    /** Up to [MAX_RECENT_WINDOWS] most-recently visited windows across all sessions (index 0 = current). */
    val recentWindows: List<TmuxRecentWindow> = emptyList(),
) {
    val activePane: TmuxPane? get() = panes.firstOrNull { it.active }
}

class TmuxCommandError(lines: List<String>) : Exception(lines.joinToString("\n"))

/**
 * A tmux control-mode client on its own SSH channel, beside the channel the
 * terminal draws from. tmux owns the window list; this only asks for it and
 * turns taps into commands that name windows by id.
 *
 * It lives exactly as long as its channel: when the channel ends — tmux
 * exited, the session went away, the SSH connection closed — the read loop
 * ends, every waiting command fails, and [onEnded] runs once.
 */
class TmuxControl(
    private val session: SshSession,
    private val scope: CoroutineScope,
    private val onEnded: (TmuxControl) -> Unit,
    /** Runs one shell command on the same SSH connection and returns its
     * output, or null on failure. */
    private val exec: suspend (String) -> String?,
    /** Runs one shell command and hands its stdout over chunk by chunk until
     * it exits or the caller is cancelled; false if it could not start. */
    private val stream: suspend (String, suspend (ByteArray) -> Unit) -> Boolean = { _, _ -> false },
    /** Streams a file to `/tmp` on the remote host and returns its remote
     * path, or null on failure. */
    private val upload: suspend (UploadSource, (Long, Long) -> Unit) -> String? = { _, _ -> null },
    /** Streams a remote file into the given OutputStream with byte progress. */
    private val download: suspend (String, java.io.OutputStream, (Long, Long) -> Unit) -> Boolean = { _, _, _ -> false },
    /** The `-L` socket of a test host's isolated tmux server (a nickname
     * `tmux -L <socket> <session>`), or null for the person's own server.
     * Every tmux this class runs in a shell carries it, so a test host
     * never changes the real server. */
    private val tmuxSocket: String? = null,
    /** An SFTP session running [String] (attache-host's `sftp`) on the
     * second connection: files go there (SftpTransfer). */
    private val sftp: (suspend (String) -> SftpChannel?)? = null,
    /** Runs a command on a channel of this connection: the daemon link
     * (org.attache.link.HostLink) lives there. */
    private val hostChannel: org.attache.link.SideChannel? = null,
    /** Runs a command on a second SSH connection to the host: the device
     * link (org.attache.link.DeviceLinks) lives there. */
    private val side: org.attache.link.SideChannel? = null,
    /** Application context so pushed files download in the background service even when UI is backgrounded. */
    private val appContext: android.content.Context? = null,
    /** Which host this is, so the list of files it pushed is kept apart from
     * every other host's: a path from one computer means nothing on another. */
    private val hostKey: String? = null,
    /** How this connection reaches the host right now ("direct", "peer
     * relay bj-relay", "DERP nue", "no tailscale"), for a timing: a transfer
     * says which path it actually took. Reads tsnet's status; call off the
     * main thread. */
    private val routePath: () -> String? = { null },
) {
    /** [routePath] off the main thread, for a timing and for choosing how a
     * file goes. */
    suspend fun routeNow(): String? = withContext(Dispatchers.IO) { pretendedRoute() ?: runCatching(routePath).getOrNull() }

    /** A route scripts/emulator-check.sh writes into the app's own folder
     * (`run-as`, so debug builds only): the emulator has no relay to be
     * behind, and what is done behind one is to be checked there. */
    private fun pretendedRoute(): String? {
        if (!org.connectbot.BuildConfig.DEBUG) return null
        val file = java.io.File(appContext?.filesDir ?: return null, "pretended-route")
        return runCatching { file.readText().trim() }.getOrNull()?.ifEmpty { null }
    }

    /** Files that came through the cloud storage, until it is said. */
    private val cameByStorage = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Set by [cancelActiveDownload], so a download that ends cancelled
     * says whether the person stopped it or the connection went. */
    @Volatile private var downloadCancelledByPerson = false

    private val _state = MutableStateFlow(TmuxState())
    val state: StateFlow<TmuxState> = _state.asStateFlow()

    private val _incomingPushFiles = MutableSharedFlow<String>(extraBufferCapacity = 32)

    /** Remote file paths pushed from the computer via `attache-host send <file>`. */
    val incomingPushFiles: SharedFlow<String> = _incomingPushFiles.asSharedFlow()

    private val _activeDownload = MutableStateFlow<FileDownloadProgress?>(null)
    val activeDownload: StateFlow<FileDownloadProgress?> = _activeDownload.asStateFlow()

    private val _completedDownloads = MutableSharedFlow<LocalInboxFile>(extraBufferCapacity = 16)
    val completedDownloads: SharedFlow<LocalInboxFile> = _completedDownloads.asSharedFlow()

    @Volatile private var currentDownloadJob: Job? = null

    @Volatile private var currentDownloadPath: String? = null
    private val downloadQueue = Channel<String>(Channel.UNLIMITED)
    private val activeOrQueuedPaths = java.util.Collections.synchronizedSet(linkedSetOf<String>())
    private val pendingPushTokensByPath = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val downloadSources = java.util.concurrent.ConcurrentHashMap<String, String>()

    @Volatile private var lastHandledPushToken: String =
        appContext?.let { AttacheFileStorage.getLastHandledPushToken(it) }.orEmpty()
    private val handledPushTokens = java.util.Collections.synchronizedSet(
        linkedSetOf<String>().apply {
            if (lastHandledPushToken.isNotEmpty()) add(lastHandledPushToken)
        },
    )
    private val pushCheckLock = Mutex()

    private val _tagRevisions = MutableStateFlow(TagRevisions())

    /** Every pane a person renamed, and its name, from attache-host's cards. */
    @Volatile private var renamedTitles: Map<String, String> = emptyMap()

    /** The host's agents, from the `agents --watch` the notifications keep. */
    @Volatile private var agents: List<org.attache.chat.AgentPane> = emptyList()

    /**
     * Moves whenever the host's tag list or some window's tags changed, as
     * the host's `agents --watch` says in its `tags` and `cards` lines
     * (attache-host 0.3.36, XueshiQiao/Attache#51) — told, never asked on a
     * timer, and nothing of it is in tmux.
     */
    val tagRevisions: StateFlow<TagRevisions> = _tagRevisions.asStateFlow()

    /** The `cards` line of a watch on this host: names the windows again by
     * the names people gave their panes, and says the window tags moved. */
    fun noteCards(cards: org.attache.chat.Cards) {
        val names = cards.names
        val tags = cards.tags.toString()
        if (names == renamedTitles && tags == _tagRevisions.value.windows) return
        renamedTitles = names
        _tagRevisions.update { it.copy(windows = tags, heard = it.heard + 1) }
        _state.update { s ->
            s.copy(
                sessions = s.sessions.map { session -> session.copy(windows = session.windows.map(::named)) },
                windows = s.windows.map(::named),
            )
        }
    }

    /** The `tags` line: the host's tag list changed. */
    fun noteTagList(list: String) {
        if (list == _tagRevisions.value.list) return
        _tagRevisions.update { it.copy(list = list, heard = it.heard + 1) }
    }

    private val _pushOffers = MutableStateFlow<List<PushOffer>>(emptyList())

    /** Files the computer pushed while the phone was away, found on
     * connecting. They wait here for a yes or no instead of starting at once:
     * a 72 MB video nobody asked for, pulled the moment a host opens, is what
     * the person sees as a host that will not load. */
    val pushOffers: StateFlow<List<PushOffer>> = _pushOffers.asStateFlow()

    /** Whether the check made on connecting has run. Pushes found by it are
     * offered; pushes that arrive later, while connected, download at once. */
    @Volatile private var connectPushCheckDone = false

    /** Scroll the finger has asked for, positive back in history. One
     * loop drains it and merges what has piled up for the same pane, so a
     * fast swipe becomes a few commands rather than one per frame. */
    private data class ScrollRequest(val pane: String, val lines: Int, val column: Int, val row: Int)
    private val scrollRequests = Channel<ScrollRequest>(Channel.UNLIMITED)
    private val startNanos = System.nanoTime()
    private fun nowMs(): Long = (System.nanoTime() - startNanos) / 1_000_000L

    @Volatile private var lastScrollActivityAtMs = -SCROLL_REFRESH_DEBOUNCE_MS

    private val sendLock = Mutex()

    /** Guarded by itself, together with [closed]: a command is either queued
     * before close drains the queue, or refused. */
    private val pending = ArrayDeque<CompletableDeferred<List<String>>>()
    private var closed = false

    /** Whether this channel has ended; a new one replaces it on reconnect. */
    val isClosed: Boolean get() = synchronized(pending) { closed }

    /** attache-host's absolute path on the host once it is installed and
     * current, or null when it could not be. */
    private val cliPath = CompletableDeferred<String?>()

    /**
     * The path of attache-host on the host, the program the chat mode reads
     * agents through, waiting for the check that runs on connect; null when
     * there is none that will do ([hostProblem] says which).
     */
    suspend fun cli(): String? = withTimeoutOrNull(CLI_WAIT_MS) { cliPath.await() }

    /**
     * The chat mode's one channel: `attache-host connect`, every watch and
     * question a stream of it (docs/phone-connection.md, step 1). Opened
     * once attache-host is found, again if it drops; while it is not up the
     * old ways serve (an exec channel per watch, run-shell per question).
     */
    val hostLink = org.attache.link.HostLink()

    /** Whether the link is being opened: a caller waits a moment for it
     * then, instead of opening a channel of its own. */
    @Volatile
    private var hostLinkComing = false

    /** The link if it is up, after waiting while it is being opened. */
    private suspend fun link(): org.attache.link.HostLink? {
        if (hostLink.ready.value) return hostLink
        if (!hostLinkComing) return null
        return hostLink.takeIf { it.awaitReady(LINK_WAIT_MS) }
    }

    /** `attache-host <args>` as one question on the link, its output and
     * exit; null when the link is not up (the caller goes the old way). */
    suspend fun viaLink(args: List<String>): Pair<ByteArray, org.attache.link.HostLink.Exit>? = link()?.call(args)?.also { org.attache.link.timingStep("answered") }

    private suspend fun keepHostLink(path: String) {
        val open = hostChannel ?: return
        val command = "'" + path.replace("'", "'\"'\"'") + "' connect"
        var wait = 1_000L
        while (true) {
            hostLinkComing = true
            val began = System.currentTimeMillis()
            var why = "could not open the channel"
            val opened = kotlinx.coroutines.coroutineScope {
                // A reconnect nobody tapped for has no screen to say it is
                // done; it is done when the link is, or it stayed open until
                // the next one and read "abandoned" after minutes.
                val ender = launch { if (hostLink.awaitReady(LINK_READY_WAIT_MS)) endReconnectFlow() }
                try {
                    part("daemon link") {
                        open(command) { stdout, write, stderr ->
                            why = hostLink.run(stdout, write)
                            val err = stderr().trim()
                            if (err.isNotEmpty()) why += " ($err)"
                        }
                    }
                } finally {
                    ender.cancel()
                }
            }
            hostLinkComing = false
            Timber.i("daemon link ended after %d ms: %s", System.currentTimeMillis() - began, if (opened) why else "not opened")
            if (System.currentTimeMillis() - began > 60_000) wait = 1_000L
            delay(wait)
            wait = minOf(wait * 2, 30_000L)
        }
    }

    /** Why [cli] is null on this host, in words for the person: no
     * attache-host, or one too old. */
    @Volatile
    var hostProblem: String? = null
        private set

    /** Says where attache-host is, once: the install on connect does, and a
     * test standing in for it. */
    internal fun cliInstalled(path: String?) {
        timing { org.attache.link.Timing.mark(it, if (path != null) "attache-host: ready" else "attache-host: not available") }
        // Without attache-host (or a channel for the link) there is no link
        // to wait for: the reconnect is as done as it gets.
        if (path == null || hostChannel == null) endReconnectFlow()
        cliPath.complete(path)
    }

    /** Ends this host's "reconnect host" flow, never an "open host" one:
     * that one ends when its list is drawn. */
    private fun endReconnectFlow() {
        timing { key -> if (org.attache.link.Timing.nameOf(key) == "reconnect host") org.attache.link.Timing.end(key) }
    }

    /** Runs [block] as the part [name] of this host's open Timing flow:
     * the channels it opens and the commands it runs are marked under it. */
    private suspend fun <T> part(name: String, block: suspend () -> T): T {
        val key = hostKey ?: return block()
        return kotlinx.coroutines.withContext(org.attache.link.TimingContext("host:$key", name)) { block() }
    }

    /** The Timing flow of this host's connection, if one is open. */
    private inline fun timing(block: (String) -> Unit) {
        hostKey?.let { block("host:$it") }
    }

    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private val jobs = mutableListOf<Job>()

    fun start() {
        synchronized(jobs) {
            jobs += scope.launch {
                try {
                    readLoop()
                } catch (e: Exception) {
                    if (e !is CancellationException) Timber.w(e, "tmux control channel failed")
                } finally {
                    close()
                }
            }
            jobs += scope.launch { drainStderr() }
            jobs += scope.launch {
                // Attaché: tmux sends a control client every byte every pane in
                // the session produces, while the terminal is drawn from its own
                // PTY channel. `no-output` is per-client and stops tmux sending
                // `%output` lines on this control channel at all, while keeping
                // command replies and layout/window notifications intact.
                try {
                    // Already set by the attach on tmux 3.2 and later (see
                    // `controlCommand`), and setting it again is the very
                    // command that can stall this channel; only an older
                    // tmux, which attached without it, is sent it here.
                    val flags = send("display-message -p '#{client_flags}'").firstOrNull().orEmpty()
                    timing { org.attache.link.Timing.mark(it, "tmux -C: first answer") }
                    if ("no-output" !in flags.split(',')) send("refresh-client -f no-output,ignore-size")
                    send(
                        "set-hook -g client-attached \"run-shell -b 'ps -eo pid=,ppid=,command= 2>/dev/null | awk \\\"\\\\\\\$2 == 1 && /tmux.*-C/ && !/attache-mobile-test/ { print \\\\\\\$1 }\\\" | xargs kill -9 2>/dev/null || true'\"",
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w("no-output failed: %s", e.message)
                }
                for (request in refreshRequests) {
                    while (true) {
                        val sinceScrollMs = nowMs() - lastScrollActivityAtMs
                        if (sinceScrollMs >= SCROLL_REFRESH_DEBOUNCE_MS) break
                        delay(SCROLL_REFRESH_DEBOUNCE_MS - sinceScrollMs)
                    }
                    refresh()
                }
            }
            jobs += scope.launch {
                val binDir = appContext?.let { AttacheFileStorage.getRemoteBinDir(it) } ?: "~/.local/bin"
                val autoSyncRules = appContext?.let { AttacheFileStorage.isAutoSyncAgentRulesEnabled(it) } ?: true
                val installed = try {
                    findAttacheHost(binDir)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Timber.w(e, "attache-host check failed")
                    null
                }
                if (installed != null && hostChannel != null) {
                    // Marked coming before cli() lets anyone through, so
                    // the first watches wait for the link, not a channel.
                    hostLinkComing = true
                    launch { keepHostLink(installed) }
                }
                cliInstalled(installed)
                val ctx = appContext
                if (installed != null && side != null && ctx != null && hostKey != null) {
                    // A child of this job, which is one of `jobs`: it ends
                    // with this connection.
                    launch { org.attache.link.DeviceLinks.keep(ctx, hostKey, installed, side) }
                }
                installRemoteSendHelper(binDir, autoSyncRules)
                handleRemotePushIfAny()
            }
            jobs += scope.launch {
                for (remotePath in downloadQueue) {
                    val ctx = appContext
                    if (ctx != null) {
                        currentDownloadPath = remotePath
                        val job = scope.launch {
                            try {
                                val displayName = remotePath.trim().substringAfterLast('/').ifBlank { "file" }
                                _activeDownload.value = FileDownloadProgress(displayName, 0L, 0L)
                                val timing = "recv:${remotePath.trim()}"
                                org.attache.link.Timing.ensure(timing, "receive file")
                                org.attache.link.Timing.mark(timing, "download started")
                                val began = System.nanoTime()
                                var bytes = 0L
                                downloadCancelledByPerson = false
                                val hadIt = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    java.io.File(AttacheFileStorage.getInboxDirectory(ctx), displayName).exists()
                                }
                                org.attache.link.Timing.attr(timing, "already in inbox", hadIt)
                                val source = downloadSources.remove(remotePath).orEmpty()
                                if (hadIt && source.startsWith("push")) {
                                    // Uploaded as a warning: the case asked about on
                                    // 2026-12-17, a file received once and pushed again.
                                    Timber.w(
                                        "A pushed file already in the inbox is being received again (%s; push %s)",
                                        source,
                                        pendingPushTokensByPath[remotePath]?.let(::pushTokenLabel) ?: "queue",
                                    )
                                }
                                val received = try {
                                    AttacheFileStorage.receiveRemoteFile(
                                        context = ctx,
                                        control = this@TmuxControl,
                                        remotePath = remotePath,
                                        onProgress = { progress ->
                                            bytes = progress.downloadedBytes
                                            _activeDownload.value = progress
                                        },
                                    )
                                } catch (e: CancellationException) {
                                    // Recorded here, or not at all: nothing after
                                    // this runs once the job is cancelled. Before,
                                    // a cancel was logged as a failure and its
                                    // timing left open until it read "abandoned".
                                    val why = if (downloadCancelledByPerson) "cancelled by the person" else "cancelled: the connection closed"
                                    org.attache.link.Timing.attr(timing, "bytes", bytes)
                                    org.attache.link.Timing.end(timing, why)
                                    Timber.i("Download %s: %s", why, remotePath)
                                    throw e
                                }
                                val ms = (System.nanoTime() - began) / 1_000_000
                                routeNow()?.let { org.attache.link.Timing.attr(timing, "path", it) }
                                org.attache.link.Timing.attr(timing, "bytes", bytes)
                                org.attache.link.Timing.attr(timing, "speed", org.attache.link.Timing.speed(bytes, ms))
                                org.attache.link.Timing.attr(timing, "type", displayName.substringAfterLast('.', "none").take(8))
                                if (received != null) org.attache.link.Timing.end(timing) else org.attache.link.Timing.fail(timing, if (isActive) "not received" else "cancelled")
                                val token = pendingPushTokensByPath.remove(remotePath)
                                if (received != null) {
                                    if (!token.isNullOrEmpty()) {
                                        lastHandledPushToken = token
                                        handledPushTokens.add(token)
                                        AttacheFileStorage.markPushTokenHandled(ctx, token)
                                    }
                                    _completedDownloads.tryEmit(received)
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                        val way = if (cameByStorage.remove(remotePath.trim())) "（经云存储）" else ""
                                        android.widget.Toast.makeText(
                                            ctx,
                                            "📥 Attaché 已收到文件: ${received.name}$way",
                                            android.widget.Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                } else {
                                    if (!token.isNullOrEmpty()) {
                                        handledPushTokens.remove(token)
                                        if (lastHandledPushToken == token) {
                                            lastHandledPushToken = ""
                                        }
                                    }
                                    // A cancel is the person's own doing; anything else
                                    // used to fail without a word.
                                    if (isActive) {
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                            android.widget.Toast.makeText(
                                                ctx,
                                                "文件没有下载成功: $displayName",
                                                android.widget.Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                    }
                                }
                            } finally {
                                activeOrQueuedPaths.remove(remotePath)
                                _activeDownload.value = null
                            }
                        }
                        currentDownloadJob = job
                        job.join()
                        currentDownloadJob = null
                        currentDownloadPath = null
                    } else {
                        activeOrQueuedPaths.remove(remotePath)
                        org.attache.link.Timing.end("recv:${remotePath.trim()}", "handed to the terminal screen")
                        _incomingPushFiles.tryEmit(remotePath)
                    }
                }
            }
            jobs += scope.launch {
                // Leading-edge + in-flight coalescing: the first scroll after
                // idle goes out immediately (0ms delay); while sendScroll awaits
                // tmux's reply (or within MIN_SCROLL_INTERVAL_MS on fast LAN),
                // subsequent requests pile up in scrollRequests and merge per
                // pane into a single `-N $n` command on the next iteration.
                var lastScrollStartedAtMs = -MIN_SCROLL_INTERVAL_MS
                for (first in scrollRequests) {
                    val elapsed = nowMs() - lastScrollStartedAtMs
                    if (elapsed < MIN_SCROLL_INTERVAL_MS) {
                        delay(MIN_SCROLL_INTERVAL_MS - elapsed)
                    }
                    val merged = LinkedHashMap<String, ScrollRequest>()
                    var next: ScrollRequest? = first
                    while (next != null) {
                        val r = next
                        merged[r.pane] = merged[r.pane]?.let { r.copy(lines = it.lines + r.lines) } ?: r
                        next = scrollRequests.tryReceive().getOrNull()
                    }
                    lastScrollStartedAtMs = nowMs()
                    lastScrollActivityAtMs = lastScrollStartedAtMs
                    for (r in merged.values) {
                        if (r.lines != 0) {
                            sendScroll(r)
                        }
                    }
                    lastScrollActivityAtMs = nowMs()
                }
            }
        }
        refreshRequests.trySend(Unit)
    }

    fun close() {
        cliPath.complete(null)
        val waiting = synchronized(pending) {
            if (closed) return
            closed = true
            pending.toList().also { pending.clear() }
        }
        waiting.forEach { it.cancel() }
        refreshRequests.close()
        scrollRequests.close()
        downloadQueue.close()
        synchronized(jobs) { jobs.toList() }.forEach { it.cancel() }
        session.close()
        onEnded(this)
    }

    suspend fun selectWindow(id: String) {
        // Ids cannot carry a quote, a space or a newline; a name could.
        require(WINDOW_ID.matches(id)) { "not a window id: $id" }
        send("select-window -t $id")
    }

    /**
     * Closes one pane and ends everything running in it, an agent mid-turn
     * included; there is no undo, so callers ask first. A chat is a pane,
     * not a window: the window's other panes stay, and tmux closes the
     * window itself only when this was its last pane.
     */
    suspend fun killPane(paneId: String) {
        require(PANE_ID.matches(paneId)) { "not a pane id: $paneId" }
        send("kill-pane -t $paneId")
        refresh()
    }

    /** [window] named by [WindowName][org.attache.chat.WindowName], from what
     * tmux and attache-host last said. */
    private fun named(window: TmuxWindow): TmuxWindow {
        val agent = agents.firstOrNull { it.windowId == window.id }
        val pane = agent?.paneId ?: window.paneId
        val renamed = renamedTitles[pane]
        return window.copy(
            name = org.attache.chat.WindowName.heading(renamed, agent, window.command, window.tmuxName),
            renamed = renamed != null,
        )
    }

    /** What the watch the notifications keep last said; every window is
     * named again from it. */
    fun noteAgents(list: List<org.attache.chat.AgentPane>) {
        agents = list
        _state.update { s ->
            val sessions = s.sessions.map { session -> session.copy(windows = session.windows.map(::named)) }
            s.copy(
                sessions = sessions,
                windows = s.windows.map(::named),
                recentWindows = updateRecentWindows(existing = s.recentWindows, current = null, validSessions = sessions),
            )
        }
    }

    /**
     * Renaming a window names the pane it is named after, through attache-host
     * (`rename`), so every client shows the new name; a blank [newName] gives
     * the title back to the program in the pane. True when it was renamed.
     */
    suspend fun renameWindow(windowId: String, newName: String): Boolean {
        require(WINDOW_ID.matches(windowId)) { "not a window id: $windowId" }
        val window = _state.value.sessions.flatMap { it.windows }.firstOrNull { it.id == windowId }
        val pane = agents.firstOrNull { it.windowId == windowId }?.paneId
            ?: window?.paneId?.takeIf { PANE_ID.matches(it) }
            ?: return false
        val ok = org.attache.chat.AttacheHost.rename(this, pane, newName)
        refresh()
        return ok
    }

    /**
     * Sends [text] to any tmux [windowId] (even in a background session) using a
     * named tmux paste buffer (`attache_share`) so multi-line text and special
     * characters arrive intact in `gemini` / `claude` / shell prompts.
     */
    suspend fun sendPromptToWindow(
        windowId: String,
        text: String,
        switchToTarget: Boolean = false,
        submitWithEnter: Boolean = true,
    ) {
        require(WINDOW_ID.matches(windowId)) { "not a window id: $windowId" }
        if (switchToTarget) {
            switchTo(windowId)
            delay(80)
        }
        val inMode = try {
            send("display-message -p -t ${shSingleQuote(windowId)} '#{pane_in_mode}'")
                .firstOrNull()?.trim() == "1"
        } catch (_: Exception) {
            false
        }
        if (inMode) {
            try {
                send("send-keys -X -t ${shSingleQuote(windowId)} cancel")
            } catch (_: Exception) {
            }
        }
        val singleLineText = text.replace(Regex("[\\r\\n]+"), " ").trim()
        if (singleLineText.isNotEmpty()) {
            send("set-buffer -b attache_share -- ${shSingleQuote(singleLineText)}")
            send("paste-buffer -d -p -b attache_share -t ${shSingleQuote(windowId)}")
        }
        if (submitWithEnter) {
            delay(180)
            send("send-keys -t ${shSingleQuote(windowId)} Enter")
        }
        refresh()
    }

    private fun shSingleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    suspend fun newWindow() {
        val session = _state.value.sessionId ?: return
        // Quoted: unquoted, tmux's parser would read `$3` as a variable.
        send("new-window -t '$session:' -c '#{pane_current_path}'")
    }

    /** [newWindow], answering with the new window's id (`@7`) so the caller
     * can go to it; null when tmux made one and did not name it. */
    suspend fun newWindowId(): String? {
        val session = _state.value.sessionId ?: return null
        return send("new-window -P -F '#{window_id}' -t '$session:' -c '#{pane_current_path}'")
            .firstOrNull()?.trim()?.takeIf { WINDOW_ID.matches(it) }
    }

    /** The window after (or before) the active one, wrapping as tmux's own
     * `prefix n` / `prefix p` do. */
    suspend fun stepWindow(forward: Boolean) {
        val session = _state.value.sessionId ?: return
        send("${if (forward) "next-window" else "previous-window"} -t '$session'")
    }

    suspend fun uploadImage(
        bytes: ByteArray,
        ext: String,
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): String? {
        if (bytes.isEmpty()) return null
        val safeExt = ext.lowercase().takeIf { it.matches(Regex("^[a-z0-9]{1,8}$")) } ?: "png"
        return upload(UploadSource("image.$safeExt", bytes.size.toLong()) { bytes.inputStream() }, onProgress)
    }

    /** Sends any file — a photo, a video, a PDF — to `/tmp` on the host,
     * read a chunk at a time, and answers its path there. */

    /**
     * A way to open SFTP sessions for one transfer, and to close them all
     * after: null when there is no attache-host to run `sftp` with.
     */
    private fun sftpSessions(): Pair<suspend () -> RemoteFiles, () -> Unit>? {
        val open = sftp ?: return null
        val path = if (cliPath.isCompleted) runCatching { cliPath.getCompleted() }.getOrNull() else null
        path ?: return null
        val command = "'" + path.replace("'", "'\"'\"'") + "' sftp"
        val opened = mutableListOf<SftpChannel>()
        val next: suspend () -> RemoteFiles = {
            synchronized(opened) { opened.forEach { it.close("a new session") } }
            val c = open(command) ?: throw java.io.IOException("no SFTP session")
            synchronized(opened) { opened += c }
            c
        }
        return next to { synchronized(opened) { opened.forEach { it.close() } } }
    }

    /**
     * attache-host's `storage`, when a file is better off not going through
     * SSH: the way to the host is a relay right now, asked for each file
     * because the phone moves. Null else, and without the link.
     */
    private suspend fun storageHost(): StorageHost? {
        if (!StorageTransfer.isRelayed(routeNow())) return null
        val link = link() ?: return null
        return { args, onLine ->
            val pending = java.io.ByteArrayOutputStream()
            link.stream(listOf("storage") + args) { bytes ->
                for (b in bytes) {
                    if (b != '\n'.code.toByte()) {
                        pending.write(b.toInt())
                        continue
                    }
                    // An attache-host from before `storage` answers in words.
                    val line = runCatching { org.json.JSONObject(pending.toString("UTF-8")) }.getOrNull()
                    pending.reset()
                    if (line != null) onLine(line)
                }
            } != null
        }
    }

    /**
     * A file from the phone to `/tmp` on the host; its path there. Through
     * the host's cloud storage when it has one and a relay is in the way,
     * else over SFTP on the second connection, carrying on after a dropped session;
     * the old way (an exec channel on this connection) only when SFTP
     * could not even start. [onStorage] is told when it was the storage.
     */
    suspend fun uploadFile(
        source: UploadSource,
        onStorage: () -> Unit = {},
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): String? {
        storageHost()?.let { host -> StorageTransfer.upload(host, source, onProgress) }?.let {
            org.attache.link.timingAttr("via", "storage")
            onStorage()
            return it
        }
        val (open, closeAll) = sftpSessions() ?: return upload(source, onProgress)
        val rand = "%04x".format(kotlin.random.Random.nextInt(0x10000))
        val remote = "/tmp/attache-${System.currentTimeMillis()}-$rand-${source.remoteName}"
        val input = try {
            source.open()
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            SftpTransfer.upload(open, remote, input, source.size, onProgress)
            remote
        } catch (e: TransferFailed) {
            Timber.w(e, "sftp upload failed after %d bytes", e.done)
            if (e.done == 0L) upload(source, onProgress) else null
        } finally {
            runCatching { input.close() }
            closeAll()
        }
    }

    /**
     * A file from the host into [output]. Through the host's cloud storage
     * when it has one and a relay is in the way, else (or for what is left
     * when that fails half-way) over SFTP on the second
     * connection, carrying on after a dropped session; the old way (`cat` on
     * a connection of its own) only when SFTP could not even start, so
     * nothing is written twice.
     */
    suspend fun downloadRemoteFile(
        remotePath: String,
        output: java.io.OutputStream,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Boolean {
        val trimmed = remotePath.trim()
        val rest = storageHost()?.let { host ->
            kotlinx.coroutines.withContext(org.attache.link.TimingContext("recv:$trimmed", "storage")) {
                val left = StorageTransfer.download(host, trimmed, output, onProgress)
                org.attache.link.timingAttr("via", if (left == null) "storage" else "ssh: ${left.why}")
                if (left != null) Timber.i("not through the storage after %d bytes: %s", left.from, left.why)
                if (left == null) cameByStorage += trimmed
                left
            } ?: return true
        }
        val from = rest?.from ?: 0L
        val (open, closeAll) = sftpSessions() ?: return from == 0L && download(remotePath, output, onProgress)
        // SFTP has no `~`: relative paths are from the server's folder, HOME.
        val path = if (trimmed.startsWith("~/")) trimmed.removePrefix("~/") else trimmed
        return kotlinx.coroutines.withContext(org.attache.link.TimingContext("recv:$trimmed", "sftp")) {
            try {
                SftpTransfer.download(open, path, output, from, rest?.size ?: 0L, onProgress)
                true
            } catch (e: TransferFailed) {
                Timber.w(e, "sftp download failed after %d bytes", e.done)
                if (e.done == 0L) download(remotePath, output, onProgress) else false
            } finally {
                closeAll()
            }
        }
    }

    /**
     * [source] says who asked for the file, on its "receive file" timing: a
     * file received twice could not be told apart from a person tapping
     * Download again (2026-12-17), and asking the person was no answer.
     */
    fun enqueueDownload(remotePath: String, source: String) {
        val trimmed = remotePath.trim()
        if (trimmed.isNotEmpty() && activeOrQueuedPaths.add(trimmed)) {
            // From here: the time a file waits behind others counts too.
            org.attache.link.Timing.start("recv:$trimmed", "receive file")
            org.attache.link.Timing.attr("recv:$trimmed", "source", source)
            downloadSources[trimmed] = source
            pendingPushTokensByPath[trimmed]?.let { token ->
                org.attache.link.Timing.attr("recv:$trimmed", "push", pushTokenLabel(token))
            }
            downloadQueue.trySend(trimmed)
        }
    }

    /** A push token without its path, and how old it is: `<epoch>-<pid>, 95 s old`. */
    private fun pushTokenLabel(token: String): String {
        val id = token.substringBefore(':')
        val epoch = id.substringBefore('-').toLongOrNull() ?: return id
        return "$id, ${System.currentTimeMillis() / 1000L - epoch} s old"
    }

    private fun enqueueAutoPushDownload(remotePath: String, pushToken: String? = null, ask: Boolean = false) {
        val trimmed = remotePath.trim()
        if (trimmed.isEmpty()) return
        // Every refresh checks again and sees the same unanswered token; a
        // file still waiting on the person must not be answered for them.
        if (_pushOffers.value.any { it.remotePath == trimmed }) return
        if (appContext != null && hostKey != null) AttacheFileStorage.recordPushedPath(appContext, hostKey, trimmed)
        if (AttacheFileStorage.isAlreadyInstalledOrOlderAttacheApk(trimmed)) {
            Timber.i("Skipping auto-download of already-installed Attaché APK: %s", trimmed)
            if (!pushToken.isNullOrEmpty()) {
                lastHandledPushToken = pushToken
                handledPushTokens.add(pushToken)
                appContext?.let { AttacheFileStorage.markPushTokenHandled(it, pushToken) }
            }
            return
        }
        if (!pushToken.isNullOrEmpty()) {
            pendingPushTokensByPath[trimmed] = pushToken
        }
        if (ask) {
            val ctx = appContext
            if (ctx != null) {
                val label = pushToken?.let(::pushTokenLabel) ?: "queue"
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val name = trimmed.substringAfterLast('/')
                    if (java.io.File(AttacheFileStorage.getInboxDirectory(ctx), name).exists()) {
                        Timber.w("Offering a pushed file already in the inbox (push %s)", label)
                    }
                }
            }
            _pushOffers.update { offers ->
                if (offers.any { it.remotePath == trimmed }) offers else offers + PushOffer(trimmed, null)
            }
            return
        }
        enqueueDownload(trimmed, if (pushToken.isNullOrEmpty()) "push queue" else "push")
    }

    /** Downloads every offered file. */
    fun acceptPushOffers() {
        _pushOffers.getAndUpdate { emptyList() }.forEach { enqueueDownload(it.remotePath, "push, accepted when offered") }
    }

    /** Declines every offered file, for good: the same as cancelling it. */
    fun declinePushOffers() {
        _pushOffers.getAndUpdate { emptyList() }.forEach { offer ->
            pendingPushTokensByPath.remove(offer.remotePath)?.let(::markPushHandled)
        }
    }

    private fun markPushHandled(token: String) {
        lastHandledPushToken = token
        handledPushTokens.add(token)
        appContext?.let { AttacheFileStorage.markPushTokenHandled(it, token) }
    }

    /** Fills in the size of each offered file, so the question can say how
     * much it would pull over what may be a slow relay. */
    private suspend fun measurePushOffers() {
        val paths = _pushOffers.value.filter { it.sizeBytes == null }.map { it.remotePath }
        if (paths.isEmpty()) return
        val quoted = paths.joinToString(" ") { "'" + it.replace("'", "'\"'\"'") + "'" }
        val out = try {
            exec("for f in $quoted; do if [ -f \"${'$'}f\" ]; then wc -c < \"${'$'}f\"; else echo -1; fi; done")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        } ?: return
        val sizes = paths.zip(out.lines().map { it.trim().toLongOrNull() }).toMap()
        _pushOffers.update { offers ->
            offers.map { offer -> if (offer.sizeBytes == null) offer.copy(sizeBytes = sizes[offer.remotePath]) else offer }
        }
    }

    fun cancelActiveDownload() {
        // A cancel answers the push as surely as a finished download does.
        // Unrecorded, the host's @attache_push still names the file on the
        // next connection and the whole download starts again from byte 0.
        currentDownloadPath?.let { pendingPushTokensByPath.remove(it) }?.let(::markPushHandled)
        if (currentDownloadJob?.isActive == true) downloadCancelledByPerson = true
        currentDownloadJob?.cancel()
        currentDownloadJob = null
        activeOrQueuedPaths.clear()
        _activeDownload.value = null
    }

    /**
     * Queries the active pane's current working directory (`#{pane_current_path}`).
     */
    suspend fun queryActivePanePath(): String {
        val pane = _state.value.activePane?.id
        val targetArg = if (pane != null && PANE_ID.matches(pane)) "-t $pane " else ""
        val path = try {
            send("display-message -p $targetArg'#{pane_current_path}'").firstOrNull()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (path.isNotEmpty()) {
            _state.value = _state.value.copy(activePanePath = path)
        }
        return path.ifEmpty { _state.value.activePanePath }
    }

    /**
     * Lists files on the remote host for one-tap downloading to the phone/Pad.
     * - When [recentArtifactsOnly] is false, lists regular files directly in [directory]
     *   (or the active pane's current directory when null/blank), newest first.
     * - When [recentArtifactsOnly] is true, recursively scans up to depth 5 under [directory]
     *   for APKs, images, videos, archives, and PDFs (`.apk`, `.mp4`, `.mov`, `.mkv`, `.webm`,
     *   `.png`, `.jpg`, `.jpeg`, `.webp`, `.gif`, `.pdf`, `.zip`), newest first.
     */
    suspend fun listRemoteFiles(
        directory: String? = null,
        recentArtifactsOnly: Boolean = false,
    ): Pair<String, List<RemoteFileEntry>> {
        val rawDir = directory?.trim()?.takeIf { it.isNotEmpty() } ?: queryActivePanePath().ifEmpty { "~" }
        val quotedDir = "'" + rawDir.replace("'", "'\"'\"'") + "'"
        val perlScript = if (recentArtifactsOnly) {
            """
            use File::Find;
            use Cwd qw(abs_path);
            my ${'$'}d = ${'$'}ARGV[0];
            ${'$'}d =~ s{^~(?=/|${'$'})}{${'$'}ENV{HOME}};
            my @roots = (${'$'}d);
            for my ${'$'}extra ("${'$'}ENV{HOME}/Downloads", "/tmp") {
              push @roots, ${'$'}extra if -d ${'$'}extra && ${'$'}extra ne ${'$'}d;
            }
            my %seen;
            my @out;
            for my ${'$'}root (@roots) {
              next unless -d ${'$'}root;
              my ${'$'}maxDepth = (${'$'}root eq "/tmp" || ${'$'}root eq "${'$'}ENV{HOME}/Downloads") ? 2 : 5;
              # File::Find does not enter a root that is a symlink, and on
              # macOS /tmp is one (to /private/tmp): nothing in it was listed.
              ${'$'}root = abs_path(${'$'}root) // ${'$'}root;
              find({
                preprocess => sub {
                  my ${'$'}rel = ${'$'}File::Find::dir;
                  ${'$'}rel =~ s{^\Q${'$'}root\E/?}{};
                  my ${'$'}depth = (${'$'}rel eq '' ? 0 : scalar(split('/', ${'$'}rel)));
                  return () if ${'$'}depth >= ${'$'}maxDepth;
                  return grep { ${'$'}_ !~ /^\./ && ${'$'}_ ne 'node_modules' && ${'$'}_ ne 'caches' && ${'$'}_ ne 'intermediates' } @_;
                },
                wanted => sub {
                  return unless -f ${'$'}_;
                  return unless /\.(apk|mp4|mov|mkv|webm|png|jpe?g|webp|gif|pdf|zip|txt|md|log|json)$/i;
                  my ${'$'}full = ${'$'}File::Find::name;
                  return if ${'$'}seen{${'$'}full}++;
                  my @s = stat(${'$'}_);
                  push @out, [${'$'}full, ${'$'}_, ${'$'}s[7] || 0, ${'$'}s[9] || 0] if @s;
                }
              }, ${'$'}root);
            }
            @out = sort { ${'$'}b->[3] <=> ${'$'}a->[3] } @out;
            splice(@out, 60) if @out > 60;
            print "DIR:${'$'}d (+ ~/Downloads, /tmp)\n";
            for my ${'$'}r (@out) { print join("\x01", @{${'$'}r}, "F") . "\n"; }
            """.trimIndent()
        } else {
            """
            my ${'$'}d = ${'$'}ARGV[0];
            ${'$'}d =~ s{^~(?=/|${'$'})}{${'$'}ENV{HOME}};
            ${'$'}d =~ s{/+${'$'}}{} if length(${'$'}d) > 1;
            my (@dirs, @files);
            if (opendir(my ${'$'}dh, ${'$'}d)) {
              while (my ${'$'}f = readdir(${'$'}dh)) {
                next if ${'$'}f =~ /^\./;
                my ${'$'}p = "${'$'}d/${'$'}f";
                my @s = stat(${'$'}p);
                next unless @s;
                if (-d ${'$'}p) {
                  push @dirs, [${'$'}p, ${'$'}f, 0, ${'$'}s[9] || 0, "D"];
                } elsif (-f ${'$'}p) {
                  push @files, [${'$'}p, ${'$'}f, ${'$'}s[7] || 0, ${'$'}s[9] || 0, "F"];
                }
              }
              closedir(${'$'}dh);
            }
            @dirs = sort { ${'$'}b->[3] <=> ${'$'}a->[3] } @dirs;
            @files = sort { ${'$'}b->[3] <=> ${'$'}a->[3] } @files;
            my @out = (@dirs, @files);
            splice(@out, 100) if @out > 100;
            print "DIR:${'$'}d\n";
            for my ${'$'}r (@out) { print join("\x01", @{${'$'}r}) . "\n"; }
            """.trimIndent()
        }
        val quotedPerl = "'" + perlScript.replace("'", "'\"'\"'") + "'"
        val output = exec("perl -e $quotedPerl $quotedDir") ?: return rawDir to emptyList()
        return parseRemoteListing(output, rawDir)
    }

    /**
     * The files this computer pushed with `attache-host send` lately, newest first,
     * wherever they are on it — the list a declined or cancelled push can be
     * fetched again from. Files no longer on the computer are left out.
     */
    suspend fun listPushedFiles(): List<RemoteFileEntry> {
        val ctx = appContext ?: return emptyList()
        val key = hostKey ?: return emptyList()
        val paths = AttacheFileStorage.getPushedPaths(ctx, key)
        if (paths.isEmpty()) return emptyList()
        val perlScript = "for my ${'$'}p (@ARGV) { my @s = stat(${'$'}p); next unless @s && -f _; " +
            "(my ${'$'}n = ${'$'}p) =~ s{.*/}{}; print join(\"\\x01\", ${'$'}p, ${'$'}n, ${'$'}s[7], ${'$'}s[9], \"F\"), \"\\n\"; }"
        val quote = { text: String -> "'" + text.replace("'", "'\"'\"'") + "'" }
        val output = exec("perl -e ${quote(perlScript)} ${paths.joinToString(" ") { quote(it) }}") ?: return emptyList()
        return parseRemoteListing(output, "").second
    }

    private fun parseRemoteListing(output: String, rawDir: String): Pair<String, List<RemoteFileEntry>> {
        var resolvedDir = rawDir
        val entries = mutableListOf<RemoteFileEntry>()
        for (line in output.lineSequence()) {
            val trimmed = line.trimEnd('\r')
            if (trimmed.startsWith("DIR:")) {
                resolvedDir = trimmed.removePrefix("DIR:").ifBlank { rawDir }
                continue
            }
            val parts = trimmed.split(SEP)
            if (parts.size >= 4) {
                val size = parts[2].toLongOrNull() ?: continue
                val mtime = parts[3].toLongOrNull() ?: 0L
                val isDir = parts.getOrNull(4) == "D"
                entries += RemoteFileEntry(
                    path = parts[0],
                    name = parts[1],
                    sizeBytes = size,
                    modifiedEpochSec = mtime,
                    isDirectory = isDir,
                )
            }
        }
        return resolvedDir to entries
    }

    /**
     * Finds the attache-host the TUI or Homebrew put on the host and runs
     * its `setup` (Claude's status line; the privacy guard, where it is on,
     * follows the build). Null, with [hostProblem] saying why, when there
     * is none or it is older than the app needs: the phone installs nothing
     * (XueshiQiao/Attache AGENTS.md, "The phone works only beside the TUI").
     */
    private suspend fun findAttacheHost(remoteBinDir: String): String? {
        val printed = part("attache-host check") { exec(AttacheHostFinder.probe(remoteBinDir)) } ?: run {
            hostProblem = "The host did not answer the check for attache-host."
            return null
        }
        val choice = AttacheHostFinder.choose(printed)
        timing {
            org.attache.link.Timing.mark(it, "attache-host: version checked")
            org.attache.link.Timing.attr(it, "attache_host", choice.toString())
        }
        hostProblem = AttacheHostFinder.advice(choice)
        val found = choice as? AttacheHostFinder.Choice.Found ?: run {
            Timber.w("attache-host on this host will not do: %s", choice)
            return null
        }
        val setup = part("attache-host setup") { exec("'" + found.path.replace("'", "'\"'\"'") + "' setup") }
        timing { org.attache.link.Timing.mark(it, "attache-host: setup done") }
        Timber.i("attache-host %s at %s; setup: %s", found.version, found.path, setup?.trim())
        return found.path
    }

    /**
     * Makes the computer able to send files to the phone with
     * `attache-host send` (attache-cli 0.3.36 dropped the `attache-send` name,
     * XueshiQiao/Attache#53, and attache-cli became attache-host in 0.4.0):
     * puts [remoteBinDir] (default `~/.local/bin`, where attache-host is
     * installed) on the tmux server's global `PATH`, takes away an
     * `attache-send` this app put there before (a link to attache-cli, or its
     * own script), and optionally writes the usage rule into
     * `~/.claude/CLAUDE.md` and `~/.gemini/GEMINI.md` on the host — or turns
     * a rule it wrote earlier for `attache-send` or `attache-cli send` into
     * the new one — so an agent there sends files out of the box.
     */
    suspend fun installRemoteSendHelper(
        remoteBinDir: String = "~/.local/bin",
        syncAgentRules: Boolean = true,
    ): Boolean {
        val cleanBinDir = remoteBinDir.trim().ifBlank { "~/.local/bin" }
        val quotedBinDir = "'" + cleanBinDir.replace("'", "'\"'\"'") + "'"
        val d = "$"
        val syncFlag = if (syncAgentRules) "1" else "0"
        val script = """
            RAW_BIN=$quotedBinDir
            case "${d}RAW_BIN" in
              "~"*) BIN_DIR="${d}HOME$d{RAW_BIN#\~}" ;;
              *) BIN_DIR="${d}RAW_BIN" ;;
            esac
            OLD="${d}BIN_DIR/attache-send"
            if [ -L "${d}OLD" ] && [ "$d(readlink "${d}OLD")" = attache-cli ]; then rm -f "${d}OLD"; fi
            if [ -f "${d}OLD" ] && grep -q "Attaché mobile inbox" "${d}OLD" 2>/dev/null; then rm -f "${d}OLD"; fi
            if [ -L /tmp/attache-send ]; then rm -f /tmp/attache-send; fi
            export PATH=/opt/homebrew/bin:/usr/local/bin:${d}PATH
            tmux ${tmuxSocket?.let { "-L $it " } ?: ""}set-environment -g PATH "${d}BIN_DIR:/opt/homebrew/bin:/usr/local/bin:${d}PATH" 2>/dev/null || true
            if [ "$syncFlag" = "1" ]; then
              for RFILE in "${d}HOME/.claude/CLAUDE.md" "${d}HOME/.gemini/GEMINI.md"; do
                RDIR=$d(dirname "${d}RFILE")
                mkdir -p "${d}RDIR" 2>/dev/null || true
                if [ -f "${d}RFILE" ] && grep -qE '/(attache-send|attache-cli send) "<文件绝对路径>"' "${d}RFILE" 2>/dev/null; then
                  perl -pi -e 's{/(?:attache-send|attache-cli send) "<文件绝对路径>"}{/attache-host send "<文件绝对路径>"}g' "${d}RFILE" 2>/dev/null || true
                elif [ ! -f "${d}RFILE" ] || ! grep -q "attache-host send" "${d}RFILE" 2>/dev/null; then
                  printf '\n## 向手机 / Pad 发送文件 (Attaché File Transfer)\n- 当用户要求「把这个文件发给我」「传到我手机上」「发到 Pad 上」「把 APK / 视频 / 图片发给我」时，直接运行：\n  `%s/attache-host send "<文件绝对路径>"`\n- 该命令会通过 tmux 触发用户的 Attaché 移动端自动将文件流式下载到手机/Pad 的公共收件箱目录。\n' "${d}BIN_DIR" >> "${d}RFILE"
                fi
              done
            fi
            echo "OK:${d}BIN_DIR/attache-host"
        """.trimIndent()
        return try {
            exec(script)?.contains("OK:") == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Atomically drains `~/.local/state/attache/outbox.queue` on the remote host (and
     * the queue's place before attache-host 0.3.36, `~/.local/share/attache`) and
     * enqueues each file path for background download into `Download/Attache/`.
     */
    private suspend fun drainRemotePushQueue(pushToken: String? = null, ask: Boolean = false): List<String> {
        val d = "$"
        val out = try {
            exec(
                """
                for Q in "${d}HOME/.local/state/attache/outbox.queue" "${d}HOME/.local/share/attache/outbox.queue"; do
                  if [ -s "${d}Q" ]; then
                    mv "${d}Q" "${d}Q.draining.${d}$d" 2>/dev/null && cat "${d}Q.draining.${d}$d" && rm -f "${d}Q.draining.${d}$d"
                  fi
                done
                """.trimIndent(),
            )
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val paths = out.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("/") }
            .distinct()
            .toList()
        paths.forEach { enqueueAutoPushDownload(it, pushToken, ask) }
        return paths
    }

    private suspend fun handleRemotePushIfAny() {
        pushCheckLock.withLock {
            val onConnect = !connectPushCheckDone
            checkRemotePush(ask = onConnect)
            connectPushCheckDone = true
        }
        measurePushOffers()
    }

    private suspend fun checkRemotePush(ask: Boolean) {
        val pushValue = send("show-options -gqv @attache_push").firstOrNull()?.trim().orEmpty()
        if (pushValue.isEmpty()) {
            drainRemotePushQueue(ask = ask)
            return
        }
        val alreadyHandled = pushValue == lastHandledPushToken ||
            handledPushTokens.contains(pushValue) ||
            (appContext != null && AttacheFileStorage.isPushTokenHandled(appContext, pushValue))
        if (alreadyHandled) {
            lastHandledPushToken = pushValue
            return
        }
        val isFirstObservation = lastHandledPushToken.isEmpty()
        val tokenEpoch = pushValue.substringBefore('-').toLongOrNull()
        val isStaleOnConnect = isFirstObservation &&
            tokenEpoch != null &&
            tokenEpoch >= 1_700_000_000L &&
            (System.currentTimeMillis() / 1000L - tokenEpoch) > 600L
        val drained = drainRemotePushQueue(pushValue, ask)
        if (!isStaleOnConnect) {
            val colonIdx = pushValue.indexOf(':')
            val remotePath = if (colonIdx >= 0) pushValue.substring(colonIdx + 1).trim() else pushValue
            if (remotePath.startsWith("/") && remotePath !in drained) {
                enqueueAutoPushDownload(remotePath, pushValue, ask)
            }
        } else {
            lastHandledPushToken = pushValue
            handledPushTokens.add(pushValue)
            appContext?.let { AttacheFileStorage.markPushTokenHandled(it, pushValue) }
        }
    }

    suspend fun split(sideBySide: Boolean) {
        val pane = _state.value.activePane ?: return
        send("split-window ${if (sideBySide) "-h" else "-v"} -t ${pane.id} -c '#{pane_current_path}'")
    }

    suspend fun toggleZoom() {
        val pane = _state.value.activePane ?: return
        send("resize-pane -Z -t ${pane.id}")
    }

    suspend fun nextPane() {
        val panes = _state.value.panes
        if (panes.size < 2) return
        val next = panes[(panes.indexOfFirst { it.active } + 1) % panes.size]
        send("select-pane -t ${next.id}")
    }

    /** The pane drawn at a cell of the terminal, from tmux's own geometry:
     * the terminal library sends tmux no mouse events at all, so nothing
     * else knows. A zoomed window shows only its active pane. Assumes the
     * status line is at the bottom. */
    fun paneAt(column: Int, row: Int): TmuxPane? {
        val current = _state.value
        if (current.zoomed) return current.activePane
        return current.panes.firstOrNull {
            column in it.left until it.left + it.width && row in it.top until it.top + it.height
        }
    }

    /** Makes [paneId] its window's active pane: the terminal then opens on
     * that pane of a window split into several, not on whichever was last
     * active. Kept zoomed when the window is (a plain select-pane unzooms;
     * measured on tmux next-3.9). */
    suspend fun selectPane(paneId: String) {
        require(PANE_ID.matches(paneId)) { "not a pane id: $paneId" }
        send("select-pane -Z -t $paneId")
    }

    suspend fun selectPaneAt(column: Int, row: Int) {
        val pane = paneAt(column, row) ?: return
        if (!pane.active) send("select-pane -t ${pane.id}")
    }

    suspend fun exitCopyMode() {
        val pane = _state.value.activePane ?: return
        if (pane.inMode) {
            updatePaneFlags(pane.id, inMode = false)
            send("send-keys -X -t ${pane.id} cancel")
        }
    }

    /**
     * Captures the active pane's visible screen plus up to [historyLines] of
     * scrollback as plain text, joining wrapped lines (`-J`) and stripping
     * trailing blank lines so the user can freely select and copy across pages.
     */
    suspend fun capturePaneText(historyLines: Int = 500): String {
        val pane = _state.value.activePane?.id ?: return ""
        require(PANE_ID.matches(pane)) { "not a pane id: $pane" }
        val count = historyLines.coerceIn(50, 5000)
        return send("capture-pane -p -J -S -$count -t $pane")
            .dropLastWhile { it.isBlank() }
            .joinToString("\n")
    }

    /** Scrolls the given pane, positive back in history, as a mouse
     * wheel over it would — the pane is not selected. [column] and [row]
     * are where the finger is, 1-based within the pane. Non-suspending, for
     * a gesture. */
    fun scroll(paneId: String, lines: Int, column: Int, row: Int) {
        require(PANE_ID.matches(paneId)) { "not a pane id: $paneId" }
        if (lines != 0) {
            lastScrollActivityAtMs = nowMs()
            scrollRequests.trySend(ScrollRequest(paneId, lines, column.coerceAtLeast(1), row.coerceAtLeast(1)))
        }
    }

    private fun updatePaneFlags(
        paneId: String,
        inMode: Boolean? = null,
        mouseAnyFlag: Boolean? = null,
        mouseSgrFlag: Boolean? = null,
        alternateOn: Boolean? = null,
    ): TmuxPane? {
        val current = _state.value
        var updatedPane: TmuxPane? = null
        val newPanes = current.panes.map { p ->
            if (p.id != paneId) {
                p
            } else {
                p.copy(
                    inMode = inMode ?: p.inMode,
                    mouseAnyFlag = mouseAnyFlag ?: p.mouseAnyFlag,
                    mouseSgrFlag = mouseSgrFlag ?: p.mouseSgrFlag,
                    alternateOn = alternateOn ?: p.alternateOn,
                ).also { updatedPane = it }
            }
        }
        if (updatedPane != null && newPanes != current.panes) {
            _state.value = current.copy(panes = newPanes)
        }
        return updatedPane
    }

    private suspend fun queryPaneFlags(paneId: String): TmuxPane? {
        val line = send(
            "display-message -p -t $paneId '#{pane_in_mode}$SEP#{mouse_any_flag}$SEP#{mouse_sgr_flag}$SEP#{alternate_on}'",
        ).firstOrNull() ?: return _state.value.panes.firstOrNull { it.id == paneId }
        val f = line.split(SEP)
        if (f.size < 4) return _state.value.panes.firstOrNull { it.id == paneId }
        return updatePaneFlags(
            paneId = paneId,
            inMode = f[0] == "1",
            mouseAnyFlag = f[1] == "1",
            mouseSgrFlag = f[2] != "0",
            alternateOn = f[3] == "1",
        )
    }

    @Volatile private var lastScrollSentAtMs = -10_000L

    /**
     * Dispatches a scroll using flat single-block tmux commands so each `send`
     * produces exactly one `%begin ... %end` reply block on tmux 3.6a (nested
     * `if-shell -F` and `;` chains emit 2-5 blocks per call, desynchronizing
     * `pending`).
     *
     *   in copy mode already       → scroll tmux's history (`send-keys -X`)
     *   program reads the mouse    → send wheel events (`send-keys -H -N`)
     *   on the alternate screen    → send Up / Down keys
     *   otherwise (going back)     → enter `copy-mode -e` then `scroll-up`
     */
    private suspend fun sendScroll(request: ScrollRequest) {
        val (paneId, lines, column, row) = request
        if (lines == 0) return
        val n = abs(lines)
        val up = lines > 0
        val now = nowMs()
        val isNewGesture = now - lastScrollSentAtMs > 400L
        lastScrollSentAtMs = now
        try {
            var pane = _state.value.panes.firstOrNull { it.id == paneId }
            val wasMouseAny = pane?.mouseAnyFlag == true
            // Refresh live flags once at the start of a new gesture when not
            // already in copy-mode, in case a full-screen TUI (Claude Code /
            // Antigravity) was started or exited inside the shell pane since
            // the last window refresh.
            if (pane == null || (!pane.inMode && !pane.mouseAnyFlag && isNewGesture)) {
                pane = queryPaneFlags(paneId) ?: pane
            }
            if (pane == null) return
            when {
                pane.inMode -> {
                    try {
                        send("send-keys -X -N $n -t $paneId ${if (up) "scroll-up" else "scroll-down"}")
                    } catch (e: TmuxCommandError) {
                        // `copy-mode -e` exits automatically at the bottom of
                        // history; clear cached `inMode` if a trailing swipe
                        // arrives after it exited.
                        updatePaneFlags(paneId, inMode = false)
                    }
                }

                pane.mouseAnyFlag -> {
                    val ticks = if (!wasMouseAny) (n / 3).coerceAtLeast(1) else n
                    send("send-keys -H -N $ticks -t $paneId ${wheelBytes(up, column, row, sgr = pane.mouseSgrFlag)}")
                    if (isNewGesture) refreshRequests.trySend(Unit)
                }

                pane.alternateOn -> {
                    send("send-keys -N $n -t $paneId ${if (up) "Up" else "Down"}")
                    if (isNewGesture) refreshRequests.trySend(Unit)
                }

                up -> {
                    updatePaneFlags(paneId, inMode = true)
                    send("copy-mode -e -t $paneId")
                    send("send-keys -X -N $n -t $paneId scroll-up")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("scroll failed: %s", e.message)
        }
    }

    /** One wheel event at a cell, as hex for `send-keys -H` (`-N` repeats
     * it — measured on tmux 3.6a: `-H -N 7` moved less --mouse 7 lines): SGR
     * (`ESC [ < 64 ; x ; y M`) when the program asked for it, otherwise the
     * original encoding, which cannot address past column or row 223. */
    private fun wheelBytes(up: Boolean, column: Int, row: Int, sgr: Boolean): String {
        val button = if (up) 64 else 65
        val one = if (sgr) {
            "\u001b[<$button;$column;${row}M".toByteArray()
        } else {
            byteArrayOf(
                0x1b,
                '['.code.toByte(),
                'M'.code.toByte(),
                (32 + button).toByte(),
                (32 + column.coerceAtMost(223)).toByte(),
                (32 + row.coerceAtMost(223)).toByte(),
            )
        }
        return one.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
    }

    private suspend fun refresh() {
        try {
            val current = send("display-message -p '#{session_id}'").firstOrNull()?.takeIf { SESSION_ID.matches(it) }
            val sessionLines = send("list-sessions -F '#{session_id}$SEP#{session_attached}$SEP#{session_name}'")
            val windowLines = send(
                "list-windows -a -F '#{session_id}$SEP#{window_id}$SEP#{window_index}$SEP#{window_active}$SEP" +
                    "#{window_zoomed_flag}$SEP#{pane_id}$SEP#{pane_current_command}$SEP#{window_name}'",
            )
            var zoomed = false
            val windowsBySession = windowLines.mapNotNull { line ->
                val f = line.split(SEP, limit = 8)
                if (f.size != 8 || !SESSION_ID.matches(f[0]) || !WINDOW_ID.matches(f[1])) return@mapNotNull null
                val index = f[2].toIntOrNull() ?: return@mapNotNull null
                val window = named(
                    TmuxWindow(
                        id = f[1],
                        index = index,
                        active = f[3] == "1",
                        name = f[7],
                        tmuxName = f[7],
                        paneId = f[5],
                        command = f[6],
                    ),
                )
                if (f[0] == current && window.active) zoomed = f[4] == "1"
                f[0] to window
            }.groupBy({ it.first }, { it.second })
            val sessions = sessionLines.mapNotNull { line ->
                val f = line.split(SEP, limit = 3)
                if (f.size != 3 || !SESSION_ID.matches(f[0])) return@mapNotNull null
                TmuxSession(f[0], f[2], f[1] != "0", windowsBySession[f[0]].orEmpty())
            }
            val windows = windowsBySession[current].orEmpty()
            val active = windows.firstOrNull { it.active }
            val panes = if (active == null) {
                emptyList()
            } else {
                send(
                    "list-panes -t ${active.id} -F '#{pane_id}$SEP#{pane_left}$SEP#{pane_top}$SEP#{pane_width}$SEP" +
                        "#{pane_height}$SEP#{pane_active}$SEP#{pane_in_mode}$SEP#{mouse_any_flag}$SEP#{mouse_sgr_flag}$SEP#{alternate_on}'",
                ).mapNotNull { line ->
                    val f = line.split(SEP)
                    if (f.size < 7 || !PANE_ID.matches(f[0])) return@mapNotNull null
                    val n = f.subList(1, 5).map { it.toIntOrNull() ?: return@mapNotNull null }
                    TmuxPane(
                        id = f[0],
                        left = n[0],
                        top = n[1],
                        width = n[2],
                        height = n[3],
                        active = f[5] == "1",
                        inMode = f[6] == "1",
                        mouseAnyFlag = f.getOrNull(7) == "1",
                        mouseSgrFlag = f.getOrNull(8) != "0",
                        alternateOn = f.getOrNull(9) == "1",
                    )
                }
            }
            val currentSessionName = sessions.firstOrNull { it.id == current }?.name
            val currentRecent = if (currentSessionName != null && active != null) {
                TmuxRecentWindow(
                    sessionName = currentSessionName,
                    windowId = active.id,
                    windowIndex = active.index,
                    windowName = active.name,
                    lastVisitedMs = System.currentTimeMillis(),
                )
            } else {
                null
            }
            val recentWindows = updateRecentWindows(
                existing = _state.value.recentWindows,
                current = currentRecent,
                validSessions = sessions,
                seedFromSessionsIfEmpty = false,
            )
            _state.value = TmuxState(
                sessionId = current,
                sessions = sessions,
                windows = windows,
                panes = panes,
                zoomed = zoomed,
                activePanePath = _state.value.activePanePath,
                recentWindows = recentWindows,
            )
            publishShareShortcuts(sessions, current)
            // Check if the computer queued a file via `attache-host send <file>`
            handleRemotePushIfAny()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("refresh failed: %s", e.message)
        }
    }

    private fun publishShareShortcuts(sessions: List<TmuxSession>, currentSessionId: String?) {
        val ctx = appContext ?: return
        if (sessions.isEmpty()) return
        val targetSession = sessions.firstOrNull { it.name.equals("Share", ignoreCase = true) }
            ?: sessions.firstOrNull { it.id == currentSessionId }
            ?: sessions.firstOrNull()
            ?: return
        val topWindows = targetSession.windows.take(4)
        if (topWindows.isEmpty()) return
        val signature = "${targetSession.name}:" + topWindows.joinToString("|") { "${it.id}=${it.name}" }
        if (signature == lastPublishedShortcutsSignature) return
        lastPublishedShortcutsSignature = signature

        scope.launch(Dispatchers.Default) {
            runCatching {
                val newIds = topWindows.mapTo(hashSetOf()) { "$SHORTCUT_ID_PREFIX${it.id}" }
                val staleIds = ShortcutManagerCompat.getDynamicShortcuts(ctx)
                    .map { it.id }
                    .filter { it.startsWith(SHORTCUT_ID_PREFIX) && it !in newIds }
                if (staleIds.isNotEmpty()) {
                    ShortcutManagerCompat.removeDynamicShortcuts(ctx, staleIds)
                }
                val shareActivityComponent = ComponentName(ctx.packageName, "org.connectbot.ui.AttacheQuickShareActivity")
                val mainActivityComponent = ComponentName(ctx.packageName, "org.connectbot.ui.MainActivity")
                topWindows.forEachIndexed { index, window ->
                    val displayName = window.name.ifBlank { "Window ${window.index}" }
                    val icon = createShareShortcutIcon(index, window.index, displayName)
                    val person = Person.Builder()
                        .setName(displayName)
                        .setKey(window.id)
                        .setIcon(icon)
                        .build()
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        component = shareActivityComponent
                        type = "text/plain"
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        putExtra(EXTRA_SHARE_WINDOW_ID, window.id)
                        putExtra(EXTRA_SHARE_SESSION_NAME, targetSession.name)
                    }
                    val shortcut = ShortcutInfoCompat.Builder(ctx, "$SHORTCUT_ID_PREFIX${window.id}")
                        .setActivity(mainActivityComponent)
                        .setShortLabel(displayName)
                        .setLongLabel("$displayName (${targetSession.name})")
                        .setIcon(icon)
                        .setPerson(person)
                        .setIntent(shareIntent)
                        .setCategories(setOf(SHARE_TARGET_CATEGORY))
                        .setLongLived(true)
                        .setRank(index)
                        .build()
                    ShortcutManagerCompat.pushDynamicShortcut(ctx, shortcut)
                }
            }.onFailure { e ->
                Timber.w(e, "Failed to publish Direct Share shortcuts")
            }
        }
    }

    private fun createShareShortcutIcon(orderIndex: Int, windowIndex: Int, windowName: String): IconCompat {
        val sizePx = 108
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgColors = intArrayOf(
            0xFF0284C7.toInt(), // Sky blue
            0xFF0D9488.toInt(), // Teal
            0xFFD97706.toInt(), // Amber
            0xFF7C3AED.toInt(), // Purple
        )
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = bgColors[orderIndex % bgColors.size]
            style = Paint.Style.FILL
        }
        canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f - 4f, bgPaint)
        val glyph = windowName.trim().firstOrNull { !it.isWhitespace() }?.toString() ?: "$windowIndex"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 48f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val textY = sizePx / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(glyph, sizePx / 2f, textY, textPaint)
        return IconCompat.createWithBitmap(bmp)
    }

    /** The tmux client drawing this connection's terminal, as its tty. */
    @Volatile private var terminalClient: String? = null

    /**
     * Finds the terminal's tmux client among every client on the server.
     * Both of this connection's clients — the terminal's and this control
     * one — are children of the same `sshd-session` process (measured on
     * macOS: one per connection, parent of every channel's command), and no
     * other connection's are. tmux has no format for a parent pid, so one
     * `ps` runs on a channel of its own.
     */
    private suspend fun findTerminalClient(): String? {
        terminalClient?.let { return it }
        val own = send("display-message -p '#{client_pid}'").firstOrNull()?.takeIf { DIGITS.matches(it) } ?: return null
        val clients = send("list-clients -F '#{client_pid}$SEP#{client_control_mode}$SEP#{client_name}'").mapNotNull {
            val f = it.split(SEP, limit = 3)
            if (f.size == 3 && DIGITS.matches(f[0])) Triple(f[0], f[1] == "1", f[2]) else null
        }
        val pids = (clients.map { it.first } + own).distinct().joinToString(",")
        val parents = exec("ps -o pid=,ppid= -p $pids")?.lines()?.mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"))
            if (f.size == 2) f[0] to f[1] else null
        }?.toMap() ?: return null
        val parent = parents[own] ?: return null
        val name = clients.firstOrNull { (pid, control, _) -> !control && parents[pid] == parent }?.third
        // A client name is a tty path here; it goes into a command line.
        terminalClient = name?.takeIf { CLIENT_TTY.matches(it) }
        return terminalClient
    }

    /** Moves this connection — its terminal and this control client — to a
     * session, or to one window of any session. */
    suspend fun switchTo(target: String) {
        require(SESSION_ID.matches(target) || WINDOW_ID.matches(target)) { "not a session or window id: $target" }
        val tty = findTerminalClient() ?: throw TmuxCommandError(listOf("cannot find this connection's terminal client"))
        // Quoted: unquoted, tmux's parser would read `$3` as a variable.
        try {
            send("switch-client -c $tty -t '$target' ; switch-client -t '$target'")
        } catch (e: TmuxCommandError) {
            terminalClient = null // the tty may have been reused; look again next time
            throw e
        }
    }

    /**
     * Switches this connection (both terminal and control client) to [item],
     * whether [item] is in the current session or another session on the server,
     * and moves [item] to index 0 of [TmuxState.recentWindows].
     */
    suspend fun selectRecentWindow(item: TmuxRecentWindow) {
        require(WINDOW_ID.matches(item.windowId)) { "not a window id: ${item.windowId}" }
        val currentSession = _state.value.sessions.firstOrNull { it.id == _state.value.sessionId }
        val updated = updateRecentWindows(
            existing = _state.value.recentWindows,
            current = item.copy(lastVisitedMs = System.currentTimeMillis()),
        )
        _state.value = _state.value.copy(recentWindows = updated)
        if (currentSession != null && currentSession.name == item.sessionName) {
            selectWindow(item.windowId)
        } else {
            switchTo(item.windowId)
        }
        refreshRequests.trySend(Unit)
    }

    /** The chat mode's way onto this channel: one tmux command, its reply
     * lines. Callers target by id only; nothing here quotes user text. */
    suspend fun query(command: String): List<String> = send(command)

    /** The chat mode's one-shot shell command on the host; see [exec]. */
    suspend fun run(command: String): String? = exec(command)

    /**
     * The chat mode's way to follow a file on the host: an attache-host
     * command goes as a stream of the daemon link when it is up (a
     * conversation as bulk, after every short answer), else on an exec
     * channel of its own ([stream]). False when it could not run, or the
     * link closed under it: the caller tries again.
     */
    suspend fun follow(command: String, onChunk: suspend (ByteArray) -> Unit): Boolean {
        val args = hostArgs(command)
        if (args != null) {
            link()?.let { l ->
                val exit = l.stream(args, bulk = args.firstOrNull() == "follow", onChunk)
                if (exit != null) return exit.why == null
            }
        }
        return stream(command, onChunk)
    }

    /** The words after attache-host's path, when [command] is a command of it. */
    private fun hostArgs(command: String): List<String>? {
        val path = if (cliPath.isCompleted) runCatching { cliPath.getCompleted() }.getOrNull() else null
        path ?: return null
        val words = org.attache.link.HostLink.words(command)
        return if (words.firstOrNull() == path) words.drop(1) else null
    }

    /** Throws [TmuxCommandError] when tmux answers `%error`, and
     * [CancellationException] when the channel ends first. */
    private suspend fun send(command: String): List<String> {
        val reply = CompletableDeferred<List<String>>()
        // Queue and write under one lock, so the order of `pending` is the
        // order tmux receives the commands in.
        sendLock.withLock {
            synchronized(pending) {
                if (closed) throw CancellationException("tmux control channel closed")
                pending.addLast(reply)
            }
            try {
                // Not cancellable: a write abandoned halfway would leave
                // tmux a partial command line and `pending` a reply that
                // either is or is not coming, with no way to tell which.
                // Also sanitize any embedded CR/LF so a single `send()` never
                // splits into multiple tmux -CC control commands.
                val safeCommand = command.replace('\r', ' ').replace('\n', ' ')
                withContext(NonCancellable) { session.write((safeCommand + "\n").toByteArray()) }
            } catch (e: Exception) {
                // Nothing reached tmux, so nothing will answer this entry;
                // left queued it would take the next command's reply.
                synchronized(pending) { pending.remove(reply) }
                if (e is CancellationException) throw e
                close()
                throw CancellationException("tmux control channel write failed").apply { initCause(e) }
            }
        }
        // Cancelled here, the entry stays queued on purpose: the command was
        // sent, and its reply block is on its way to be consumed by it.
        return reply.await()
    }

    private suspend fun readLoop() {
        val line = ByteArrayOutputStream()
        var block: MutableList<String>? = null
        var blockGuard = ""
        var blockIsOurs = false
        for (chunk in session.stdout) {
            for (b in chunk) {
                if (b != '\n'.code.toByte()) {
                    line.write(b.toInt())
                    continue
                }
                // Each line is decoded whole, so a UTF-8 character split
                // across chunks is reassembled first. No UTF-8 byte is 0x0A.
                val text = line.toString(Charsets.UTF_8.name()).removeSuffix("\r")
                line.reset()
                val current = block
                if (current != null) {
                    // A block ends only on a guard with its own time, number
                    // and flags, so an output line that happens to start with
                    // `%end` does not end it.
                    val ended = text == "%end $blockGuard" || text == "%error $blockGuard"
                    if (!ended) {
                        current += text
                        continue
                    }
                    // The flags field is the only thing that says whether
                    // a block answers a command this client sent: the
                    // attach handshake and commands tmux runs for hooks
                    // arrive as blocks too, with flags 0.
                    if (blockIsOurs) {
                        val reply = synchronized(pending) { pending.removeFirstOrNull() }
                        if (text.startsWith("%error")) {
                            reply?.completeExceptionally(TmuxCommandError(current))
                        } else {
                            reply?.complete(current)
                        }
                    }
                    block = null
                    continue
                }
                when {
                    text.startsWith("%begin ") -> {
                        block = mutableListOf()
                        blockGuard = text.removePrefix("%begin ")
                        blockIsOurs = blockGuard.split(' ').getOrNull(2) == "1"
                    }

                    REFRESH_ON.any { text.startsWith(it) } -> refreshRequests.trySend(Unit)

                    text.startsWith("%exit") -> Timber.i("tmux -C exited: %s", text)
                }
            }
        }
    }

    private suspend fun drainStderr() {
        val text = ByteArrayOutputStream()
        try {
            for (chunk in session.stderr) text.write(chunk)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.d(e, "tmux -C stderr closed")
        } finally {
            if (text.size() > 0) Timber.w("tmux -C stderr: %s", text.toString(Charsets.UTF_8.name()))
        }
    }

    companion object {
        @Volatile private var lastPublishedShortcutsSignature: String = ""
        const val SHARE_TARGET_CATEGORY = "me.xueshi.attache.category.SHARE_TARGET"
        const val SHORTCUT_ID_PREFIX = "attache_share_"
        const val EXTRA_SHARE_WINDOW_ID = "attache_share_window_id"
        const val EXTRA_SHARE_SESSION_NAME = "attache_share_session_name"
        private const val SEP = "\u0001"
        private const val MIN_SCROLL_INTERVAL_MS = 8L

        /** An upload of a 0.6 MB binary over a relayed 5G link, with room. */

        /** How long a watch or question waits for the link being opened
         * before it takes a channel of its own. */
        private const val LINK_WAIT_MS = 3_000L

        /** How long a reconnect's flow waits for the link before it is left
         * to be swept as abandoned. */
        private const val LINK_READY_WAIT_MS = 60_000L
        private const val CLI_WAIT_MS = 60_000L
        private const val SCROLL_REFRESH_DEBOUNCE_MS = 180L
        private val SESSION_ID = Regex("^\\$\\d+$")
        private val WINDOW_ID = Regex("^@\\d+$")
        private val PANE_ID = Regex("^%\\d+$")
        private val DIGITS = Regex("^\\d+$")
        private val CLIENT_TTY = Regex("^/dev/[A-Za-z0-9/]+$")
        private val REFRESH_ON = listOf(
            "%window-add", "%window-close", "%window-renamed", "%unlinked-window-",
            "%session-window-changed", "%session-changed", "%sessions-changed",
            "%window-pane-changed", "%layout-change", "%pane-mode-changed", "%session-renamed",
        )
    }
}
