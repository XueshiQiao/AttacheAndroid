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

import android.content.res.Resources
import org.connectbot.R
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToLong

/**
 * What one turn cost and took, as attache-host sums it (`previous_turn` on a
 * person's message, `turn` on the status line; the desktop repo's
 * `host/README.md`). Every count is 0 when an older attache-host did not send
 * it, so a host one release behind shows fewer numbers, never wrong ones.
 */
data class TurnStats(
    val requests: Long = 0,
    /** Everything sent, summed over the requests: fresh, read from the
     * cache and written to it. */
    val input: Long = 0,
    val cacheRead: Long = 0,
    val cacheWrite: Long = 0,
    /** How many requests found the prompt cache gone (attache-host 0.3.41). */
    val cacheLost: Long = 0,
    /** Includes [thinking]. */
    val output: Long = 0,
    val thinking: Long = 0,
    /** The output of the requests [modelMs] timed: their ratio is a rate. */
    val timedOutput: Long = 0,
    val modelMs: Long = 0,
    val tools: Long = 0,
    val toolsFailed: Long = 0,
    val files: Long = 0,
    val added: Long = 0,
    val removed: Long = 0,
    val interrupted: Boolean = false,
    /** At list price; null when no request's model has a price, and for agy. */
    val costUsd: Double? = null,
    /** The model that wrote the turn's last reply (attache-host 0.3.46). */
    val replyModel: String? = null,
)

/**
 * The line under one of the agent's turns. It sits after the turn's last
 * row, so a turn that answered two messages (the second queued into it) has
 * one line, not one hung on each message.
 */
internal data class TurnFooter(
    /** `turn:` and the key of the message that started the turn. */
    val key: String,
    /** When the message that started the turn was sent, epoch seconds. */
    val startAt: Long?,
    /** When the turn ended; null while it runs or when unknown. */
    val endAt: Long?,
    val turn: TurnStats?,
    /** The turn still runs: a clock that ticks instead of its length. */
    val running: Boolean,
    /** The agent's words in the turn, for Copy. */
    val copy: String,
) {
    /** The message that started the turn, by its row's key. */
    val promptKey: String get() = key.removePrefix("turn:")
}

/**
 * Where each turn ends and which numbers belong to it — the desktop TUI's
 * `frames()` (`tui/src/chat/view.rs`), over the rows the phone draws.
 */
internal object TurnFooters {
    /** The note attache-host writes where Claude Code compacted the conversation. */
    const val COMPACTED = "Earlier conversation was compacted"

    /**
     * [rows] with a [TurnFooter] after each turn's last row. A turn starts at
     * a message sent outside a turn and ends where the next one says the
     * conversation last moved (`previous_at`, with `previous_turn` its
     * numbers) — or, for the latest, at the status's `last_at` once the agent
     * is done, with the status's `turn`. A message not confirmed yet ends the
     * turn before it, as the TUI's pending frame does.
     */
    fun insert(rows: List<Any>, working: Boolean, status: AgentStatus?): List<Any> {
        val starts = rows.indices.filter { (rows[it] as? ChatItem.UserText)?.queued == false }
        if (starts.isEmpty()) return rows
        val firstPending = rows.indexOfFirst { it is PendingMessage }.takeIf { it >= 0 }
        val footers = HashMap<Int, TurnFooter>()
        for ((n, i) in starts.withIndex()) {
            val start = rows[i] as ChatItem.UserText
            val next = starts.getOrNull(n + 1)
            val stop = listOfNotNull(next, firstPending?.takeIf { it > i }).minOrNull() ?: rows.size
            val lastTurn = next == null || next > stop
            val (turn, end) = if (next != null && next == stop) {
                val answer = rows[next] as ChatItem.UserText
                answer.previousTurn to answer.previousAt
            } else {
                status?.turn to if (working) null else status?.lastAt
            }
            val running = lastTurn && working
            if (stop == i + 1 && !running && turn == null) continue
            val copy = (i + 1 until stop).mapNotNull { k ->
                when (val row = rows[k]) {
                    is ChatItem.AgentText -> row.text.trim()
                    is MarkedText -> row.text.text.trim()
                    else -> null
                }
            }.joinToString("\n\n")
            // A compaction at the end of the range happened after the turn —
            // an idle one comes an hour after the last reply — so the line
            // goes above its note, not below it.
            // So did what comes where a copy leaves its original.
            val last = (i + 1 until stop).reversed().firstOrNull { k ->
                val note = rows[k] as? ChatItem.Note
                note?.text != COMPACTED && note?.conversation == null
            } ?: (stop - 1)
            footers[last] = TurnFooter(
                key = "turn:${start.key}",
                startAt = start.at,
                endAt = if (running) null else end,
                turn = turn,
                running = running,
                copy = copy,
            )
        }
        val out = ArrayList<Any>(rows.size + footers.size)
        rows.forEachIndexed { k, row ->
            out.add(row)
            footers[k]?.let(out::add)
        }
        return out
    }
}

