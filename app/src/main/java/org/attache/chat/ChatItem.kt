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

/** One row of the chat screen. */
sealed interface ChatItem {
    val key: String

    /** One of the person's messages. The rest beside [text] and [queued] is
     * there where the transcript says (attache-host 0.3.27 on) and null when
     * an older attache-host or the transcript does not. */
    data class UserText(
        override val key: String,
        val text: String,
        val queued: Boolean = false,
        /** When it was sent, epoch seconds. */
        val at: Long? = null,
        /** When the conversation last moved before it: the end of the turn
         * before, so of the turn [previousTurn] describes. */
        val previousAt: Long? = null,
        /** Claude only: the prompt cache had lapsed when it was sent. */
        val cacheExpired: Boolean? = null,
        /** Which of the person's messages it is in the file, from 1. */
        val number: Long? = null,
        /** What the turn before it cost and took; only on a message sent
         * outside a turn, since a queued one is answered inside one. */
        val previousTurn: TurnStats? = null,
    ) : ChatItem

    /** What the agent said. [narration]: a line written along the way that
     * Claude Code files as a thinking block — it reads and carries its run
     * like any other line, and is drawn with a bar before it. */
    data class AgentText(override val key: String, val text: String, val narration: Boolean = false) : ChatItem

    data class Thinking(override val key: String, val text: String) : ChatItem

    /** A tool call, with its result once one has come back. */
    data class ToolStep(
        override val key: String,
        val name: String,
        val summary: String,
        val detail: String,
        val result: String? = null,
        val isError: Boolean = false,
        /** For a file change, what changed, line by line. */
        val diff: List<DiffLine> = emptyList(),
    ) : ChatItem

    /** What a slash command or a `!` shell command printed. */
    data class CommandOutput(
        override val key: String,
        val text: String,
        val isError: Boolean = false,
        /** As printed, colour codes and all: `/context` draws its chart in
         * colours, and without them every square looks the same. */
        val raw: String = text,
    ) : ChatItem

    /** [conversation] (attache-host 0.6.3): the one this was copied from, on
     * the line where a copy goes on by itself. */
    data class Note(override val key: String, val text: String, val conversation: String? = null) : ChatItem
}

/** One line of a file change: [kind] is `+`, `-`, a space for context, or
 * `…` where unchanged lines were left out. */
data class DiffLine(val kind: Char, val text: String)
