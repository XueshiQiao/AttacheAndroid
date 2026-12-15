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

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentListEntriesTest {
    private fun agent(pane: String, window: String, phase: AgentPhase, path: String = "/src/proj") = AgentPane(
        paneId = pane,
        sessionName = "main",
        windowId = window,
        windowName = "w",
        path = path,
        kind = "claude",
        phase = phase,
        sinceEpochSec = null,
        title = pane,
    )

    @Test
    fun `a window with several agents is one entry under its most urgent agent`() {
        val entries = listEntries(
            listOf(
                agent("%12", "@3", AgentPhase.WORKING),
                agent("%4", "@1", AgentPhase.IDLE),
                agent("%9", "@3", AgentPhase.NEEDS_YOU, path = "/src/Attache/"),
                agent("%2", "@3", AgentPhase.WORKING),
            ),
        )
        assertEquals(listOf("window-@3", "%4"), entries.map { it.key })
        val window = entries[0] as ListEntry.Window
        assertEquals(AgentPhase.NEEDS_YOU, window.phase)
        // tmux's pane order, not the order the agents came in.
        assertEquals(listOf("%2", "%9", "%12"), window.agents.map { it.paneId })
        assertEquals("%9", window.top.paneId)
        assertEquals("proj", window.name)
    }

    @Test
    fun `the top of a stack is the first in pane order among equally urgent agents`() {
        val window = listEntries(
            listOf(agent("%7", "@2", AgentPhase.DONE), agent("%5", "@2", AgentPhase.DONE)),
        ).single() as ListEntry.Window
        assertEquals("%5", window.top.paneId)
        assertEquals(AgentPhase.DONE, window.phase)
    }

    @Test
    fun `agents alone in their window, or with no window, stay rows of their own`() {
        val entries = listEntries(
            listOf(agent("%1", "@1", AgentPhase.DONE), agent("%2", "", AgentPhase.IDLE), agent("%3", "", AgentPhase.IDLE)),
        )
        assertEquals(listOf("%1", "%2", "%3"), entries.map { it.key })
        assert(entries.all { it is ListEntry.Lone })
    }
}
