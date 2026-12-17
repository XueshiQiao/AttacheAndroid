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
package org.attache.link

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class LinkFrameTest {
    @Test
    fun aFrameIsLengthKindStreamThenBytes() {
        val f = LinkFrame.data(0x01020304, byteArrayOf(9, 8))
        assertArrayEquals(byteArrayOf(0, 0, 0, 7, 2, 1, 2, 3, 4, 9, 8), f.encode())
    }

    @Test
    fun framesComeBackWhateverPiecesTheBytesArriveIn() {
        val a = LinkFrame.control(0, JSONObject().put("op", "hello").put("n", 1))
        val b = LinkFrame.data(0x8000_0001L, ByteArray(40_000) { it.toByte() })
        val all = a.encode() + b.encode()
        for (piece in listOf(1, 3, 7, 4096, all.size)) {
            val r = LinkFrameReader()
            val got = all.toList().chunked(piece).flatMap { r.push(it.toByteArray()) }
            assertEquals("pieces of $piece", 2, got.size)
            assertEquals("hello", got[0].op())
            assertEquals(1, got[0].message()!!.getInt("n"))
            assertEquals(0x8000_0001L, got[1].stream)
            assertArrayEquals(b.bytes, got[1].bytes)
        }
    }

    @Test
    fun dataAndBrokenJsonHaveNoMessage() {
        assertNull(LinkFrame.data(1, "{}".toByteArray()).message())
        assertNull(LinkFrame(LinkFrame.CONTROL, 0, "not json".toByteArray()).message())
        assertEquals("", LinkFrame(LinkFrame.CONTROL, 0, "not json".toByteArray()).op())
    }

    private fun fails(bytes: ByteArray): String = try {
        LinkFrameReader().push(bytes)
        "no error"
    } catch (e: IOException) {
        e.message.orEmpty()
    }

    @Test
    fun aLengthOrKindOutsideTheProtocolIsAnError() {
        assertTrue(fails(byteArrayOf(0, 0, 0, 4)).startsWith("bad frame length 4"))
        assertTrue(fails(byteArrayOf(0, 0x20, 0, 0)).startsWith("bad frame length"))
        assertTrue(fails(byteArrayOf(-1, -1, -1, -1)).startsWith("bad frame length"))
        assertTrue(fails(byteArrayOf(0, 0, 0, 5, 7, 0, 0, 0, 0)).startsWith("bad frame kind 7"))
        // Not yet a whole frame: nothing, and no error.
        assertEquals(0, LinkFrameReader().push(byteArrayOf(0, 0, 0, 9, 1)).size)
    }
}
