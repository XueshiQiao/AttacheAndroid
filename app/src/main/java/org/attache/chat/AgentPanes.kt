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

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * What a coding agent in a pane is doing, in the order the chat mode's list
 * shows them: the one the person has to act on first.
 */
enum class AgentPhase { NEEDS_YOU, WORKING, DONE, IDLE }

/** One pane that runs a coding agent, as the chat mode's list draws it. */
data class AgentPane(
    val paneId: String,
    val sessionName: String,
    val windowId: String,
    val windowName: String,
    val path: String,
    /** `claude`, `codex`, …, from `@agent_kind`; empty when no hook said. */
    val kind: String,
    val phase: AgentPhase,
    /** When the hook last wrote `@agent_state`, epoch seconds; null if never. */
    val sinceEpochSec: Long?,
    /** What every list, header and notification calls it, by [WindowName]:
     * the person's name when they renamed the pane, else [topic], else
     * [label]. */
    val title: String,
    /** From the agent's own report, when it gave one. */
    val transcriptPath: String? = null,
    val model: String? = null,
    /** The conversation's id: Claude's session, agy's conversation. */
    val conversation: String? = null,
    /** The pane's title when the person renamed it (`attache-host rename`):
     * tmux keeps it as the pane's own title, so every client shows it. */
    val name: String? = null,
    /** What the agent calls the conversation, cleaned by attache-host
     * (0.3.31); null while it has said nothing that names the work. */
    val topic: String? = null,
    /** The agent's name for people (attache-host 0.3.31). */
    val label: String = "",
)

/**
 * A row for the pane of a window made a moment ago, which runs a shell
 * first and its command after: enough to open the chat page on it at once.
 * The page waits there for the agent, and shows nothing of this row.
 */
fun newWindowPane(paneId: String, windowId: String?) = AgentPane(
    paneId = paneId,
    sessionName = "",
    windowId = windowId.orEmpty(),
    windowName = "",
    path = "",
    kind = "",
    phase = AgentPhase.IDLE,
    sinceEpochSec = null,
    title = "",
)

/**
 * A window's name, by the rule every client follows — the Mac app, the TUI
 * and this app (attache-host's README, "A window's name"; the owner's rule,
 * 2026-12-04), so one window reads the same everywhere: the pane's title when
 * a person renamed it, else the agent's `topic`, else its `label`, else the
 * program running. What a title means (Claude's ✳, "Claude Code" meaning
 * untitled, a shell's `user@host:folder`) is attache-host's to decide; this
 * only orders the answers. The pane is the agent's, else the active one.
 */
object WindowName {
    fun heading(renamedTitle: String?, agent: AgentPane?, command: String, tmuxName: String): String = when {
        !renamedTitle.isNullOrEmpty() -> renamedTitle
        agent != null -> agent.topic ?: agent.label
        command.isNotEmpty() -> command
        else -> tmuxName
    }

    /** The agent's name for people, for an attache-host from before `label`. */
    fun label(kind: String): String = when (kind) {
        "claude" -> "Claude"
        "agy" -> "Antigravity"
        "codex" -> "Codex"
        "grok" -> "Grok"
        "gemini" -> "Gemini"
        else -> kind.ifEmpty { "Agent" }
    }
}

/**
 * The agent list each host's list page read last, kept in memory. The list
 * is what a chat page is opened from, so the chat page starts from the row
 * that was tapped, transcript and all, instead of asking every agent again;
 * and its agent switcher shows this list rather than polling every agent on
 * the host, a dozen agy screens read each time, while a conversation is
 * being read.
 */
object AgentDirectory {
    private val byHost = ConcurrentHashMap<UUID, List<AgentPane>>()

    fun put(host: UUID, agents: List<AgentPane>) {
        byHost[host] = agents
    }

    fun get(host: UUID): List<AgentPane> = byHost[host].orEmpty()

    /** Whether the host's list has been read at all in this process. */
    fun has(host: UUID): Boolean = byHost.containsKey(host)
}
