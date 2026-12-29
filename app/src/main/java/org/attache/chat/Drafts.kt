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
 * What is typed and not sent, per agent, kept past the page it was typed on:
 * leaving a chat with a message half written, or refused, does not lose it.
 * In memory; the page's saved state covers the system ending the app.
 */
object Drafts {
    private val texts = ConcurrentHashMap<Pair<UUID, String>, String>()

    fun of(host: UUID, paneId: String): String = texts[host to paneId].orEmpty()

    fun keep(host: UUID, paneId: String, text: String) {
        if (text.isEmpty()) texts.remove(host to paneId) else texts[host to paneId] = text
    }
}

/**
 * How a Send went, and so what becomes of the words in the box. The owner's
 * rule (2026-12-29): they are let go of only once the host has said they
 * were sent. Until then they were cleared on the tap, and a long dictated
 * message that was refused was gone.
 */
sealed interface SendOutcome {
    /** The host pressed Enter on it: the box is emptied. */
    data object Sent : SendOutcome

    /** The host said it did not send it, and why: the words stay. */
    data class Refused(val notice: String) : SendOutcome

    /** Nobody answered. Three such messages of 2026-12 had all been sent, the
     * link gone before the answer: the words stay, and leave by themselves
     * if the conversation shows them. */
    data class Unsure(val notice: String) : SendOutcome

    companion object {
        private const val KEPT = "Your text is still in the box."

        fun of(result: InputResult): SendOutcome = when {
            result.sent -> Sent
            result.why == "unreachable" -> unsure()
            else -> Refused("${AttacheHost.refusal(result.why)}. $KEPT")
        }

        fun unsure(): SendOutcome = Unsure("The computer did not answer, so this may or may not have been sent. $KEPT")

        fun notConnected(): String = "Not connected, so nothing was sent. $KEPT"
    }
}
