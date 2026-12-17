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
import java.util.concurrent.ConcurrentHashMap

/**
 * Answers a `call` of one kind from a program on the host
 * (`attache-host device call <kind>`). [args] is what the caller passed
 * (`--args`), or null. What [write] is given goes back as the answer; the
 * call ends with exit code 0 when this returns, and with the exception's
 * message when it throws.
 */
fun interface LinkCall {
    suspend fun answer(args: Any?, write: suspend (ByteArray) -> Unit)
}

/**
 * The kinds this device answers. A new kind is one [register] wherever the
 * thing it reports lives; the connection itself does not change.
 *
 * ```
 * state   one JSON object: the app, the device, the log buffer, and one
 *         field per [StateParts] entry (the screen shown, the hosts…)
 * logs    the app's own log as text, the newest n lines (300) at level and
 *         above ({"n": 500, "level": "I"}); only warnings and errors are
 *         sent by themselves
 * ```
 */
object LinkKinds {
    private val calls = ConcurrentHashMap<String, LinkCall>()

    fun register(kind: String, call: LinkCall) {
        calls[kind] = call
    }

    fun find(kind: String): LinkCall? = calls[kind]

    init {
        register("state") { _, write -> write((StateParts.snapshot().toString(2) + "\n").toByteArray()) }
        // tsnet's own log, its last lines: when the timings show Tailscale
        // was slow and not why.
        register("tailscale-log") { _, write ->
            write((runCatching { org.attache.tailscale.TsnetNative.nativeLogTail() }.getOrDefault("") + "\n").toByteArray())
        }
        // The full log, which stays on the phone: {"n": lines (300), "level": "W"…}.
        register("logs") { args, write ->
            val a = args as? JSONObject
            val level = a?.optString("level")?.firstOrNull() ?: 'V'
            write(AppLog.app.text(a?.optInt("n", 300) ?: 300, level).toByteArray())
        }
    }
}

/** The screen shown, as the navigation names it (MainActivity sets it). */
@Volatile
var shownScreen: String? = null

/**
 * The parts of what `state` reports, each set by the part of the app that
 * knows it, under its own name: `StateParts.put("screen") { route }`.
 */
object StateParts {
    private val parts = ConcurrentHashMap<String, () -> Any?>()

    fun put(name: String, part: () -> Any?) {
        parts[name] = part
    }

    fun snapshot(): JSONObject {
        val out = JSONObject()
        for ((name, part) in parts.toSortedMap()) {
            out.put(name, runCatching { part() ?: JSONObject.NULL }.getOrElse { "failed: ${it.message}" })
        }
        return out
    }
}
