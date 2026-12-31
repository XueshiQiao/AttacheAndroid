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

import org.json.JSONObject

/** A conversation the agent in a pane can go back to. */
data class SavedConversation(
    val conversationId: String,
    val titleText: String,
    /** When it last moved, epoch seconds. */
    val movedAt: Long,
    val branchName: String? = null,
    /** The one this pane is on. */
    val isHere: Boolean = false,
    /** The pane of another agent that is on it, and its window. */
    val openPane: String? = null,
    val openWindow: String? = null,
)

/** The list of them over the page, while it is open. */
data class ResumeSheetState(
    /** Null until the host answered. */
    val savedRows: List<SavedConversation>? = null,
    /** The one the agent was told to go back to, until it has. */
    val resumingId: String? = null,
    val noteText: String? = null,
)

/** What `resume` came to. */
sealed interface ResumeOutcome {
    data object Resumed : ResumeOutcome

    /** The agent asks something before it opens this one; its question is on
     * its screen, for the page to show. */
    data object AsksFirst : ResumeOutcome

    data class NotResumed(val noteText: String) : ResumeOutcome
}

/**
 * Going back to an earlier conversation: attache-host's `conversations` and
 * `resume` (0.6.2; its README has the protocol), read here. Claude's own
 * `/resume` list is a picker in its terminal, which the page can only show as
 * rows of text with arrow keys under it, so it is never opened from here.
 */
object SavedConversations {
    /** Typed bare, these open the list; with an id or a name after them they
     * are the agent's own. */
    private val listCommands = setOf("/resume", "/continue")

    fun asksForList(typedText: String): Boolean = typedText.trim() in listCommands

    /** The rows, or why there are none, in words. [answerLines] is null when
     * the host did not answer, and empty from an attache-host too old to
     * know the command. */
    fun parseList(answerLines: List<String>?): Pair<List<SavedConversation>?, String?> {
        if (answerLines == null) return null to NO_ANSWER
        val hostAnswer = answerLines.firstNotNullOfOrNull(::jsonObject)
            ?: return null to "attache-host on this computer is too old to list conversations: it needs 0.6.2, which comes with Attaché's TUI"
        val listedRows = hostAnswer.optJSONArray("conversations") ?: return null to reasonText(hostAnswer.optString("why"), null)
        val savedRows = (0 until listedRows.length()).mapNotNull { rowIndex ->
            val rowObject = listedRows.optJSONObject(rowIndex) ?: return@mapNotNull null
            val conversationId = rowObject.optString("id").takeIf(CONVERSATION_ID::matches) ?: return@mapNotNull null
            val openPlace = rowObject.optJSONObject("open")
            SavedConversation(
                conversationId = conversationId,
                titleText = rowObject.optString("title"),
                movedAt = rowObject.optLong("at"),
                branchName = if (rowObject.isNull("branch")) null else rowObject.optString("branch").ifEmpty { null },
                isHere = rowObject.optBoolean("here"),
                openPane = openPlace?.optString("pane")?.takeIf(PANE_ID::matches),
                openWindow = openPlace?.optString("window"),
            )
        }
        return savedRows to null
    }

    fun parseOutcome(answerLines: List<String>?): ResumeOutcome {
        val hostAnswer = answerLines?.firstNotNullOfOrNull(::jsonObject)
            ?: return ResumeOutcome.NotResumed(NO_ANSWER)
        if (hostAnswer.optBoolean("resumed")) return ResumeOutcome.Resumed
        val whyNot = hostAnswer.optString("why")
        if (whyNot == "asks") return ResumeOutcome.AsksFirst
        return ResumeOutcome.NotResumed(reasonText(whyNot, if (hostAnswer.isNull("said")) null else hostAnswer.optString("said")))
    }

    /** The ones with every word of [searchText] in the title or the branch. */
    fun findRows(savedRows: List<SavedConversation>, searchText: String): List<SavedConversation> {
        val searchWords = searchText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return savedRows.filter { savedRow ->
            val rowText = savedRow.titleText + " " + savedRow.branchName.orEmpty()
            searchWords.all { rowText.contains(it, ignoreCase = true) }
        }
    }

    /** Under a title: where the conversation is, or its branch and its age. */
    fun aboutText(savedRow: SavedConversation, nowSeconds: Long): String {
        val rowAge = age(nowSeconds - savedRow.movedAt).let { if (it == "now") it else "$it ago" }
        return when {
            savedRow.isHere -> "Here now"
            savedRow.openPane != null -> "Open in another window · $rowAge"
            else -> listOfNotNull(savedRow.branchName, rowAge).joinToString(" · ")
        }
    }

    private fun reasonText(whyNot: String, agentWords: String?): String = when (whyNot) {
        "working" -> "The agent is working; resume when its turn ends"
        "draft" -> "There is unsent text in the agent's own input box; clear it in the terminal first"
        "open" -> "It has just been opened in another window"
        "no_such_conversation" -> "That conversation is not there any more"
        "refused" -> agentWords?.let { "The agent said: $it" } ?: "The agent refused"
        "unconfirmed" -> "The agent did not open it in time; look at its terminal"
        "enter_withheld" -> "The agent's input box did not take the command; look at its terminal"
        "not_supported" -> "Only Claude and Antigravity can resume from here"
        "not_installed" -> "The agent's program was not found on this computer"
        "no_answer" -> "The agent did not list its conversations; try again"
        else -> AttacheHost.refusal(whyNot)
    }

    private fun jsonObject(answerLine: String): JSONObject? = try {
        JSONObject(answerLine)
    } catch (_: org.json.JSONException) {
        null
    }

    private const val NO_ANSWER = "The host did not answer; try again"
    private val CONVERSATION_ID = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val PANE_ID = Regex("^%\\d+$")
}
