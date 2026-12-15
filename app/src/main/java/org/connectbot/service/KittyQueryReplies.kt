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

package org.connectbot.service

import android.os.SystemClock

/**
 * Answers a Kitty graphics query (`ESC _ G … a=q … ESC \`) the moment its
 * bytes arrive from the host, and drops termlib's own answer when it follows.
 *
 * tmux's development build (next-3.9) queries every client it attaches with
 * `i=31` and takes the answer for a few seconds only; a later one is typed
 * into the active pane as keys, ESC clearing an agent's prompt and
 * `Gi=31;OK` left in it. termlib answers through the app's consent question
 * (`SessionInlineImages`), and it asks that question on the main thread
 * (`TerminalEmulator.postCallback`, `Looper.getMainLooper()`), so b147's
 * answer-at-once still waited for the main thread. While a chat page was
 * opening on a fresh connection, that was long enough: two `Gi=31;OK` in a
 * row reached the owner's messages from the phone's chat page on 2026-12-15.
 * Answering here, on the relay's thread, waits on nothing.
 *
 * The answer is termlib's, byte for byte (`InlineImageProtocol.reply`): the
 * query's `i`, `I` and `p`, then OK, or EPERM when the person refused images
 * for this session; `q=1` keeps an OK back, `q=2` every answer.
 */
internal class KittyQueryReplies(private val clock: () -> Long = SystemClock::uptimeMillis) {
    /** The start of a query cut off at the end of the last chunk. */
    private var carry = ""

    /** The start of each answer sent here (`ESC _ G i=31;`) and when, so
     * termlib's own answer to the same query is recognised and dropped. */
    private val answered = mutableListOf<Pair<String, Long>>()

    /** The answers to the queries in [bytes], which came from the host. */
    @Synchronized
    fun incoming(bytes: ByteArray, refused: Boolean): List<ByteArray> {
        // ISO-8859-1 maps each byte to one char, so indexes stay byte offsets.
        val text = carry + String(bytes, Charsets.ISO_8859_1)
        carry = ""
        val replies = mutableListOf<ByteArray>()
        var from = 0
        while (true) {
            val start = text.indexOf(START, from)
            if (start < 0) {
                carry = when {
                    text.endsWith("\u001b_") -> "\u001b_"
                    text.endsWith("\u001b") -> "\u001b"
                    else -> ""
                }
                break
            }
            val body = start + START.length
            val end = text.indexOfAny(charArrayOf(';', '\u001b'), body)
            if (end < 0) {
                // The control part is a few keys; past that this is an image
                // being sent, not a query, and there is nothing to keep.
                carry = text.substring(start).takeIf { it.length <= MAX_CARRY }.orEmpty()
                break
            }
            answer(text.substring(body, end), refused)?.let { replies += it }
            from = end
        }
        return replies
    }

    /** Whether [bytes], about to go to the host, is termlib's answer to a
     * query already answered here; it is then not sent. */
    @Synchronized
    fun isAnsweredAlready(bytes: ByteArray): Boolean {
        val now = clock()
        answered.removeAll { now - it.second > FORGET_AFTER_MS }
        if (answered.isEmpty() || bytes.size < START.length) return false
        val text = String(bytes, Charsets.ISO_8859_1)
        if (!text.startsWith(START)) return false
        val i = answered.indexOfFirst { text.startsWith(it.first) }
        if (i < 0) return false
        answered.removeAt(i)
        return true
    }

    private fun answer(control: String, refused: Boolean): ByteArray? {
        val keys = control.split(',').mapNotNull { field ->
            field.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
        }.toMap()
        if (keys["a"] != "q") return null
        val status = if (refused) "EPERM:user denied inline image" else "OK"
        val quiet = keys["q"]?.toIntOrNull() ?: 0
        if (quiet == 2 || (quiet == 1 && status == "OK")) return null
        val identifiers = listOf("i", "I", "p").mapNotNull { key -> keys[key]?.let { "$key=$it" } }.joinToString(",")
        val head = "$START$identifiers;"
        answered += head to clock()
        return "$head$status\u001b\\".toByteArray(Charsets.US_ASCII)
    }

    private companion object {
        const val START = "\u001b_G"
        const val MAX_CARRY = 256

        /** termlib's answer comes when the main thread gets to it; a minute
         * is far past any wait seen, and keeps a stale entry from eating the
         * answer to a later image with the same id. */
        const val FORGET_AFTER_MS = 60_000L
    }
}
