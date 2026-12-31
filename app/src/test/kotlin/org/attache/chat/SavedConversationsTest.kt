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

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp")
class SavedConversationsTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val hostAnswer = """{"kind":"claude","conversations":[""" +
        """{"id":"c-1","title":"Tidy the build script","at":999700,"branch":"main","here":true,"open":null},""" +
        """{"id":"c-2","title":"看看列表怎么写","at":990000,"branch":"feature/x","here":false,"open":null},""" +
        """{"id":"c-3","title":"My own name","at":900000,"branch":null,"here":false,"open":{"pane":"%7","window":"@4"}},""" +
        """{"id":"bad id; rm","title":"never on a command line","at":1,"branch":null,"here":false,"open":null}]}"""
    private val savedRows = SavedConversations.parseList(listOf(hostAnswer)).first!!

    @Test
    fun theHostsRowsAreReadAndABadIdIsLeftOut() {
        assertEquals(listOf("c-1", "c-2", "c-3"), savedRows.map { it.conversationId })
        assertTrue(savedRows[0].isHere)
        assertNull(savedRows[2].branchName)
        assertEquals("%7" to "@4", savedRows[2].openPane to savedRows[2].openWindow)
        assertEquals(
            listOf("Here now", "feature/x · 2h ago", "Open in another window · 1d ago"),
            savedRows.map { SavedConversations.aboutText(it, 1_000_000) },
        )
    }

    @Test
    fun anOlderHostAndASilentOneAreToldApart() {
        assertTrue("0.6.2" in SavedConversations.parseList(emptyList()).second!!)
        assertTrue("did not answer" in SavedConversations.parseList(null).second!!)
        assertEquals(emptyList<SavedConversation>() to null, SavedConversations.parseList(listOf("""{"kind":"agy","conversations":[]}""")))
        assertTrue("not found" in SavedConversations.parseList(listOf("""{"conversations":null,"why":"not_installed"}""")).second!!)
    }

    @Test
    fun whatResumeAnsweredIsSaid() {
        fun outcomeOf(answerLine: String) = SavedConversations.parseOutcome(listOf(answerLine))
        assertEquals(ResumeOutcome.Resumed, outcomeOf("""{"resumed":true}"""))
        assertEquals(ResumeOutcome.AsksFirst, outcomeOf("""{"resumed":false,"why":"asks","said":null}"""))
        val refusedOutcome = outcomeOf("""{"resumed":false,"why":"refused","said":"Session x was not found."}""")
        assertEquals(ResumeOutcome.NotResumed("The agent said: Session x was not found."), refusedOutcome)
        for (whyNot in listOf("working", "draft", "open", "unconfirmed", "enter_withheld", "panel", "busy", "a new reason")) {
            val noteText = (outcomeOf("""{"resumed":false,"why":"$whyNot","said":null}""") as ResumeOutcome.NotResumed).noteText
            assertTrue(whyNot, noteText.isNotBlank() && "null" !in noteText && "Send again" !in noteText)
        }
    }

    @Test
    fun onlyTheBareCommandOpensTheList() {
        assertTrue(listOf("/resume", " /resume ", "/continue").all(SavedConversations::asksForList))
        assertFalse(listOf("/resume c-1", "resume", "/resumed", "").any(SavedConversations::asksForList))
    }

    @Test
    fun aSearchTakesEveryWordInEitherCase() {
        assertEquals(listOf("c-1"), SavedConversations.findRows(savedRows, " SCRIPT  tidy").map { it.conversationId })
        assertEquals(listOf("c-2"), SavedConversations.findRows(savedRows, "列表 feature").map { it.conversationId })
        assertEquals(3, SavedConversations.findRows(savedRows, " ").size)
    }

    @Test
    fun aTapPicksOnceAndTheListWaits() {
        var sheetState by mutableStateOf(ResumeSheetState())
        val pickedIds = mutableListOf<String>()
        composeRule.setContent {
            MaterialTheme {
                ResumeList(
                    sheetState = sheetState,
                    nowSeconds = 1_000_000,
                    onPick = {
                        pickedIds += it.conversationId
                        sheetState = sheetState.copy(resumingId = it.conversationId)
                    },
                )
            }
        }
        composeRule.onNodeWithText("Looking for earlier conversations…").assertExists()
        sheetState = ResumeSheetState(savedRows = savedRows)
        composeRule.onNodeWithTag("resumeSearch").performTextInput("feature")
        composeRule.onNodeWithText("Tidy the build script").assertDoesNotExist()
        composeRule.onNodeWithText("看看列表怎么写").performClick()
        composeRule.onNodeWithText("Waiting for the agent to open it…").assertExists()
        composeRule.onNodeWithText("看看列表怎么写").performClick()
        assertEquals(listOf("c-2"), pickedIds)
        sheetState = sheetState.copy(resumingId = null, noteText = "The agent is working; resume when its turn ends")
        composeRule.onNodeWithText("The agent is working; resume when its turn ends").assertExists()
    }
}
