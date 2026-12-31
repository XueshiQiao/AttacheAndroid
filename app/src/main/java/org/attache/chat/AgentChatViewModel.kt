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

package org.attache.chat

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.attache.tmux.MAX_ATTACHED_IMAGES
import org.attache.tmux.PendingImageAttachment
import org.attache.tmux.TmuxControl
import org.attache.tmux.describeAttachments
import org.attache.tmux.describePickedFile
import org.attache.tmux.toPendingAttachment
import org.connectbot.data.EntityIds
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.service.TerminalManager
import org.connectbot.ui.navigation.NavArgs
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject

enum class TranscriptStatus { LOADING, LIVE, MISSING }

/** A message the phone sent that the transcript has not shown yet. */
data class PendingMessage(
    val id: Long,
    val text: String,
    val sentAtMs: Long,
    val unconfirmed: Boolean = false,
    /** What the transcript has to contain for this to count as arrived:
     * the typed words, since Claude Code may record attached images as
     * image blocks rather than as the paths that were typed. */
    val match: String = text,
    /** The last row shown when it went out. The bubble is drawn right
     * after that row, and only prompts after it can confirm it. */
    val anchorKey: String? = null,
)

/**
 * Where unconfirmed messages sit, and when one counts as arrived.
 *
 * Both rules are anchored to the row that was last when the message went
 * out. Drawn at the end of the list instead, a message the transcript never
 * confirmed stayed below everything said after it, which is how three slash
 * commands ended up under a later message on 2026-11-05. Matched against the
 * whole conversation instead, a second `/context` was confirmed at once by
 * the first.
 */
internal object PendingMessages {
    fun confirmed(pending: PendingMessage, items: List<ChatItem>): Boolean {
        val anchor = pending.anchorKey?.let { key -> items.indexOfFirst { it.key == key } } ?: -1
        return items.drop(anchor + 1).any { item ->
            item is ChatItem.UserText && (pending.match.isEmpty() || item.text.trim().contains(pending.match))
        }
    }

    /**
     * Those still waited for once the pane is on another conversation. A
     * command that moved it there is over, and nothing will write it down:
     * Claude puts a `/resume` that worked in neither transcript, and it stood
     * under the resumed conversation as "Not confirmed yet" for good
     * (2026-12-31, on the desktop first). A message may still arrive here, as
     * one sent right after a `/clear` does.
     */
    fun keptAfterMove(pendingMessages: List<PendingMessage>): List<PendingMessage> = pendingMessages.filterNot { it.match.startsWith("/") }

    fun interleave(items: List<ChatItem>, pending: List<PendingMessage>): List<Any> {
        val keys = items.mapTo(HashSet()) { it.key }
        val byAnchor = pending.filter { it.anchorKey in keys }.groupBy { it.anchorKey }
        val out = ArrayList<Any>(items.size + pending.size)
        for (item in items) {
            out.add(item)
            byAnchor[item.key]?.let(out::addAll)
        }
        out.addAll(pending.filter { it.anchorKey !in keys })
        return out
    }
}

data class AgentChatUiState(
    val connection: ChatConnection = ChatConnection.CONNECTING,
    /** The channel stopped answering; a new one is being made. */
    val linkLost: Boolean = false,
    val agent: AgentPane? = null,
    /** The pane is still there but no agent runs in it any more. */
    val agentExited: Boolean = false,
    val paneGone: Boolean = false,
    /** The pane is there and no agent has been seen in it yet: a window
     * made a moment ago, whose command is still starting. */
    val starting: Boolean = false,
    val items: List<ChatItem> = emptyList(),
    /** Reading began part-way into the file; older turns are not shown. */
    val earlierNotLoaded: Boolean = false,
    val transcript: TranscriptStatus = TranscriptStatus.LOADING,
    val prompt: ApprovalPrompt? = null,
    /** A question Claude asked (`AskUserQuestion`), while it waits. */
    val question: QuestionPrompt? = null,
    val pending: List<PendingMessage> = emptyList(),
    /** Images picked for the next message, uploading or uploaded. */
    val images: List<PendingImageAttachment> = emptyList(),
    val notice: String? = null,
    /** Claude's live status line while it works; null when unreadable. */
    val activity: AgentActivity? = null,
    /** The running turn's plan (agy's `update_steps`); drawn under the
     * working line while the agent works. */
    val plan: List<PlanStep> = emptyList(),
    val loadingEarlier: Boolean = false,
    /** What is on screen while Claude has a panel or picker open over its
     * input box, after `/usage`, `/model` and the like; null when none. */
    val panel: List<String>? = null,
    /** Claude's suggested next message, while it is idle at its prompt. */
    val suggestion: String? = null,
    /** Every agent on the host, for switching without going back. */
    val allAgents: List<AgentPane> = emptyList(),
    /** What the agent's own status line says: model, effort, context. */
    val status: AgentStatus? = null,
    /** The pane as it looks now, colour codes and all, for an agent whose
     * conversation cannot be read: null while there is a transcript. */
    val mirror: List<String>? = null,
    /** The conversations the agent can go back to, while the list is open. */
    val resumeSheet: ResumeSheetState? = null,
)

