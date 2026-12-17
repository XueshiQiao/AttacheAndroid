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

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * One frame of attache-host's daemon protocol (XueshiQiao/Attache
 * `host/README.md`, "The daemon"):
 *
 * ```
 * u32 length (big-endian, of what follows, 5 .. 1 MiB) · u8 kind · u32 stream · bytes
 * kind 1: control, one JSON object with "op"; kind 2: data, as it is
 * ```
 *
 * [stream] is a u32 held in a Long: the daemon's own streams (calls to
 * this device) have the high bit set.
 */
class LinkFrame(val kind: Int, val stream: Long, val bytes: ByteArray) {
    /** The control message, or null for data or a body that is not JSON. */
    fun message(): JSONObject? = if (kind != CONTROL) null else runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()

    fun op(): String = message()?.optString("op").orEmpty()

    fun encode(): ByteArray {
        val out = ByteArrayOutputStream(9 + bytes.size)
        val len = 5 + bytes.size
        out.write(len ushr 24)
        out.write(len ushr 16)
        out.write(len ushr 8)
        out.write(len)
        out.write(kind)
        out.write((stream ushr 24).toInt())
        out.write((stream ushr 16).toInt())
        out.write((stream ushr 8).toInt())
        out.write(stream.toInt())
        out.write(bytes)
        return out.toByteArray()
    }

    companion object {
        const val CONTROL = 1
        const val DATA = 2
        const val MAX_FRAME = 1 shl 20

        /** Data larger than this is sent as several frames. */
        const val CHUNK = 16 * 1024

        fun control(stream: Long, message: JSONObject) = LinkFrame(CONTROL, stream, message.toString().toByteArray(Charsets.UTF_8))

        fun data(stream: Long, bytes: ByteArray) = LinkFrame(DATA, stream, bytes)
    }
}

/**
 * Cuts a byte stream, arriving in pieces of any size, into frames. A length
 * outside 5 .. [LinkFrame.MAX_FRAME] or an unknown kind is an [IOException]:
 * the stream is not this protocol (or lost a byte), and nothing after it can
 * be trusted.
 */
class LinkFrameReader {
    private var buf = ByteArray(0)

    fun push(chunk: ByteArray): List<LinkFrame> {
        buf += chunk
        val frames = mutableListOf<LinkFrame>()
        var at = 0
        while (buf.size - at >= 4) {
            val len = u32(buf, at).toInt()
            if (len < 5 || len > LinkFrame.MAX_FRAME) throw IOException("bad frame length $len")
            if (buf.size - at - 4 < len) break
            val kind = buf[at + 4].toInt() and 0xff
            if (kind != LinkFrame.CONTROL && kind != LinkFrame.DATA) throw IOException("bad frame kind $kind")
            frames += LinkFrame(kind, u32(buf, at + 5), buf.copyOfRange(at + 9, at + 4 + len))
            at += 4 + len
        }
        if (at > 0) buf = buf.copyOfRange(at, buf.size)
        return frames
    }

    private fun u32(b: ByteArray, at: Int): Long = ((b[at].toLong() and 0xff) shl 24) or
        ((b[at + 1].toLong() and 0xff) shl 16) or
        ((b[at + 2].toLong() and 0xff) shl 8) or
        (b[at + 3].toLong() and 0xff)
}
