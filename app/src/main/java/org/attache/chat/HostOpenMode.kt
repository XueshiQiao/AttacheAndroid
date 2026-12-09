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

import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import java.util.UUID

/**
 * How a tmux host was opened last, as the terminal or as the chat mode,
 * kept on this phone per host. A tap on the host's row opens it the same
 * way again, so the chooser is asked once, not every time (the owner,
 * 2026-12-10: "每次进来都点这个还挺烦的"); the row's two buttons open
 * either one directly and become the new choice.
 *
 * Read off the main thread: the first read of the preferences file loads
 * it from disk.
 */
object HostOpenMode {
    enum class Mode { TERMINAL, CHAT }

    private const val PREFIX = "attache_open_mode_"

    fun all(context: Context): Map<UUID, Mode> = PreferenceManager.getDefaultSharedPreferences(context).all
        .mapNotNull { (key, value) ->
            val id = key.removePrefix(PREFIX).takeIf { key.startsWith(PREFIX) } ?: return@mapNotNull null
            val uuid = runCatching { UUID.fromString(id) }.getOrNull() ?: return@mapNotNull null
            val mode = Mode.entries.firstOrNull { it.name == value } ?: return@mapNotNull null
            uuid to mode
        }
        .toMap()

    /** `apply()`: the write goes to disk on a thread of its own. */
    fun remember(context: Context, host: UUID, mode: Mode) {
        PreferenceManager.getDefaultSharedPreferences(context).edit { putString(PREFIX + host, mode.name) }
    }
}
