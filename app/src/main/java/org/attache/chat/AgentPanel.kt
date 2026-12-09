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

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.attache.tmux.TmuxControl
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/*
 * The agent list, as one thing. It is shown in two places — the host's page
 * of agents, and the drawer a chat page opens from its left edge — and was
 * once two lists that had drifted apart: the page had the tags and the
 * agent's program, the drawer had the usage card and the "+". Both now draw
 * this one, with everything either had (the owner's call, 2026-12-10).
 */

/** The host's window tags and which window carries which. */
data class TagState(
    /** The host's tags, in its list's order. */
    val tags: List<WindowTag> = emptyList(),
    /** Each window's tag ids, keyed by window id (`@7`). */
    val windowTags: Map<String, List<String>> = emptyMap(),
) {
    /** The tags [agent]'s window carries, in the list's order. */
    fun tagsOf(agent: AgentPane): List<WindowTag> {
        val ids = windowTags[agent.windowId] ?: return emptyList()
        return tags.filter { it.id in ids }
    }
}

/**
 * A host's tags for whichever screen shows the agent list: read through
 * attache-cli and changed through it, never kept anywhere but on the host.
 * What was read last is held per host in memory, so a list that opens shows
 * its chips at once and the read that follows only corrects them.
 */
class HostTags(
    private val hostId: UUID,
    private val scope: CoroutineScope,
    private val control: StateFlow<TmuxControl?>,
) {
    private val _state = MutableStateFlow(lastRead[hostId] ?: TagState())
    val state: StateFlow<TagState> = _state.asStateFlow()

    private fun set(change: (TagState) -> TagState) {
        _state.update(change)
        lastRead[hostId] = _state.value
    }

    /**
     * Reads the tags at once and again each time the host reports that they
     * changed (`TmuxControl.tagRevisions`) — told, never asked on a timer.
     * Each report rereads every window's tags; the tag list itself only when
     * it is the list's revision that moved, or a window names a tag the list
     * does not have yet (made on another client a moment ago). Runs until
     * cancelled.
     */
    suspend fun follow(tmux: TmuxControl) {
        var listRevision: String? = null
        var first = true
        tmux.tagRevisions.collect { revisions ->
            if (first || revisions.list != listRevision) {
                listRevision = revisions.list
                readTagList(tmux)
            }
            first = false
            readWindowTags(tmux)
        }
    }

    private suspend fun readTagList(tmux: TmuxControl) {
        val read = try {
            AttacheCli.tags(tmux)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
        // A host that did not answer keeps the list it had.
        if (read != null) set { it.copy(tags = read) }
    }

    private val askedAbout = mutableSetOf<String>()

    private suspend fun readWindowTags(tmux: TmuxControl) {
        val read = AttacheCli.windowTags(tmux) ?: return
        set { it.copy(windowTags = read) }
        val known = _state.value.tags.map { it.id }.toSet()
        val unknown = read.values.flatten().filter { it !in known && it !in askedAbout }
        if (unknown.isNotEmpty()) {
            askedAbout += unknown
            readTagList(tmux)
        }
    }

    /** Puts [tag] on [agent]'s window, or takes it off. */
    fun toggle(agent: AgentPane, tag: WindowTag, onDone: (Boolean) -> Unit) {
        val carried = _state.value.windowTags[agent.windowId].orEmpty().toSet()
        val wanted = if (tag.id in carried) carried - tag.id else carried + tag.id
        setWindowTags(agent, wanted, onDone)
    }

    private fun setWindowTags(agent: AgentPane, wanted: Set<String>, onDone: (Boolean) -> Unit) {
        val tmux = control.value ?: return onDone(false)
        // In the list's order, so the chips do not reshuffle by which tag
        // went on first.
        val ordered = _state.value.tags.map { it.id }.filter { it in wanted }
        scope.launch {
            val ok = AttacheCli.setWindowTags(tmux, agent.windowId, ordered)
            readWindowTags(tmux)
            onDone(ok)
        }
    }

    /** Makes a tag and, when [applyTo] is given, puts it on that agent's
     * window. [onDone] gets why it was not made, or null. */
    fun create(name: String, color: String, applyTo: AgentPane?, onDone: (String?) -> Unit) {
        val tmux = control.value ?: return onDone("the host is not connected")
        scope.launch {
            val (tag, why) = AttacheCli.saveTag(tmux, null, name, color)
            readTagList(tmux)
            if (tag != null && applyTo != null) {
                val carried = _state.value.windowTags[applyTo.windowId].orEmpty().toSet()
                setWindowTags(applyTo, carried + tag.id) {}
            }
            onDone(why)
        }
    }

    /** Renames or recolours [tag]. [onDone] gets why not, or null. */
    fun update(tag: WindowTag, name: String, color: String, onDone: (String?) -> Unit) {
        val tmux = control.value ?: return onDone("the host is not connected")
        scope.launch {
            val (_, why) = AttacheCli.saveTag(tmux, tag.id, name, color)
            readTagList(tmux)
            onDone(why)
        }
    }

    /** Forgets [tag]; attache-cli takes it off every window. */
    fun delete(tag: WindowTag, onDone: (String?) -> Unit) {
        val tmux = control.value ?: return onDone("the host is not connected")
        scope.launch {
            val why = AttacheCli.removeTag(tmux, tag.id)
            readTagList(tmux)
            readWindowTags(tmux)
            onDone(why)
        }
    }

    private companion object {
        val lastRead = ConcurrentHashMap<UUID, TagState>()
    }
}

/**
 * The subscriptions' usage for the card under the agent list: what this host
 * said last at once, then followed only while a list is on screen — each
 * follow also has the desktop refresh the numbers, so they are minutes old
 * at most when looked at, and nothing runs for a list nobody sees.
 */
class HostUsage(private val hostId: UUID) {
    private val _usage = MutableStateFlow(UsageDirectory.get(hostId))
    val usage: StateFlow<Map<String, ProviderUsage>> = _usage.asStateFlow()

    /** What attache-cli last heard from the desktop, which does the asking:
     * `ok`, `not_running`, `failed`, `unsupported`, or null before the first
     * answer (or from an attache-cli older than 0.3.3). */
    private val _desktop = MutableStateFlow<String?>(null)
    val desktop: StateFlow<String?> = _desktop.asStateFlow()

    /** Runs until cancelled or the channel closes. */
    suspend fun follow(tmux: TmuxControl) = followUsage(
        tmux,
        onUsage = { p ->
            _usage.update { it + (p.provider to p) }
            UsageDirectory.put(hostId, _usage.value)
        },
        onDesktop = { _desktop.value = it },
    )
}

/**
 * Every agent, by what it needs, with the usage card fixed under the list.
 * [current] marks the agent whose page this was opened from (the drawer);
 * [header] is drawn above the first group and scrolls with the list. A long
 * press on a row offers its tags, renaming and closing.
 */
@Composable
internal fun AgentPanel(
    agents: List<AgentPane>,
    tags: TagState,
    usage: Map<String, ProviderUsage>,
    usageDesktop: String?,
    onOpen: (AgentPane) -> Unit,
    onRename: (AgentPane) -> Unit,
    onClose: (AgentPane) -> Unit,
    onTags: (AgentPane) -> Unit,
    modifier: Modifier = Modifier,
    current: String? = null,
    emptyText: String? = null,
    header: (@Composable () -> Unit)? = null,
) {
    // One clock for every row, ticking once a minute: the ages are whole
    // minutes, so a faster tick would redraw the list to change nothing.
    val nowSec by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(60_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    // Held here rather than in the card, because a drag on the list folds
    // the card too (the owner's call, 2026-11-09).
    var usageExpanded by rememberSaveable { mutableStateOf(false) }
    // The usage card keeps the bottom inset itself when it is there.
    val withUsage = shownProviders(usage).isNotEmpty() || usageDesktop == "not_running"
    val groups = agents.groupBy { it.phase }
    Column(modifier) {
        LazyColumn(
            contentPadding = PaddingValues(
                start = 12.dp,
                end = 12.dp,
                top = 8.dp,
                bottom = 16.dp + if (withUsage) 0.dp else bottomSafeInset(),
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            // A drag on the list, in any direction, means the person is
            // after the list: the card gives its room back. A drag on the
            // card itself scrolls the card and folds nothing.
            modifier = Modifier
                .weight(1f)
                .onAnyDrag { usageExpanded = false },
        ) {
            if (header != null) item(key = "header") { header() }
            if (agents.isEmpty() && emptyText != null) {
                item(key = "empty") {
                    Text(
                        emptyText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 24.dp),
                    )
                }
            }
            for (phase in AgentPhase.entries) {
                val inPhase = groups[phase].orEmpty()
                if (inPhase.isEmpty()) continue
                item(key = "h-$phase") {
                    Text(
                        "${phaseLabel(phase)}  ${inPhase.size}",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 0.dp),
                    )
                }
                items(inPhase, key = { it.paneId }) { agent ->
                    var menu by remember { mutableStateOf(false) }
                    val carried = tags.tagsOf(agent)
                    Box {
                        AgentRow(
                            agent,
                            carried,
                            nowSec,
                            selected = agent.paneId == current,
                            onClick = { onOpen(agent) },
                            onLongClick = { menu = true },
                        )
                        AgentRowMenu(
                            expanded = menu,
                            onDismiss = { menu = false },
                            onRename = { onRename(agent) },
                            onClose = { onClose(agent) },
                            onTags = { onTags(agent) },
                            carried = carried,
                        )
                    }
                }
            }
        }
        if (withUsage) {
            UsageSection(usage, usageDesktop, expanded = usageExpanded, onExpandedChange = { usageExpanded = it })
        }
    }
}

@Composable
private fun AgentRow(
    agent: AgentPane,
    tags: List<WindowTag>,
    nowSec: Long,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val emphasised = agent.phase == AgentPhase.NEEDS_YOU
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(14.dp)
    Surface(
        shape = shape,
        color = when {
            emphasised -> MaterialTheme.colorScheme.errorContainer
            selected -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier
            .fillMaxWidth()
            // Surface clips only what it draws itself; the press ripple of a
            // click handler outside it is drawn square, its corners showing
            // past the row's rounded ones. Clipped first, it stays inside.
            .clip(shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                },
            )
            .testTag("agentRow-${agent.paneId}"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Box(
                Modifier
                    .size(10.dp)
                    .background(phaseColor(agent.phase), CircleShape),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    agent.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (emphasised || selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    listOf(agent.kind.ifEmpty { "agent" }, agent.sessionName, agent.windowName).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (tags.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    TagChips(tags)
                }
            }
            agent.sinceEpochSec?.let { since ->
                Spacer(Modifier.width(8.dp))
                Text(
                    age(nowSec - since),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The tag dialogs for one agent's window — which tags it carries, the form
 * for making or editing a tag, and the confirmation before deleting one —
 * opened from the list's long-press menu on either screen. [onFailed] gets
 * a sentence to show when the host refused or did not answer.
 */
@Composable
internal fun AgentTagDialogs(
    agent: AgentPane?,
    state: TagState,
    tags: HostTags,
    onFailed: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var editingTag by remember { mutableStateOf<WindowTag?>(null) }
    var creatingTag by remember { mutableStateOf(false) }
    var deletingTag by remember { mutableStateOf<WindowTag?>(null) }
    val failed: (String, String?) -> Unit = { what, why -> if (why != null) onFailed("$what: $why") }
    agent?.takeIf { !creatingTag && editingTag == null && deletingTag == null }?.let { a ->
        AgentTagsDialog(
            agent = a,
            tags = state.tags,
            carried = state.windowTags[a.windowId].orEmpty().toSet(),
            onToggle = { tag ->
                tags.toggle(a, tag) { ok -> if (!ok) failed("Could not change the tags", "the host did not answer") }
            },
            onNew = { creatingTag = true },
            onEdit = { editingTag = it },
            onDismiss = onDismiss,
        )
    }
    if (creatingTag) {
        TagEditDialog(
            tag = null,
            onSave = { name, color ->
                creatingTag = false
                tags.create(name, color, applyTo = agent) { failed("Tag not created", it) }
            },
            onDelete = null,
            onDismiss = { creatingTag = false },
        )
    }
    editingTag?.takeIf { deletingTag == null }?.let { tag ->
        TagEditDialog(
            tag = tag,
            onSave = { name, color ->
                editingTag = null
                if (name != tag.name || color != tag.color) {
                    tags.update(tag, name, color) { failed("Tag not changed", it) }
                }
            },
            onDelete = { deletingTag = tag },
            onDismiss = { editingTag = null },
        )
    }
    deletingTag?.let { tag ->
        DeleteTagDialog(
            tag = tag,
            windows = state.windowTags.values.count { tag.id in it },
            onConfirm = {
                deletingTag = null
                editingTag = null
                tags.delete(tag) { failed("Tag not deleted", it) }
            },
            onDismiss = { deletingTag = null },
        )
    }
}

/**
 * Calls [onDrag] once for each gesture whose finger travels past the touch
 * slop, in any direction. It watches on the Initial pass and consumes
 * nothing, so the list still scrolls and the drawer still closes under the
 * same drag; a tap never reaches the slop and calls nothing.
 */
private fun Modifier.onAnyDrag(onDrag: () -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        while (true) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                onDrag()
                break
            }
        }
    }
}
