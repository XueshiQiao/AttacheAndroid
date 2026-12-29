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
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.UUID

/** A message leaves the box when the host has said it was sent, and only then. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp")
class ComposerKeepsDraftTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aTapOnSendLeavesTheWordsInTheBox() {
        var text by mutableStateOf("")
        var sending by mutableStateOf(false)
        var sends = 0
        rule.setContent {
            MaterialTheme {
                Composer(
                    enabled = true,
                    agentName = "Claude",
                    images = emptyList(),
                    onPickImages = {},
                    onPickFiles = {},
                    onRemoveImage = {},
                    onOpenFiles = {},
                    text = text,
                    onTextChange = { text = it },
                    onSend = {
                        sends++
                        sending = true
                    },
                    sending = sending,
                )
            }
        }
        rule.onNode(hasSetTextAction()).performTextInput("a long dictated message")
        rule.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        assertEquals(1, sends)
        rule.onNodeWithText("a long dictated message").assertExists()
        // Not sent a second time while the first waits for its answer.
        rule.onNodeWithContentDescription("Send").assertIsNotEnabled()
        // Refused: still there, and it can be sent again as it is.
        sending = false
        rule.onNodeWithText("a long dictated message").assertExists()
        rule.onNodeWithContentDescription("Send").assertIsEnabled()
    }

    @Test
    fun onlyTheHostsWordLetsTheTextGo() {
        assertEquals(SendOutcome.Sent, SendOutcome.of(InputResult(true, null)))
        for (why in listOf("enter_withheld", "panel", "question", "no_prompt", "no_agent", "busy", "tmux", null, "new reason")) {
            val outcome = SendOutcome.of(InputResult(false, why))
            assertTrue("$why", outcome is SendOutcome.Refused && outcome.notice.endsWith("Your text is still in the box."))
        }
    }

    /** Three of these in 2026-12 had been sent: it must not say they were not. */
    @Test
    fun noAnswerIsNotSaidToBeUnsent() {
        val outcome = SendOutcome.of(AttacheHost.parseInput(null))
        assertTrue(outcome is SendOutcome.Unsure && "may or may not have been sent" in outcome.notice && "nothing was sent" !in outcome.notice)
    }

    @Test
    fun aDraftIsKeptPerAgentPastItsPage() {
        val host = UUID.randomUUID()
        Drafts.keep(host, "%1", "half a thought")
        assertEquals("half a thought", Drafts.of(host, "%1"))
        assertEquals("", Drafts.of(host, "%2"))
        Drafts.keep(host, "%1", "")
        assertEquals("", Drafts.of(host, "%1"))
    }
}
