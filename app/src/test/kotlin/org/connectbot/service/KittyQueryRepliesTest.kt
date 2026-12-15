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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KittyQueryRepliesTest {
    private var now = 0L
    private val replies = KittyQueryReplies { now }

    /** What tmux next-3.9 sends a client it attaches (measured 2026-12-12). */
    private val tmuxQuery = "\u001b_Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA\u001b\\"
    private val ok = "\u001b_Gi=31;OK\u001b\\"

    private fun incoming(text: String, refused: Boolean = false) = replies.incoming(text.toByteArray(Charsets.ISO_8859_1), refused).map { String(it, Charsets.US_ASCII) }

    @Test
    fun tmuxsQueryIsAnsweredAtOnceAndTermlibsLateAnswerIsDropped() {
        assertEquals(listOf(ok), incoming("\u001b[?1049h$tmuxQuery\u001b[H"))
        now += 9_000
        assertTrue(replies.isAnsweredAlready(ok.toByteArray()))
        // Only once: a later answer with the same id is someone else's.
        assertFalse(replies.isAnsweredAlready(ok.toByteArray()))
    }

    @Test
    fun aQueryCutAcrossChunksIsStillAnswered() {
        assertEquals(emptyList<String>(), incoming("screen\u001b"))
        assertEquals(emptyList<String>(), incoming("_Gi=31,s=1,v"))
        assertEquals(listOf(ok), incoming("=1,a=q,t=d,f=24;AAAA\u001b\\"))
    }

    @Test
    fun aRefusalIsAnsweredAsTermlibWouldAndQuietIsHonoured() {
        assertEquals(listOf("\u001b_Gi=31;EPERM:user denied inline image\u001b\\"), incoming(tmuxQuery, refused = true))
        assertEquals(emptyList<String>(), incoming("\u001b_Gi=7,a=q,q=1;AAAA\u001b\\"))
        assertEquals(emptyList<String>(), incoming("\u001b_Gi=7,a=q,q=2;AAAA\u001b\\", refused = true))
    }

    @Test
    fun anImageIsNotAQueryAndOtherOutputIsLeftAlone() {
        assertEquals(emptyList<String>(), incoming("\u001b_Gi=5,a=T,f=100;iVBORw0KGgo\u001b\\"))
        assertFalse(replies.isAnsweredAlready("\u001b_Gi=5;OK\u001b\\".toByteArray()))
        assertFalse(replies.isAnsweredAlready("\u001b[?62;22c".toByteArray()))
    }

    @Test
    fun anAnswerNotSeenForAMinuteIsForgotten() {
        incoming(tmuxQuery)
        now += 61_000
        assertFalse(replies.isAnsweredAlready(ok.toByteArray()))
    }
}
