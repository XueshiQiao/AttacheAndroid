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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What is asked of `attache-host fork`, and how its answer is read. */
@RunWith(RobolectricTestRunner::class)
class ConversationForkTest {
    @Test
    fun theCommandNamesTheMessageAndThePlace() {
        assertEquals("fork '%4' --before u-1 --window '$2'", ConversationFork.hostWords("%4", ForkCut.Before("u-1"), ForkPlace.WINDOW, "$2"))
        assertEquals("fork '%4' --through u-1 --right", ConversationFork.hostWords("%4", ForkCut.Through("u-1"), ForkPlace.BESIDE, null))
        assertEquals("fork '%4' --down", ConversationFork.hostWords("%4", ForkCut.AllTurns, ForkPlace.BELOW, null))
    }

    @Test
    fun nothingElseGetsIntoTheCommand() {
        assertNull(ConversationFork.hostWords("4", ForkCut.AllTurns, ForkPlace.BELOW, null))
        assertNull(ConversationFork.hostWords("%4", ForkCut.Before("u'; rm"), ForkPlace.BELOW, null))
        assertNull(ConversationFork.hostWords("%4", ForkCut.AllTurns, ForkPlace.WINDOW, "main"))
        assertNull(ConversationFork.hostWords("%4", ForkCut.AllTurns, ForkPlace.WINDOW, null))
    }

    @Test
    fun theAnswerIsTheNewPaneAndItsDraft() {
        val withDraft = """{"forked":true,"window":"@7","pane":"%9","conversation":"c","draft":"use a regex","command":"claude"}"""
        assertEquals(ForkOutcome.Forked("%9", "@7", "use a regex"), ConversationFork.parseOutcome(listOf(withDraft)))
        val withNone = """{"forked":true,"window":"@7","pane":"%9","conversation":"c","draft":null,"command":"claude"}"""
        assertEquals(ForkOutcome.Forked("%9", "@7", null), ConversationFork.parseOutcome(listOf("noise", withNone)))
    }

    @Test
    fun aRefusalIsSaidInWords() {
        fun noteText(answerLines: List<String>?) = (ConversationFork.parseOutcome(answerLines) as ForkOutcome.NotForked).noteText
        assertTrue("not finished" in noteText(listOf("""{"forked":false,"why":"unfinished"}""")))
        assertTrue("no space" in noteText(listOf("""{"forked":false,"why":"no space for new pane"}""")))
        assertTrue("0.6.3" in noteText(emptyList()))
        assertTrue("did not answer" in noteText(null))
    }

    @Test
    fun aTurnEndsAboveTheLineWhereACopyLeavesItsOriginal() {
        val rows = listOf(
            ChatItem.UserText("q1", "ask", at = 1_000),
            ChatItem.AgentText("a1", "answer"),
            ChatItem.Note("fork-c", "Forked from another conversation", conversation = "c"),
        )
        val shown = TurnFooters.insert(rows, working = false, status = null)
        assertEquals(listOf("q1", "a1", "turn:q1", "fork-c"), shown.map { (it as? ChatItem)?.key ?: (it as TurnFooter).key })
        assertEquals("q1", shown.filterIsInstance<TurnFooter>().single().promptKey)
    }
}
