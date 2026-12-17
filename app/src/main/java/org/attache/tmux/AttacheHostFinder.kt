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

package org.attache.tmux

/**
 * Where attache-host is on a host, and whether it will do. The phone
 * installs nothing (XueshiQiao/Attache AGENTS.md, "The phone works only
 * beside the TUI", 2026-12-17): the TUI and attache-host install together,
 * a TUI built from source puts it in `~/.local/bin`, Homebrew in its own
 * bin folder. Of the copies found, the newest is used.
 */
internal object AttacheHostFinder {
    /** The oldest attache-host this app works with: 0.5.0 has the daemon
     * the chat mode goes through, devices, the timings the app sends, and
     * the SFTP server files go through. */
    const val MIN_VERSION = "0.5.0"

    const val INSTALL = "brew install XueshiQiao/tap/attache"

    sealed interface Choice {
        data class Found(val path: String, val version: String) : Choice
        data class TooOld(val path: String, val version: String) : Choice
        data object Missing : Choice
    }

    /**
     * A shell line that prints `HAVE:<path>\t<version JSON>` for each copy
     * there is: in [binDir] (the setting, `~/.local/bin` unless changed),
     * then Homebrew's two folders.
     */
    fun probe(binDir: String): String {
        val quoted = "'" + binDir.trim().ifBlank { "~/.local/bin" }.replace("'", "'\"'\"'") + "'"
        return "RAW_BIN=$quoted; " +
            "case \"\$RAW_BIN\" in \"~\"*) BIN_DIR=\"\$HOME\${RAW_BIN#\\~}\" ;; *) BIN_DIR=\"\$RAW_BIN\" ;; esac; " +
            "for P in \"\$BIN_DIR/attache-host\" /opt/homebrew/bin/attache-host /usr/local/bin/attache-host; do " +
            "[ -x \"\$P\" ] && printf 'HAVE:%s\\t%s\\n' \"\$P\" \"\$(\"\$P\" version 2>/dev/null)\"; done; true"
    }

    /** What [probe] printed, as the copy to use. */
    fun choose(printed: String): Choice {
        val copies = printed.lineSequence().mapNotNull { line ->
            if (!line.startsWith("HAVE:")) return@mapNotNull null
            val parts = line.removePrefix("HAVE:").split('\t', limit = 2)
            val version = try {
                org.json.JSONObject(parts.getOrElse(1) { "" }).optString("version").ifEmpty { null }
            } catch (_: Exception) {
                null
            } ?: return@mapNotNull null
            parts[0] to version
        }.toList()
        var newest: Pair<String, String>? = null
        for (c in copies) if (newest == null || older(newest.second, c.second)) newest = c
        val (path, version) = newest ?: return Choice.Missing
        return if (older(version, MIN_VERSION)) Choice.TooOld(path, version) else Choice.Found(path, version)
    }

    /** What to tell the person when no copy will do. */
    fun advice(choice: Choice): String? = when (choice) {
        is Choice.Found -> null
        is Choice.TooOld -> "attache-host ${choice.version} on this computer is older than $MIN_VERSION, which this app needs. " +
            "Update Attaché's TUI there ($INSTALL, or rebuild it); attache-host is updated with it."
        Choice.Missing -> "attache-host is not on this computer. The chat mode works beside Attaché's TUI: " +
            "install it there ($INSTALL); attache-host comes with it."
    }

    /** Whether version [a] is older than [b], comparing `x.y.z` numerically. */
    fun older(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val diff = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (diff != 0) return diff < 0
        }
        return false
    }
}