/** Numbers and times as a person reads them; the same as the TUI's. */
internal object TurnFormat {
    /** A token count as it is read aloud: `980`, `3.1k`, `31k`, `1.2M`, `12M`. */
    fun tokens(n: Long): String = when {
        n < 1_000 -> n.toString()
        n < 10_000 -> String.format(Locale.ROOT, "%.1fk", n / 1e3)
        n < 1_000_000 -> "${n / 1_000}k"
        n < 10_000_000 -> String.format(Locale.ROOT, "%.1fM", n / 1e6)
        else -> "${n / 1_000_000}M"
    }

    /** A cost at list price: `$0.42`, `$12.30`, `$140`, and `<$0.01`. */
    fun dollars(usd: Double): String {
        // In millionths first, as the TUI holds it, so both round alike.
        val c = (usd * 1e6).roundToLong() / 1e6
        return when {
            c < 0.01 -> "<$0.01"
            c < 100.0 -> String.format(Locale.ROOT, "$%.2f", c)
            else -> String.format(Locale.ROOT, "$%.0f", c)
        }
    }

    /** A turn's length: `41s`, `3m12s`, `1h05m`. */
    fun span(secs: Long): String {
        val s = secs.coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> String.format(Locale.ROOT, "%dm%02ds", s / 60, s % 60)
            else -> String.format(Locale.ROOT, "%dh%02dm", s / 3600, s % 3600 / 60)
        }
    }

    /** Time away, roughly: `45m`, `2h`, `3d`. */
    fun away(secs: Long): String {
        val s = secs.coerceAtLeast(0)
        return when {
            s < 3600 -> "${(s / 60).coerceAtLeast(1)}m"
            s < 48 * 3600 -> "${s / 3600}h"
            else -> "${s / 86_400}d"
        }
    }

    /** A time as the person reads a clock: `14:32` today, `11-30 14:32`
     * earlier this year, `2025-11-30 14:32` before that — in local time. */
    fun clock(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val a = Instant.ofEpochSecond(at).atZone(zone)
        val n = Instant.ofEpochSecond(now).atZone(zone)
        return when {
            a.toLocalDate() == n.toLocalDate() -> String.format(Locale.ROOT, "%02d:%02d", a.hour, a.minute)
            a.year == n.year -> String.format(Locale.ROOT, "%02d-%02d %02d:%02d", a.monthValue, a.dayOfMonth, a.hour, a.minute)
            else -> String.format(Locale.ROOT, "%d-%02d-%02d %02d:%02d", a.year, a.monthValue, a.dayOfMonth, a.hour, a.minute)
        }
    }

    /** The running turn's spinner, a frame a second as the TUI draws it. */
    private val SPIN = listOf("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")

    fun spinner(now: Long): String = SPIN[(now % SPIN.size).toInt().let { if (it < 0) it + SPIN.size else it }]
}

/** The words of a turn's card and a message's caption, from the app's strings. */
internal class TurnWords(private val res: Resources) {
    fun stoppedAfter(span: String) = res.getString(R.string.chat_turn_stopped_after, span)
    fun working(spinner: String, span: String) = res.getString(R.string.chat_turn_working, spinner, span)
    fun cacheLost(times: Long) = if (times > 1) res.getString(R.string.chat_turn_cache_lost_times, times) else res.getString(R.string.chat_turn_cache_lost)
    fun cached(percent: Long) = res.getString(R.string.chat_turn_cached, percent)
    fun input(tokens: String) = res.getString(R.string.chat_turn_input, tokens)
    fun requestsShort(n: Long) = res.getString(R.string.chat_turn_requests_short, n)
    fun percent(n: Long) = res.getString(R.string.chat_turn_value_percent, n)
    fun toolsFailed(n: Long, failed: Long) = res.getString(R.string.chat_turn_value_tools_failed, n, failed)
    fun files(n: Long, added: Long, removed: Long) = res.getString(R.string.chat_turn_value_files, n, added, removed)