/**
 * One agent as a conversation.
 *
 * Nothing here is authored by the phone. The conversation is the agent's own
 * transcript file, followed over SSH; whether it is waiting, and on what, is
 * `@agent_state` and the bottom of its pane; and everything the person does
 * reaches the agent as keys into that same pane. So the agent stays the one
 * in tmux, and `tmux attach` at the desk shows exactly what the phone did.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class AgentChatViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val dispatchers: CoroutineDispatchers,
) : ViewModel() {
    val hostId: UUID = EntityIds.parse(savedStateHandle.get<String>(NavArgs.HOST_ID))

    /** `%42`; the route carries the digits, because `%` is URL syntax. */
    val paneId: String = "%" + savedStateHandle.get<String>(PANE_ARG).orEmpty().filter(Char::isDigit)

    private val link = ChatLink(hostId, viewModelScope, dispatchers)
    private val _uiState = MutableStateFlow(AgentChatUiState())
    val uiState: StateFlow<AgentChatUiState> = _uiState.asStateFlow()

    private val transcriptPath = MutableStateFlow<String?>(null)

    /** Whose transcript [transcriptPath] is, set before it: the follow can
     * start before the refresh that found the path has put the agent in
     * the UI state, and agy's file read as Claude's shows nothing. */
    @Volatile private var transcriptKind: String? = null
    private var control: TmuxControl? = null
    private var nextPendingId = 1L
    private var nextImageId = 1L

    /** What the header shows, as attache-host reads it from the agent's own
     * files (and, for Claude, its status line snapshot). */
    @Volatile private var transcriptStatus: AgentStatus? = null

    private fun currentStatus(): AgentStatus? = transcriptStatus

    /** Whether the page is in front of the person: only then does an agent
     * that finished count as seen. */
    @Volatile private var onScreen = false

    fun setOnScreen(value: Boolean) {
        onScreen = value
        link.setShown(value)
        if (value) control?.let { tmux -> viewModelScope.launch { markSeen(tmux) } }
    }

    /** The usage card and the window tags of the drawer's agent list,
     * which is the host page's list (AgentPanel). */
    val usage = HostUsage(hostId)
    val tags = HostTags(hostId, viewModelScope, link.control)
    private val drawerOpen = MutableStateFlow(false)

    /** Whether the drawer is open. Usage and tags are followed only then:
     * each opening also has the desktop refresh the usage, so the numbers
     * are minutes old at most when looked at, and nothing runs for a drawer
     * nobody opens. The tags last read show until the new read lands. */
    fun setDrawerOpen(value: Boolean) {
        drawerOpen.value = value
    }

    // The conversation shown, kept by [Conversations] beyond this page.
    @Volatile private var liveConversation: LiveConversation? = null

    @Volatile private var livePath: String? = null

    private fun sendTimingKey(pending: Long) = "send:$hostId:$paneId:$pending"

    // A message can show in the transcript before `attache-host input` has
    // returned (seen on the emulator, 2026-12-17): its flow ends once both
    // happened, whichever came second, so neither step is lost.
    private val sendTyped = mutableSetOf<Long>()
    private val sendSeen = mutableSetOf<Long>()

    private fun sendStep(id: Long, typed: Boolean) {
        val key = sendTimingKey(id)
        if (typed) {
            org.attache.link.Timing.mark(key, "typed into the agent (attache-host input)")
            sendTyped += id
        } else {
            org.attache.link.Timing.markOnce(key, "seen in the conversation")
            sendSeen += id
        }
        if (id in sendTyped && id in sendSeen) {
            org.attache.link.Timing.end(key)
            sendTyped -= id
            sendSeen -= id
        }
    }

    /** The Timing flow of opening this page. */
    val timingKey get() = "chat:$hostId:$paneId"

    init {
        org.attache.link.Timing.ensure(timingKey, "open chat")
        org.attache.link.Timing.markOnce(timingKey, "page created")
        RecentAgents.visit(hostId, paneId)
        // The row this page was opened from: the list read it moments ago,
        // so the transcript is followed at once rather than after the
        // agent's script has been run again.
        val known = AgentDirectory.get(hostId)
        val row = known.firstOrNull { it.paneId == paneId }
        _uiState.update { it.copy(agent = row ?: it.agent, allAgents = known) }
        if (row != null) {
            row.transcriptPath?.let {
                transcriptKind = row.kind
                transcriptPath.value = it
            }
        }
        viewModelScope.launch {
            link.connection.collect { c -> _uiState.update { it.copy(connection = c) } }
        }
        viewModelScope.launch {
            link.lost.collect { lost -> _uiState.update { it.copy(linkLost = lost) } }
        }
        viewModelScope.launch {
            link.control.combine(drawerOpen) { tmux, open -> tmux.takeIf { open } }
                .collectLatest { tmux -> if (tmux != null) usage.follow(tmux) }
        }
        viewModelScope.launch {
            link.control.combine(drawerOpen) { tmux, open -> tmux.takeIf { open } }
                .collectLatest { tmux -> if (tmux != null) tags.follow(tmux) }
        }
        viewModelScope.launch {
            link.control.collectLatest { tmux ->
                control = tmux
                if (tmux == null) return@collectLatest
                org.attache.link.Timing.markOnce(timingKey, "chat ready (tmux channel)")
                coroutineScope {
                    launch { watchPane(tmux) }
                    launch { transcriptPath.collectLatest { path -> follow(tmux, path) } }
                }
            }
        }
    }

    /** For the tools that take the channel itself, such as the file inbox. */
    val tmuxControl: StateFlow<TmuxControl?> get() = link.control

    fun setTerminalManager(manager: TerminalManager) = link.attach(manager)

    fun reconnect() = link.reconnect()

    fun clearNotice() = _uiState.update { it.copy(notice = null) }

    fun reportNotice(message: String) = _uiState.update { it.copy(notice = message) }

    /** Points this connection's terminal at the agent's window first, so the
     * terminal opens on it. Navigation happens whatever tmux says: the
     * terminal is the fallback and must always open. */
    fun openInTerminal(then: () -> Unit) = openWindowInTerminal(selectAgentPane = true, then)

    /** As [openInTerminal]; with [selectAgentPane] the agent's own pane is
     * made the active one, so a window split into panes opens on it.
     * Without, whichever pane tmux has active — the one a split just made. */
    fun openWindowInTerminal(selectAgentPane: Boolean, then: () -> Unit) {
        val tmux = control
        val windowId = _uiState.value.agent?.windowId
        val paneId = _uiState.value.agent?.paneId
        viewModelScope.launch {
            try {
                if (tmux != null && windowId != null) tmux.switchTo(windowId)
                if (tmux != null && paneId != null && selectAgentPane) tmux.selectPane(paneId)
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                Timber.w(e, "could not switch to %s", windowId)
            }
            then()
        }
    }

    /** What is in the message box. Kept here, not in the box, because only
     * the host's answer to a Send says whether it may go ([SendOutcome]). */
    var draft by mutableStateOf(savedStateHandle.get<String>(DRAFT_KEY) ?: Drafts.of(hostId, paneId))
        private set

    /** A Send is waiting for the host's answer. */
    var sending by mutableStateOf(false)
        private set

    fun editDraft(text: String) {
        draft = text
        savedStateHandle[DRAFT_KEY] = text
        Drafts.keep(hostId, paneId, text)
    }

    /** An unconfirmed message's words, back in the box to send again. */
    fun putBack(message: PendingMessage) {
        editDraft(if (draft.isBlank()) message.match else message.match + "\n" + draft)
        _uiState.update { s -> s.copy(pending = s.pending.filterNot { it.id == message.id }) }
    }

    /** What a Send took from the box, to be let go of once it was sent. */
    private class Taken(val text: String, val images: Set<Long>)

    /** Sends nobody answered for, by their pending message's id. */
    private val unsure = mutableMapOf<Long, Taken>()

    private fun letGo(taken: Taken) {
        if (draft == taken.text) editDraft("")
        _uiState.update { s -> s.copy(images = s.images.filterNot { it.id in taken.images }) }
    }

    /**
     * Types the draft into the agent's prompt and presses Enter. The draft
     * and the attachments leave the box when the host says it did, and stay
     * on any other answer.
     *
     * Refused while the agent is waiting on a menu: there, letters are menu
     * keys, and a sentence would answer a question nobody read.
     */
    fun send() {
        if (sending) return
        // The lines go as they were written: attache-host pastes them, and a
        // pasted newline is a new line in the agent's box, not a send.
        val words = draft.replace("\r\n", "\n").trim()
        // Every Send is timed, a refused one too: the reason is the outcome.
        if (SavedConversations.asksForList(words) && _uiState.value.images.isEmpty() && canResume()) {
            editDraft("")
            return openConversations()
        }
        val timing = sendTimingKey(nextPendingId)
        org.attache.link.Timing.start(timing, "send message")
        val tmux = control
        if (tmux == null) {
            org.attache.link.Timing.fail(timing, "not connected")
            _uiState.update { it.copy(notice = SendOutcome.notConnected()) }
            return
        }
        val state = _uiState.value
        if (state.images.any { it.remotePath == null }) {
            org.attache.link.Timing.fail(timing, "attachments still uploading")
            _uiState.update { it.copy(notice = "Wait for the attachments to finish uploading") }
            return
        }
        // Paths first, as the terminal mode sends them: Claude Code reads an
        // image from a path in the prompt, and any other file by its path.
        val paths = state.images.mapNotNull { it.remotePath }
        val body = (paths + listOfNotNull(words.ifEmpty { null })).joinToString(" ")
        if (body.isEmpty()) return org.attache.link.Timing.fail(timing, "nothing to send")
        if (state.agent?.phase == AgentPhase.NEEDS_YOU) {
            org.attache.link.Timing.fail(timing, "the agent is asking a question")
            _uiState.update { it.copy(notice = "Answer the question first") }
            return
        }
        val shown = if (paths.isEmpty()) words else listOf(words, "(${describeAttachments(state.images)})").filter { it.isNotEmpty() }.joinToString(" ")
        val pending = PendingMessage(
            id = nextPendingId++,
            text = shown,
            sentAtMs = System.currentTimeMillis(),
            match = words,
            anchorKey = state.items.lastOrNull()?.key,
        )
        val taken = Taken(draft, state.images.mapTo(HashSet()) { it.id })
        sending = true
        _uiState.update { it.copy(pending = it.pending + pending) }
        org.attache.link.Timing.attr(timing, "chars", body.length)
        viewModelScope.launch {
            val outcome = try {
                // attache-host types it: copy mode left first, a `/` or `!`
                // command typed key by key, anything else as one bracketed
                // paste, then Enter, holding the pane so a message from the
                // tablet at the same moment cannot interleave, and only into
                // Claude's own input box: pasted into a picker, its Enter
                // would choose something.
                val result = kotlinx.coroutines.withContext(org.attache.link.TimingContext(timing, "input")) {
                    AttacheHost.send(tmux, paneId, body)
                }
                if (!result.sent) org.attache.link.Timing.fail(timing, "refused: ${result.why}")
                SendOutcome.of(result)
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                org.attache.link.Timing.fail(timing, e.message ?: "not sent")
                SendOutcome.unsure()
            } finally {
                sending = false
            }
            when (outcome) {
                SendOutcome.Sent -> {
                    sendStep(pending.id, typed = true)
                    letGo(taken)
                }

                is SendOutcome.Refused -> {
                    _uiState.update { s -> s.copy(pending = s.pending.filterNot { it.id == pending.id }, notice = outcome.notice) }
                    return@launch
                }

                is SendOutcome.Unsure -> {
                    // It can have shown in the conversation already, and
                    // then it was sent after all.
                    if (_uiState.value.pending.none { it.id == pending.id }) return@launch letGo(taken)
                    unsure[pending.id] = taken
                    _uiState.update { s ->
                        s.copy(
                            pending = s.pending.map { if (it.id == pending.id) it.copy(unconfirmed = true) else it },
                            notice = outcome.notice,
                        )
                    }
                    return@launch
                }
            }
            delay(CONFIRM_MS)
            org.attache.link.Timing.end(timing, "not seen in the conversation within ${CONFIRM_MS / 1000} s")
            sendTyped -= pending.id
            sendSeen -= pending.id
            _uiState.update { s -> s.copy(pending = s.pending.map { if (it.id == pending.id) it.copy(unconfirmed = true) else it }) }
        }
    }

    /** Whether attache-host lists this agent's conversations. */
    fun canResume(): Boolean = _uiState.value.agent?.kind in FOLLOWED

    /** Opens the list of conversations the agent can go back to and asks the
     * host for it. Nothing is typed into the agent. */
    fun openConversations() {
        val tmux = control
        if (tmux == null) {
            _uiState.update { it.copy(notice = "Not connected to the host") }
            return
        }
        _uiState.update { it.copy(resumeSheet = ResumeSheetState()) }
        viewModelScope.launch {
            val (savedRows, whyNone) = try {
                AttacheHost.savedConversations(tmux, paneId)
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                SavedConversations.parseList(null)
            }
            _uiState.update { s -> s.copy(resumeSheet = s.resumeSheet?.copy(savedRows = savedRows, noteText = whyNone)) }
        }
    }

    /** Puts the list away; an agent already told to resume goes on. */
    fun closeConversations() {
        _uiState.update { it.copy(resumeSheet = null) }
        lastScreen?.let(::onScreen)
    }

    /** Has the agent go back to [savedConversation]. The page follows when the
     * agent has: its watch names the other transcript. */
    fun resumeConversation(savedConversation: SavedConversation) {
        val tmux = control ?: return
        if (_uiState.value.resumeSheet?.resumingId != null) return
        _uiState.update { s -> s.copy(resumeSheet = s.resumeSheet?.copy(resumingId = savedConversation.conversationId, noteText = null)) }
        viewModelScope.launch {
            val resumeOutcome = try {
                AttacheHost.resumeConversation(tmux, paneId, savedConversation.conversationId)
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                SavedConversations.parseOutcome(null)
            }
            when (resumeOutcome) {
                ResumeOutcome.Resumed -> closeConversations()

                ResumeOutcome.AsksFirst -> {
                    closeConversations()
                    _uiState.update { it.copy(notice = "The agent asks something before it resumes this one; answer it here") }
                }

                is ResumeOutcome.NotResumed -> {
                    _uiState.update { s ->
                        // The list was put away meanwhile: said on the page then.
                        s.resumeSheet?.let { s.copy(resumeSheet = it.copy(resumingId = null, noteText = resumeOutcome.noteText)) }
                            ?: s.copy(notice = resumeOutcome.noteText)
                    }
                    lastScreen?.let(::onScreen)
                }
            }
        }
    }

    /** Claude Code stops a turn on Esc; the turn can be continued after. */
    fun stop() {
        val tmux = control ?: return
        viewModelScope.launch {
            try {
                // Only while the turn is visibly still running, which the
                // host checks right before pressing it. An Esc that arrives
                // after the turn ended lands on the idle prompt, and two of
                // those open Claude's rewind menu, a step away from cutting
                // the conversation back and losing its prompt cache.
                val result = AttacheHost.key(tmux, paneId, "Escape", "working")
                if (!result.sent) _uiState.update { it.copy(notice = AttacheHost.refusal(result.why)) }
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { it.copy(notice = "Not sent: ${e.message}") }
            }
        }
    }

    /**
     * Uploads picked photos, videos and other files to `/tmp` on the host,
     * the way the terminal mode's image key does, one at a time with their
     * progress shown. Each is read a chunk at a time while it is sent, so a
     * long video is never held in memory whole.
     */
    fun attachFiles(context: Context, uris: List<Uri>) {
        val tmux = control ?: return
        val room = (MAX_ATTACHED_IMAGES - _uiState.value.images.size).coerceAtLeast(0)
        if (uris.size > room) {
            _uiState.update { it.copy(notice = "At most $MAX_ATTACHED_IMAGES attachments per message") }
        }
        val accepted = uris.take(room)
        if (accepted.isEmpty()) return
        val app = context.applicationContext
        viewModelScope.launch {
            val staged = withContext(dispatchers.io) {
                accepted.map { uri -> nextImageId++ to describePickedFile(app, uri) }
            }
            _uiState.update { s -> s.copy(images = s.images + staged.map { (id, picked) -> picked.toPendingAttachment(id) }) }
            for ((id, picked) in staged) {
                val timing = "upload:$hostId:$id"
                org.attache.link.Timing.start(timing, "send file")
                org.attache.link.Timing.attr(timing, "type", picked.name.substringAfterLast('.', "none").take(8))
                val began = System.nanoTime()
                var sent = 0L
                var viaStorage = false
                val path = try {
                    kotlinx.coroutines.withContext(org.attache.link.TimingContext(timing, "upload")) {
                        tmux.uploadFile(picked.source(app.contentResolver), onStorage = { viaStorage = true }) { done, total ->
                            if (sent == 0L && done > 0) org.attache.link.Timing.mark(timing, "first bytes confirmed")
                            sent = done
                            val fraction = if (total > 0) (done.toFloat() / total).coerceIn(0.02f, 0.99f) else 0.5f
                            _uiState.update { s -> s.copy(images = s.images.map { if (it.id == id) it.copy(progressFraction = fraction) else it }) }
                        }
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    null
                }
                val ms = (System.nanoTime() - began) / 1_000_000
                org.attache.link.Timing.attr(timing, "bytes", sent)
                org.attache.link.Timing.attr(timing, "speed", org.attache.link.Timing.speed(sent, ms))
                tmux.routeNow()?.let { org.attache.link.Timing.attr(timing, "path", it) }
                if (path != null) org.attache.link.Timing.end(timing) else org.attache.link.Timing.fail(timing, "not uploaded")
                _uiState.update { s ->
                    if (path == null) {
                        s.copy(images = s.images.filterNot { it.id == id }, notice = "Could not upload ${picked.name}")
                    } else {
                        s.copy(images = s.images.map { if (it.id == id) it.copy(remotePath = path, progressFraction = 1f, viaStorage = viaStorage) else it })
                    }
                }
            }
        }
    }

    fun removeImage(id: Long) = _uiState.update { s -> s.copy(images = s.images.filterNot { it.id == id }) }

    /**
     * Answers the menu on screen by its number. attache-host reads the screen
     * again on the host and presses the digit only if the very same menu is
     * still there: answered at the desk in the meantime, a stray digit would
     * land in the agent's input box instead.
     */
    fun answer(option: ApprovalPrompt.Option) {
        val tmux = control ?: return
        val shown = _uiState.value.prompt ?: return
        viewModelScope.launch {
            try {
                // Claude Code selects on the digit alone; an Enter after it
                // would submit whatever sits in its input box. The host
                // presses it only while this very menu is on screen.
                val result = AttacheHost.key(tmux, paneId, option.number.toString(), "approval:${shown.fingerprint}")
                if (result.sent) {
                    _uiState.update { it.copy(prompt = null) }
                } else {
                    _uiState.update { it.copy(notice = AttacheHost.refusal(result.why)) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { it.copy(notice = "Not sent: ${e.message}") }
            }
        }
    }

    /**
     * Picks an answer to the question on screen (for a multiple choice, ticks
     * it). attache-host moves the cursor there, reads the screen again, and
     * presses Enter only if the cursor arrived on that very question. What
     * the card shows next comes from the next screen read, not from here.
     */
    fun choose(option: QuestionPrompt.Option) {
        if (option.typed) return
        chooseRow(option.number.toString())
    }

    /** A multiple choice's Submit row: that question is answered, on to the
     * next. */
    fun submitChoices() {
        if (_uiState.value.question?.submitRow != true) return
        chooseRow("submit")
    }

    private fun chooseRow(row: String) {
        val tmux = control ?: return
        val shown = _uiState.value.question ?: return
        viewModelScope.launch {
            try {
                val result = AttacheHost.choose(tmux, paneId, row, shown.fingerprint)
                if (!result.sent) _uiState.update { it.copy(notice = AttacheHost.refusal(result.why)) }
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { it.copy(notice = "Not sent: ${e.message}") }
            }
        }
    }

    /** The other agents, for the drawer and the recent list. The same
     * read-only `list-panes` the agent list sends, a little less often. */
    private var agentsRefresh: Job? = null

    /**
     * The agent switcher's list, read anew when it is opened, and only then:
     * it is every agent on the host, a dozen agy screens read each time, on
     * the channel this page's own reads are waiting on. Until it answers the
     * switcher shows what the list page read.
     */

    /** Renames this page's pane on the host. The pane's own watch
     * brings the new name to the title; the switcher's list is read again.
     * [onDone] gets whether the host wrote it. */
    fun rename(agent: AgentPane, name: String, onDone: (Boolean) -> Unit) {
        val tmux = control
        if (tmux == null) return onDone(false)
        viewModelScope.launch {
            val ok = try {
                AttacheHost.rename(tmux, agent.paneId, name)
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                false
            }
            if (ok) refreshAllAgents()
            onDone(ok)
        }
    }

    /**
     * A new pane beside this agent's (below with [down]): the same agent as a
     * new conversation, or with [shell] the shell (attache-host `split`).
     * [onDone] gets what was made, or why not.
     */
    fun split(down: Boolean, shell: Boolean, onDone: (ProjectOpening) -> Unit) {
        val tmux = control
        val pane = _uiState.value.agent?.paneId
        if (tmux == null || pane == null) return onDone(ProjectOpening("not connected to the host", null, null))
        viewModelScope.launch {
            val made = try {
                AttacheHost.split(tmux, pane, down, shell)
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                Timber.w("split failed: %s", e.message)
                ProjectOpening(e.message ?: "split failed", null, null)
            }
            if (made.why == null) refreshAllAgents()
            onDone(made)
        }
    }

    /** A fork is being made: a second tap would make a second copy. */
    private var isForking = false

    /**
     * Opens a copy of this conversation at [forkPlace] and leaves this one as
     * it is ([ConversationFork]). The message it was forked before waits in
     * the copy's box, as a draft of that pane. [onForked] gets the new pane.
     */
    fun fork(forkCut: ForkCut, forkPlace: ForkPlace, onForked: (ForkOutcome.Forked) -> Unit) {
        val tmux = control
        if (tmux == null) return reportNotice("Not connected to the host")
        if (isForking) return
        isForking = true
        val timing = "fork:$hostId:$paneId"
        org.attache.link.Timing.start(timing, "fork conversation")
        org.attache.link.Timing.attr(timing, "place", forkPlace.name.lowercase())
        org.attache.link.Timing.attr(timing, "cut", forkCut::class.simpleName.orEmpty())
        reportNotice(COPYING)
        viewModelScope.launch {
            val outcome = try {
                AttacheHost.fork(tmux, paneId, forkCut, forkPlace)
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                Timber.w("fork failed: %s", e.message)
                ConversationFork.parseOutcome(null)
            } finally {
                isForking = false
            }
            when (outcome) {
                is ForkOutcome.Forked -> {
                    org.attache.link.Timing.end(timing)
                    _uiState.update { s -> if (s.notice == COPYING) s.copy(notice = null) else s }
                    outcome.draftText?.let { Drafts.keep(hostId, outcome.paneId, it) }
                    refreshAllAgents()
                    onForked(outcome)
                }

                is ForkOutcome.NotForked -> {
                    org.attache.link.Timing.fail(timing, outcome.noteText)
                    reportNotice(outcome.noteText)
                }
            }
        }
    }

    /** Closes [agent]'s pane on the host, after the person confirmed it;
     * the switcher's list is read again. [onDone] gets whether tmux took it. */
    fun close(agent: AgentPane, onDone: (Boolean) -> Unit) {
        val tmux = control
        if (tmux == null) return onDone(false)
        viewModelScope.launch {
            val ok = try {
                tmux.killPane(agent.paneId)
                true
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                Timber.w("kill-pane failed: %s", e.message)
                false
            }
            if (ok) refreshAllAgents()
            onDone(ok)
        }
    }

    fun refreshAllAgents() {
        val tmux = control ?: return
        if (agentsRefresh?.isActive == true) return
        agentsRefresh = viewModelScope.launch {
            try {
                val agents = AttacheHost.agents(tmux) ?: return@launch
                AgentDirectory.put(hostId, agents)
                _uiState.update { it.copy(allAgents = agents) }
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                Timber.w(e, "agent list refresh failed")
            }
        }
    }

    /**
     * This pane's agent and screen, pushed by attache-host (`agents --watch
     * --pane`) over an exec channel of its own: the host reads them every
     * half second and sends only what changed, so nothing is polled over
     * the link and the approval dock does not lag the screen.
     */
    private suspend fun watchPane(tmux: TmuxControl) = coroutineScope {
        launch { mirrorLoop(tmux) }
        val cli = tmux.cli()
        if (cli == null) {
            _uiState.update { it.copy(transcript = TranscriptStatus.MISSING, notice = tmux.hostProblem) }
            return@coroutineScope
        }
        while (true) {
            val lines = JsonLines()
            try {
                kotlinx.coroutines.withContext(org.attache.link.TimingContext(timingKey, "pane watch")) {
                    tmux.follow(AttacheHost.watchCommand(cli, paneId)) { chunk ->
                        for (line in lines.feed(chunk)) {
                            val event = try {
                                JSONObject(line)
                            } catch (_: Exception) {
                                continue
                            }
                            when (event.optString("t")) {
                                "agents" -> {
                                    org.attache.link.Timing.markOnce(timingKey, "pane: first agent row")
                                    onAgent(tmux, AttacheHost.agentsEvent(event).firstOrNull())
                                }

                                "screen" -> {
                                    org.attache.link.Timing.markOnce(timingKey, "pane: first screen")
                                    onScreen(AttacheHost.screen(event))
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                return@coroutineScope
            } catch (e: Exception) {
                Timber.w(e, "pane watch failed")
            }
            // The channel is gone; otherwise attache-host ended on its own, so
            // start it again shortly.
            if (tmux.isClosed) return@coroutineScope
            delay(WATCH_RETRY_MS)
        }
    }

    @Volatile private var lastScreen: ScreenReading? = null

    private var startWait: Job? = null

    @Volatile private var startWaitOver = false

    private suspend fun onAgent(tmux: TmuxControl, agent: AgentPane?) {
        if (agent == null) {
            val stillThere = try {
                tmux.query("display-message -p -t $paneId '#{pane_id}'").firstOrNull()?.trim() == paneId
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                false
            }
            if (!stillThere) {
                _uiState.update { it.copy(paneGone = true, starting = false, prompt = null, question = null) }
                return
            }
            // No agent has ever been seen here: the page was opened on a
            // window made a moment ago, and "the agent is no longer
            // running" would be said of one that has not started. Wait for
            // it, for as long as a slow start takes and no longer.
            if (_uiState.value.agent == null && !startWaitOver) {
                if (startWait == null) {
                    startWait = viewModelScope.launch {
                        delay(NEW_AGENT_WAIT_SECONDS * 1000L)
                        startWaitOver = true
                        _uiState.update { s ->
                            if (s.agent != null || !s.starting) {
                                s
                            } else {
                                s.copy(starting = false, agentExited = true, transcript = TranscriptStatus.MISSING)
                            }
                        }
                    }
                }
                _uiState.update { it.copy(starting = true, paneGone = false) }
                return
            }
        }
        agent?.transcriptPath?.let {
            transcriptKind = agent.kind
            transcriptPath.value = it
        }
        if (agent?.phase == AgentPhase.DONE && onScreen) markSeen(tmux, agent)
        val followed = agent?.kind in FOLLOWED
        if (transcriptPath.value == null && (agent == null || !followed)) {
            _uiState.update { it.copy(transcript = TranscriptStatus.MISSING) }
        }
        _uiState.update { s ->
            s.copy(
                agent = agent ?: s.agent,
                agentExited = agent == null,
                paneGone = false,
                starting = false,
                status = currentStatus(),
            )
        }
        lastScreen?.let(::onScreen)
    }

    /**
     * What attache-host read off the screen. The docks follow the agent's
     * phase: a question is answered only while Claude says it waits, a panel
     * offered only while it neither waits nor works, and a menu is shown
     * unless it works. A menu does not need Claude to say it waits: what it
     * asks outside a turn ("Resume this conversation?") is one too, and read
     * as a menu it was not a panel either, so nothing of it was shown. The
     * digit is pressed only on the very menu shown (`approval:<fp>`).
     */
    private fun onScreen(reading: ScreenReading) {
        lastScreen = reading
        _uiState.update { s ->
            val phase = s.agent?.phase
            s.copy(
                prompt = if (s.agent != null && phase != AgentPhase.WORKING) reading.approval else null,
                question = if (phase == AgentPhase.NEEDS_YOU) reading.question else null,
                activity = if (phase == AgentPhase.WORKING) reading.activity else null,
                panel = if (s.agent != null && phase != AgentPhase.NEEDS_YOU && phase != AgentPhase.WORKING &&
                    // What it draws while it opens another conversation is
                    // nothing for the person.
                    s.resumeSheet?.resumingId == null
                ) {
                    reading.panel
                } else {
                    null
                },
                suggestion = if (s.agent != null && phase != AgentPhase.NEEDS_YOU && phase != AgentPhase.WORKING &&
                    reading.panel == null && reading.approval == null
                ) {
                    reading.suggestion
                } else {
                    null
                },
            )
        }
    }

    /**
     * No conversation to read for this agent: no reader for it yet (Codex),
     * none started yet (a fresh agy), or its file could not be followed. Its
     * screen is shown instead, so what it is doing and what it answered can
     * be followed without leaving the chat. The visible screen only, with
     * its colours; a few KB a refresh, and only while this page is open on
     * such an agent. Claude keeps its own messages. Read-only, so polled.
     */
    private suspend fun mirrorLoop(tmux: TmuxControl) {
        while (true) {
            val s = _uiState.value
            val agent = s.agent
            val followed = agent?.kind in FOLLOWED
            val noConversation = transcriptPath.value == null ||
                (s.transcript == TranscriptStatus.MISSING && s.items.isEmpty())
            val mirror = try {
                if (agent != null && !s.agentExited && agent.kind != "claude" && (!followed || noConversation)) {
                    tmux.query("capture-pane -p -e -J -t $paneId").dropLastWhile { it.replace(AnsiText.SEQUENCE, "").isBlank() }
                } else {
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "mirror read failed")
                s.mirror
            }
            if (mirror != s.mirror) _uiState.update { it.copy(mirror = mirror) }
            delay(MIRROR_POLL_MS)
        }
    }

    /** The keys a panel takes, and nothing else: the phone never types into
     * one, since what a letter does there depends on the panel. */
    fun panelKey(key: String) {
        require(key in PANEL_KEYS) { "not a panel key: $key" }
        val tmux = control ?: return
        // Timed so that the log says when a key went to a panel: a message
        // reported unsent on 2026-12-29 went out a second later, and nothing
        // showed whether this Enter was what sent it.
        val timing = "panel:$hostId:$paneId"
        org.attache.link.Timing.start(timing, "panel key")
        org.attache.link.Timing.attr(timing, "key", key)
        viewModelScope.launch {
            try {
                // The panel may have closed since it was drawn. A key meant for
                // it would then reach Claude's prompt, where Tab and Esc have
                // meanings of their own that can change the session's settings
                // or open its rewind menu; the host checks it is still open
                // right before pressing.
                // Enter chooses whatever is selected, so it names the panel
                // the person was looking at; the rest only move or close.
                val shown = lastScreen?.panelFingerprint
                val condition = if (key == "Enter") {
                    shown?.let { "panel:$it" } ?: run {
                        org.attache.link.Timing.fail(timing, "panel not read yet")
                        _uiState.update { it.copy(notice = "The panel is still being read, so nothing was sent") }
                        return@launch
                    }
                } else {
                    "panel"
                }
                val result = AttacheHost.key(tmux, paneId, key, condition)
                if (result.sent) org.attache.link.Timing.end(timing) else org.attache.link.Timing.fail(timing, "refused: ${result.why}")
                if (!result.sent) _uiState.update { it.copy(panel = null, notice = AttacheHost.refusal(result.why)) }
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { it.copy(notice = "Not sent: ${e.message}") }
            }
        }
    }

    private suspend fun follow(tmux: TmuxControl, path: String?) {
        if (path != null) org.attache.link.Timing.markOnce(timingKey, "conversation: follow asked for")
        if (path == null || !AttacheHost.isFollowablePath(path)) {
            _uiState.update { it.copy(transcript = if (path == null) TranscriptStatus.LOADING else TranscriptStatus.MISSING) }
            return
        }
        // Another conversation in the same pane (a `/clear` starts a new
        // file) shows only itself: the one before it leaves the page at once.
        if (livePath != null && livePath != path) {
            val stillPending = PendingMessages.keptAfterMove(_uiState.value.pending)
            for (movedOn in _uiState.value.pending - stillPending.toSet()) unsure.remove(movedOn.id)?.let(::letGo)
            // When the other conversation last moved says nothing of this one:
            // its last turn read "3h15m" for a frame or two, until its own
            // status came (seen on a recording, 2026-12-31). The model and the
            // rest stay, so the heading does not blink.
            transcriptStatus = transcriptStatus?.copy(turn = null, lastAt = null)
            _uiState.update {
                it.copy(
                    status = it.status?.copy(turn = null, lastAt = null),
                    items = emptyList(),
                    transcript = TranscriptStatus.LOADING,
                    earlierNotLoaded = false,
                    pending = PendingMessages.keptAfterMove(it.pending),
                    // It has moved, whether or not the host's answer came.
                    resumeSheet = it.resumeSheet?.takeIf { sheetState -> sheetState.resumingId == null },
                )
            }
        }
        livePath = path
        val kind = transcriptKind ?: _uiState.value.agent?.kind ?: "claude"
        if (kind !in FOLLOWED) return
        val conversation = Conversations.get(hostId, path, kind, dispatchers.default)
        liveConversation = conversation
        conversation.follow(tmux)
        // Until a new path or a new channel replaces this one.
        conversation.view.collect(::publish)
    }

    /**
     * Puts the history just before what is shown in front of it. Called when
     * the top of the conversation scrolls into view.
     */
    fun loadEarlier() {
        val tmux = control ?: return
        val conversation = liveConversation ?: return
        if (_uiState.value.loadingEarlier) return
        _uiState.update { it.copy(loadingEarlier = true) }
        viewModelScope.launch {
            try {
                if (!conversation.loadEarlier(tmux)) _uiState.update { it.copy(notice = "Could not load earlier messages") }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update { it.copy(notice = "Could not load earlier messages") }
            } finally {
                _uiState.update { it.copy(loadingEarlier = false) }
            }
        }
    }

    private fun publish(view: ConversationView) {
        if (view.items.isNotEmpty() || view.state == TranscriptStatus.LIVE) {
            if (org.attache.link.Timing.isOpen(timingKey)) org.attache.link.Timing.attr(timingKey, "items", view.items.size)
            org.attache.link.Timing.markOnce(timingKey, "conversation: first items")
        }
        if (view.items.isEmpty() && view.state != TranscriptStatus.LIVE) {
            _uiState.update { it.copy(transcript = view.state, items = emptyList(), earlierNotLoaded = false) }
            return
        }
        val items = view.items
        for (p in _uiState.value.pending) {
            if (!PendingMessages.confirmed(p, items)) continue
            if (p.id !in sendSeen) sendStep(p.id, typed = false)
            unsure.remove(p.id)?.let(::letGo)
        }
        transcriptStatus = view.status
        val status = currentStatus()
        _uiState.update { s ->
            s.copy(
                items = items,
                transcript = view.state,
                earlierNotLoaded = (view.historyStart ?: 0L) > 0L,
                plan = view.plan,
                // A sent message is confirmed once the agent has written it
                // down; until then its bubble stays marked as unconfirmed.
                pending = s.pending.filterNot { PendingMessages.confirmed(it, items) },
                status = status ?: s.status,
            )
        }
    }

    /**
     * Tells the host the person has seen what the agent did, so the list
     * shows it Idle rather than Done: when the page is in front of them and
     * the agent has finished, as it is opened or as the turn ends.
     */
    private suspend fun markSeen(tmux: TmuxControl, agent: AgentPane? = _uiState.value.agent) {
        if (agent == null || agent.phase != AgentPhase.DONE) return
        val conversation = agent.conversation ?: return
        try {
            AttacheHost.seen(tmux, agent.kind, conversation)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    companion object {

        const val PANE_ARG = "pane"
        private const val DRAFT_KEY = "draft"
        private const val MIRROR_POLL_MS = 2_000L
        private const val WATCH_RETRY_MS = 3_000L
        private const val CONFIRM_MS = 15_000L
        private const val COPYING = "Copying the conversation…"

        /** The agents attache-host reads conversations for. */
        private val FOLLOWED = setOf("claude", "agy")
        private val PANEL_KEYS = setOf("Up", "Down", "Left", "Right", "Enter", "Escape", "Tab")
    }
}

/** How long a new window's command is given to show itself as an agent,
 * before the page says there is none. */
private const val NEW_AGENT_WAIT_SECONDS = 15
