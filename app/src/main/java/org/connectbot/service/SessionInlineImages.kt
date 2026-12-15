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

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.connectbot.terminal.InlineImageProtocolType
import org.connectbot.terminal.InlineImages

/** Keeps image consent local to one terminal session, including concurrent requests. */
internal class SessionInlineImages(private val confirm: suspend () -> Boolean) {
    private val mutex = Mutex()

    @Volatile private var allowed: Boolean? = null

    /** The person said no to images in this session. */
    val refused: Boolean get() = allowed == false

    fun policy(setting: String): InlineImages = when (setting) {
        "off" -> InlineImages.Off

        "on" -> InlineImages.On()

        else -> InlineImages.Ask { request ->
            // A Kitty query (a=q) shows nothing, so it asks nobody and does not
            // wait behind a prompt: termlib holds the reply until this returns.
            // tmux's development build (next-3.9) queries every client it
            // attaches with i=31 and stops waiting after a few seconds; a reply
            // sent after the person confirmed was typed into the active pane as
            // keys, ESC clearing an agent's prompt and `Gi=31;OK` left in it
            // (2026-12-12; measured on an -L server: a reply 3 s late is taken,
            // one 8 s late is typed). An answer already given still holds.
            // termlib asks this on the main thread, which can still be late;
            // KittyQueryReplies answers first, off it, and drops this answer.
            if (request.protocol == InlineImageProtocolType.KITTY && request.action == "q") {
                return@Ask allowed != false
            }
            mutex.withLock {
                allowed ?: confirm().also { allowed = it }
            }
        }
    }
}