    val ended get() = res.getString(R.string.chat_turn_label_ended)
    val inputLabel get() = res.getString(R.string.chat_turn_label_input)
    val cachedLabel get() = res.getString(R.string.chat_turn_label_cached)
    val output get() = res.getString(R.string.chat_turn_label_output)
    val rate get() = res.getString(R.string.chat_turn_label_rate)
    val cost get() = res.getString(R.string.chat_turn_label_cost)
    val requests get() = res.getString(R.string.chat_turn_label_requests)
    val cacheLostOn get() = res.getString(R.string.chat_turn_label_cache_lost_on)
    val tools get() = res.getString(R.string.chat_turn_label_tools)
    val filesLabel get() = res.getString(R.string.chat_turn_label_files)
    val thinking get() = res.getString(R.string.chat_turn_label_thinking)
    val cacheWritten get() = res.getString(R.string.chat_turn_label_cache_written)
    val modelTime get() = res.getString(R.string.chat_turn_label_model_time)
    val model get() = res.getString(R.string.chat_turn_label_model)

    fun number(n: Long) = res.getString(R.string.chat_message_number, n)
    fun sinceLast(away: String) = res.getString(R.string.chat_message_since_last, away)
    fun cacheExpired() = res.getString(R.string.chat_message_cache_expired)
}

/** One number of an opened turn card: a small grey [label] over a bold
 * [value]. [warn]: drawn in the warning colour. [small]: a long value (the
 * full model id) in smaller type. */
internal data class TurnCell(val label: String, val value: String, val warn: Boolean = false, val small: Boolean = false)

/**
 * A turn's card, as words. Collapsed it is one line: a dot in [modelColor]
 * and the [model]'s short name, then [lead] (how long it took, or the running
 * clock), the solid [lostPill] when a request found the prompt cache gone,
 * then [rest]. Opened, [cells] under it, as many as there are.
 * [warn]: the card is drawn with the warning border and ground — the owner
 * asked for a turn that warns, not one more word in grey. A low share cached
 * alone is not a loss: a first turn writes everything.
 */
internal data class TurnCard(
    val model: String?,
    /** ARGB. */
    val modelColor: Long?,
    val lead: String?,
    val running: Boolean,
    val lostPill: String?,
    val rest: List<String>,
    val warn: Boolean,
    val cells: List<TurnCell>,
) {
    /** The collapsed line as plain text, the pill in brackets: for tests. */
    val summary: String
        get() {
            val head = listOfNotNull(model, lead?.let { it + (lostPill?.let { p -> " [$p]" } ?: "") })
            return (head + rest).joinToString(SEPARATOR)
        }

    companion object {
        const val SEPARATOR = " · "
    }
}

/** Short names and colours for the model that wrote a turn's reply. */
internal object TurnModels {
    private val FAMILY = Regex("^(gemini|claude)-")
    private val VERSION = Regex("^(\\d+[.-])+")

    /** `claude-opus-5-5` → `opus-5-5`, `gemini-4-hydrogen-high` →
     * `hydrogen-high`: the family and its version number go, since the card
     * is narrow; the opened card shows the full id. */
    fun short(id: String): String {
        val rest = id.replaceFirst(FAMILY, "")
        // Nothing but a version left (`gemini-4`): the family is the name.
        if (rest == id || rest.all { it.isDigit() || it == '.' }) return id
        return rest.replaceFirst(VERSION, "").ifEmpty { rest }
    }

    /** A fixed colour per model family, so the same model reads the same in
     * every turn, and any other model one derived from its name. */
    fun color(id: String): Long {
        val name = id.lowercase(Locale.ROOT)
        return when {
            "neon" in name -> 0xFF7A4FD0

            "hydrogen" in name -> 0xFF1F8A8A

            "opus" in name || name.startsWith("claude") -> 0xFFC0602A

            // String.hashCode is defined by the language, so this stays put
            // across runs and devices.
            else -> OTHERS[Math.floorMod(short(name).hashCode(), OTHERS.size)]
        }
    }

    private val OTHERS = listOf(0xFF3F7FBF, 0xFF5E8C31, 0xFFB0457A, 0xFF8A6D1F, 0xFF4F6BD0, 0xFF6D7F8C)
}

