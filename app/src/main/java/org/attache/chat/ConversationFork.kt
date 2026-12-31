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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import org.connectbot.R
import org.json.JSONException
import org.json.JSONObject

/** How much of a conversation a copy of it has: whole turns, always. */
sealed interface ForkCut {
    /** Every finished turn. */
    data object AllTurns : ForkCut

    /** Those before this message of the person's, which goes in the copy's
     * message box and not in its conversation. */
    data class Before(val rowKey: String) : ForkCut

    /** Those up to the end of the one this row is in. */
    data class Through(val rowKey: String) : ForkCut
}

/** Where the copy opens. */
enum class ForkPlace(val labelId: Int) {
    WINDOW(R.string.chat_fork_window),
    BESIDE(R.string.chat_fork_beside),
    BELOW(R.string.chat_fork_below),
}

/** What `fork` came to. */
sealed interface ForkOutcome {
    /** [draftText]: the message it was forked before, for the box. */
    data class Forked(val paneId: String, val windowId: String?, val draftText: String?) : ForkOutcome

    data class NotForked(val noteText: String) : ForkOutcome
}

/**
 * Forking: a copy of a conversation, opened as a window or a pane, the
 * original left as it is. attache-host's `fork` (0.6.3; its README has the
 * protocol) writes the copy and opens it; the rules are in the desktop
 * repository's docs/fork-conversation.md, and the TUI follows the same ones.
 */
object ConversationFork {
    private val PANE_ID = Regex("^%\\d+$")
    private val WINDOW_ID = Regex("^@\\d+$")
    private val SESSION_ID = Regex("^\\$\\d+$")
    private val ROW_KEY = Regex("^[A-Za-z0-9_-]{1,128}$")

    /** The words after `attache-host`; null when one of them is not what it
     * should be. [sessionId] is where a new window goes. */
    fun hostWords(paneId: String, forkCut: ForkCut, forkPlace: ForkPlace, sessionId: String?): String? {
        if (!PANE_ID.matches(paneId)) return null
        val cutWords = when (forkCut) {
            ForkCut.AllTurns -> ""
            is ForkCut.Before -> " --before ${forkCut.rowKey.takeIf(ROW_KEY::matches) ?: return null}"
            is ForkCut.Through -> " --through ${forkCut.rowKey.takeIf(ROW_KEY::matches) ?: return null}"
        }
        val placeWords = when (forkPlace) {
            // Quoted: this is a shell line, and `$3` unquoted is a variable.
            ForkPlace.WINDOW -> " --window '${sessionId?.takeIf(SESSION_ID::matches) ?: return null}'"

            ForkPlace.BESIDE -> " --right"

            ForkPlace.BELOW -> " --down"
        }
        return "fork '$paneId'$cutWords$placeWords"
    }

    /** [answerLines] is null when the host did not answer, and empty from an
     * attache-host too old to know the command. */
    fun parseOutcome(answerLines: List<String>?): ForkOutcome {
        if (answerLines == null) return ForkOutcome.NotForked("The host did not answer; look for the copy before trying again")
        val hostAnswer = answerLines.firstNotNullOfOrNull(::forkAnswer)
            ?: return ForkOutcome.NotForked("attache-host on this computer is too old to fork: it needs 0.6.3, which comes with Attaché's TUI")
        val newPane = hostAnswer.optString("pane")
        if (!hostAnswer.optBoolean("forked") || !PANE_ID.matches(newPane)) return ForkOutcome.NotForked(reasonText(hostAnswer.optString("why")))
        return ForkOutcome.Forked(
            paneId = newPane,
            windowId = hostAnswer.optString("window").takeIf(WINDOW_ID::matches),
            draftText = if (hostAnswer.isNull("draft")) null else hostAnswer.optString("draft").ifEmpty { null },
        )
    }

    private fun reasonText(whyNot: String): String = when (whyNot) {
        "nothing_said" -> "Nothing to fork yet: no turn of this conversation is finished"
        "unfinished" -> "This turn is not finished; fork from it when it is"
        "no_such_message", "not_a_prompt" -> "That message is not in the conversation any more"
        "no_agent" -> "No agent runs in this pane any more"
        "not_supported" -> "Only Claude's conversations can be forked"
        else -> "Not forked: $whyNot"
    }

    private fun forkAnswer(answerLine: String): JSONObject? = try {
        JSONObject(answerLine).takeIf { it.has("forked") }
    } catch (_: JSONException) {
        null
    }
}

/** The three places a copy can open, as rows of a menu. */
@Composable
internal fun ColumnScope.ForkPlaceItems(onPlace: (ForkPlace) -> Unit) {
    for (forkPlace in ForkPlace.entries) {
        DropdownMenuItem(text = { Text(stringResource(forkPlace.labelId)) }, onClick = { onPlace(forkPlace) })
    }
}

/** The word Fork beside a message's or a turn's own line, and its menu. A
 * long press on a message selects its text, so this is a tap in the open. */
@Composable
internal fun ForkAction(textStyle: TextStyle, onPlace: (ForkPlace) -> Unit, modifier: Modifier = Modifier, wordPadding: PaddingValues = PaddingValues(start = 8.dp, top = 2.dp, bottom = 2.dp)) {
    var isOpen by remember { mutableStateOf(false) }
    Box(modifier) {
        Text(
            stringResource(R.string.chat_fork),
            style = textStyle,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .clickable { isOpen = true }
                .padding(wordPadding)
                .testTag("fork"),
        )
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            ForkPlaceItems { forkPlace ->
                isOpen = false
                onPlace(forkPlace)
            }
        }
    }
}