internal object TurnLines {
    /** The card for [f] at [now]. */
    fun card(f: TurnFooter, now: Long, words: TurnWords, zone: ZoneId = ZoneId.systemDefault()): TurnCard {
        val t = f.turn
        val start = f.startAt
        val end = f.endAt
        val lead = when {
            f.running -> start?.let { words.working(TurnFormat.spinner(now), TurnFormat.span(now - it)) }

            start != null && end != null && end > start -> {
                val span = TurnFormat.span(end - start)
                if (t?.interrupted == true) words.stoppedAfter(span) else span
            }

            else -> null
        }
        val lost = t?.cacheLost ?: 0
        val rest = ArrayList<String>()
        if (t != null) {
            if (f.running) {
                if (t.requests > 0) rest.add(words.requestsShort(t.requests))
                if (t.input > 0) rest.add(words.input(TurnFormat.tokens(t.input)))
            } else {
                t.costUsd?.takeIf { it >= 0.0 }?.let { rest.add(TurnFormat.dollars(it)) }
            }
            if (t.input > 0) rest.add(words.cached(t.cacheRead * 100 / t.input))
        }
        val model = t?.replyModel?.takeIf { !f.running }
        return TurnCard(
            model = model?.let(TurnModels::short),
            modelColor = model?.let(TurnModels::color),
            lead = lead,
            running = f.running,
            lostPill = if (lost > 0) words.cacheLost(lost) else null,
            rest = rest,
            warn = lost > 0,
            cells = cells(t, if (f.running) null else end, now, words, zone),
        )
    }

    /** The opened card's numbers, only those known and not zero, in the
     * owner's order. New ones go in this list; the card lays out any number. */
    fun cells(t: TurnStats?, end: Long?, now: Long, words: TurnWords, zone: ZoneId = ZoneId.systemDefault()): List<TurnCell> {
        val out = ArrayList<TurnCell>()
        if (end != null) out.add(TurnCell(words.ended, TurnFormat.clock(end, now, zone)))
        t ?: return out
        val lost = t.cacheLost > 0
        if (t.input > 0) {
            out.add(TurnCell(words.inputLabel, TurnFormat.tokens(t.input)))
            out.add(TurnCell(words.cachedLabel, words.percent(t.cacheRead * 100 / t.input), warn = lost))
        }
        if (t.output > 0) out.add(TurnCell(words.output, TurnFormat.tokens(t.output)))
        if (t.modelMs > 0 && t.timedOutput > 0) {
            out.add(TurnCell(words.rate, String.format(Locale.ROOT, "%.0f", t.timedOutput * 1000.0 / t.modelMs)))
        }
        t.costUsd?.takeIf { it >= 0.0 }?.let { out.add(TurnCell(words.cost, TurnFormat.dollars(it))) }
        if (t.requests > 0) out.add(TurnCell(words.requests, t.requests.toString()))
        if (lost) out.add(TurnCell(words.cacheLostOn, words.requestsShort(t.cacheLost), warn = true))
        if (t.tools > 0) out.add(TurnCell(words.tools, if (t.toolsFailed > 0) words.toolsFailed(t.tools, t.toolsFailed) else t.tools.toString()))
        if (t.files > 0) out.add(TurnCell(words.filesLabel, words.files(t.files, t.added, t.removed)))
        if (t.thinking > 0) out.add(TurnCell(words.thinking, TurnFormat.tokens(t.thinking)))
        if (t.cacheWrite > 0) out.add(TurnCell(words.cacheWritten, TurnFormat.tokens(t.cacheWrite)))
        if (t.modelMs > 0) out.add(TurnCell(words.modelTime, TurnFormat.span(t.modelMs / 1000)))
        t.replyModel?.let { out.add(TurnCell(words.model, it, small = true)) }
        return out
    }

    /**
     * The caption under a person's message: its number and send time, and,
     * apart, the amber note that the prompt cache had lapsed when it was
     * sent (attache-host says so for Claude only).
     */
    fun caption(row: ChatItem.UserText, now: Long, words: TurnWords, zone: ZoneId = ZoneId.systemDefault()): Pair<String, String?> {
        val plain = listOfNotNull(row.number?.let(words::number), row.at?.let { TurnFormat.clock(it, now, zone) })
            .joinToString(TurnCard.SEPARATOR)
        val expired = if (row.cacheExpired == true) {
            val at = row.at
            val previous = row.previousAt
            if (at != null && previous != null) words.sinceLast(TurnFormat.away(at - previous)) else words.cacheExpired()
        } else {
            null
        }
        return plain to expired
    }
}
