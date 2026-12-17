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
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneOffset

/** A turn's line and where it goes, held to the desktop TUI's own cases
 * (`tui/src/chat/view.rs`, its tests), with the words from the app's strings. */
@RunWith(AndroidJUnit4::class)
class TurnsTest {
    private val words = TurnWords(ApplicationProvider.getApplicationContext<Context>().resources)
    private val utc = ZoneOffset.UTC

    private fun numbered(key: String, queued: Boolean, at: Long, previousAt: Long?, n: Long, previousTurn: TurnStats? = null) = ChatItem.UserText(key, "hi", queued = queued, at = at, previousAt = previousAt, number = n, previousTurn = previousTurn)

    private fun reply(key: String, text: String) = ChatItem.AgentText(key, text)

    private fun footers(rows: List<Any>): Map<Int, TurnFooter> {
        val out = HashMap<Int, TurnFooter>()
        var shift = 0
        rows.forEachIndexed { k, row ->
            if (row is TurnFooter) {
                // By the place of the row it follows, among the rows given.
                out[k - 1 - shift] = row
                shift++
            }
        }
        return out
    }

    @Test
    fun dollarsReadShort() {
        assertEquals(listOf("<$0.01", "$0.42", "$12.30", "$140"), listOf(0.004, 0.42, 12.3, 140.4).map(TurnFormat::dollars))
    }

    @Test
    fun tokensReadShort() {
        assertEquals(listOf("980", "3.1k", "31k", "1.2M", "12M"), listOf(980L, 3_100L, 31_000L, 1_200_000L, 12_000_000L).map(TurnFormat::tokens))
    }

    @Test
    fun lengthsReadAsAPersonSaysThem() {
        assertEquals(listOf("41s", "3m12s", "1h05m"), listOf(41L, 192L, 3900L).map(TurnFormat::span))
        assertEquals(listOf("1m", "45m", "2h", "3d"), listOf(30L, 2700L, 7300L, 3 * 86_400L).map(TurnFormat::away))
    }

    @Test
    fun aClockSaysOnlyWhatTodayDoesNot() {
        // 2026-12-09 22:30 UTC, against the same day, an earlier day and an earlier year.
        val at = 1_796_855_400L
        assertEquals("22:30", TurnFormat.clock(at, at + 600, utc))
        assertEquals("12-09 22:30", TurnFormat.clock(at, at + 3 * 86_400, utc))
        assertEquals("2026-12-09 22:30", TurnFormat.clock(at, at + 40 * 86_400, utc))
    }

    @Test
    fun aTurnEndsWithItsOwnLineAndAQueuedMessageStaysInsideIt() {
        val turn = TurnStats(requests = 3, input = 1_200_000, cacheRead = 1_164_000, output = 3100, timedOutput = 3100, modelMs = 50_000)
        val rows = listOf(
            numbered("u1", false, 1000, null, 3),
            reply("a1", "looking"),
            numbered("q", true, 1100, 1090, 4),
            reply("a2", "both done"),
            numbered("u2", false, 9000, 1192, 5, turn),
            reply("a3", "running tests"),
        )
        val status = AgentStatus(source = "claude", lastAt = 9600)
        val out = TurnFooters.insert(rows, working = true, status = status)
        val footers = footers(out)
        // One line after the turn's last row — after the queued message's
        // answer, not after the first reply.
        assertEquals(setOf(3, 5), footers.keys)
        val f = footers.getValue(3)
        assertEquals("turn:u1", f.key)
        assertEquals("looking\n\nboth done", f.copy)
        assertEquals(turn, f.turn)
        assertFalse(f.running)
        val card = TurnLines.card(f, 9541, words, utc)
        assertEquals("3m12s · 97% cached", card.summary)
        assertEquals(
            listOf("ended" to TurnFormat.clock(1192, 9541, utc), "input" to "1.2M", "cached" to "97%", "output" to "3.1k", "tok/s" to "62", "requests" to "3", "model time" to "50s"),
            card.cells.map { it.label to it.value },
        )
        assertFalse(card.warn)
        assertFalse(card.running)
        // The running turn: a clock instead of its length, ticking with now.
        val running = footers.getValue(5)
        assertTrue(running.running)
        assertNull(running.endAt)
        val live = TurnLines.card(running, 9541, words, utc)
        assertEquals("⠙ working 9m01s", live.summary)
        assertTrue(live.running)
        assertEquals("⠹ working 9m02s", TurnLines.card(running, 9542, words, utc).lead)
    }

    @Test
    fun theRunningTurnCarriesTheStatusNumbersSoFar() {
        val rows = listOf(numbered("u1", false, 1000, null, 1), reply("a1", "on it"))
        val status = AgentStatus(source = "agy", turn = TurnStats(requests = 2, input = 50_000, cacheRead = 40_000, output = 900))
        val f = footers(TurnFooters.insert(rows, working = true, status = status)).getValue(1)
        val card = TurnLines.card(f, 1060, words, utc)
        assertEquals("⠋ working 1m00s · 2 req · in 50k · 80% cached", card.summary)
        // Opened: the numbers so far, and no end time yet.
        assertEquals(listOf("input", "cached", "output", "requests"), card.cells.map { it.label })
        // The message alone, with the agent not started on it yet, still gets the clock.
        val alone = footers(TurnFooters.insert(rows.take(1), working = true, status = null))
        assertTrue(alone.getValue(0).running)
    }

    @Test
    fun aFinishedLastTurnEndsAtTheStatusLastAt() {
        val rows = listOf(numbered("u1", false, 1000, null, 1), reply("a1", "done"))
        val status = AgentStatus(source = "claude", lastAt = 1070, turn = TurnStats(requests = 1, interrupted = true))
        val f = footers(TurnFooters.insert(rows, working = false, status = status)).getValue(1)
        assertEquals(1070L, f.endAt)
        assertEquals("stopped after 1m10s", TurnLines.card(f, 5000, words, utc).lead)
    }

    @Test
    fun theLineGoesAboveACompactionThatCameAfterTheTurn() {
        val rows = listOf(
            numbered("u1", false, 1000, null, 1),
            reply("a1", "done"),
            ChatItem.Note("c", TurnFooters.COMPACTED),
        )
        val status = AgentStatus(source = "claude", lastAt = 1070, turn = TurnStats(requests = 1))
        val out = TurnFooters.insert(rows, working = false, status = status)
        assertEquals(listOf("u1", "a1", "turn:u1", "c"), out.map { (it as? ChatItem)?.key ?: (it as TurnFooter).key })
        assertEquals("1m10s", TurnLines.card(out[2] as TurnFooter, 5000, words, utc).lead)
    }

    @Test
    fun aMessageWithNothingAfterItAndNoNumbersHasNoLine() {
        val rows = listOf(numbered("u1", false, 1000, null, 1), numbered("u2", false, 2000, null, 2))
        assertEquals(rows, TurnFooters.insert(rows, working = false, status = null))
    }

    @Test
    fun aMessageNotConfirmedYetEndsTheTurnBeforeIt() {
        val rows = listOf(
            numbered("u1", false, 1000, null, 1),
            reply("a1", "done"),
            PendingMessage(id = 1, text = "next", sentAtMs = 0, anchorKey = "a1"),
        )
        val status = AgentStatus(source = "claude", lastAt = 1030, turn = TurnStats(requests = 1))
        val out = TurnFooters.insert(rows, working = false, status = status)
        assertTrue(out[2] is TurnFooter)
        assertTrue(out[3] is PendingMessage)
    }

    @Test
    fun aTurnThatLostTheCacheIsDrawnInTheWarningColour() {
        fun footer(lost: Long, model: String? = null) = TurnFooter(
            key = "turn:u",
            startAt = 1000,
            endAt = 1277,
            turn = TurnStats(requests = 14, input = 6_400_000, cacheRead = 5_440_000, output = 13_000, cacheLost = lost, tools = 23, files = 3, added = 188, removed = 38, replyModel = model),
            running = false,
            copy = "",
        )
        val lost = TurnLines.card(footer(1, "gemini-4-hydrogen-high"), 1300, words, utc)
        assertTrue(lost.warn)
        assertEquals("cache lost", lost.lostPill)
        assertEquals("hydrogen-high · 4m37s [cache lost] · 85% cached", lost.summary)
        // The mockup's opened card, in its order, the two loss numbers in orange.
        assertEquals(
            listOf(
                TurnCell("ended", "00:21"),
                TurnCell("input", "6.4M"),
                TurnCell("cached", "85%", warn = true),
                TurnCell("output", "13k"),
                TurnCell("requests", "14"),
                TurnCell("cache lost on", "1 req", warn = true),
                TurnCell("tools", "23"),
                TurnCell("files", "3 · +188 −38"),
                TurnCell("model", "gemini-4-hydrogen-high", small = true),
            ),
            lost.cells,
        )
        assertEquals("cache lost 2×", TurnLines.card(footer(2), 1300, words, utc).lostPill)
        assertEquals("2 req", TurnLines.card(footer(2), 1300, words, utc).cells.single { it.label == "cache lost on" }.value)
        // A first turn's 0% with nothing lost is not a loss: it stays plain.
        val first = TurnLines.card(footer(0).copy(turn = TurnStats(requests = 1, input = 170_000, output = 1200)), 1300, words, utc)
        assertFalse(first.warn)
        assertNull(first.lostPill)
        assertEquals("4m37s · 0% cached", first.summary)
        assertTrue(first.cells.none { it.warn })
    }

    @Test
    fun theOwnersExampleCardReads() {
        val f = TurnFooter(
            key = "turn:u",
            startAt = 1000,
            endAt = 1182,
            turn = TurnStats(
                requests = 14, input = 1_600_000, cacheRead = 1_520_000, output = 13_000, timedOutput = 13_000, modelMs = 152_941,
                added = 188, removed = 38, costUsd = 1.19, replyModel = "claude-opus-5-5",
            ),
            running = false,
            copy = "x",
        )
        val card = TurnLines.card(f, 1200, words, utc)
        assertEquals("opus-5-5 · 3m02s · $1.19 · 95% cached", card.summary)
        assertEquals(0xFFC0602A, card.modelColor)
        assertEquals(
            listOf("ended", "input", "cached", "output", "tok/s", "cost", "requests", "model time", "model"),
            card.cells.map { it.label },
        )
        assertEquals("85", card.cells.single { it.label == "tok/s" }.value)
        assertEquals("2m32s", card.cells.single { it.label == "model time" }.value)
        // No reply model: the line starts with the time taken, with no dot.
        val bare = TurnLines.card(f.copy(turn = f.turn!!.copy(replyModel = null)), 1200, words, utc)
        assertEquals("3m02s · $1.19 · 95% cached", bare.summary)
        assertNull(bare.modelColor)
    }

    @Test
    fun theOpenedCardSaysOnlyWhatIsThere() {
        val t = TurnStats(
            requests = 14, tools = 9, toolsFailed = 1, files = 3, added = 188, removed = 38, thinking = 7600,
            cacheLost = 2, cacheWrite = 60_000, modelMs = 320_000,
        )
        assertEquals(
            listOf(
                "requests" to "14",
                "cache lost on" to "2 req",
                "tools" to "9, 1 failed",
                "files" to "3 · +188 −38",
                "thinking" to "7.6k",
                "cache written" to "60k",
                "model time" to "5m20s",
            ),
            TurnLines.cells(t, null, 0, words, utc).map { it.label to it.value },
        )
        assertEquals(emptyList<TurnCell>(), TurnLines.cells(TurnStats(), null, 0, words, utc))
        assertEquals(emptyList<TurnCell>(), TurnLines.cells(null, null, 0, words, utc))
    }

    @Test
    fun aModelReadsShortWithItsFamilysColour() {
        assertEquals("opus-5-5", TurnModels.short("claude-opus-5-5"))
        assertEquals("hydrogen-high", TurnModels.short("gemini-4-hydrogen-high"))
        assertEquals("neon", TurnModels.short("gemini-4-neon"))
        assertEquals("pro", TurnModels.short("gemini-2.5-pro"))
        assertEquals("sonnet-20241022", TurnModels.short("claude-3-5-sonnet-20241022"))
        // Not a family the card knows: left as it is.
        assertEquals("gpt-5", TurnModels.short("gpt-5"))
        assertEquals("gemini-4", TurnModels.short("gemini-4"))
        assertEquals(0xFF7A4FD0, TurnModels.color("gemini-4-neon"))
        assertEquals(0xFF1F8A8A, TurnModels.color("gemini-4-hydrogen-high"))
        assertEquals(0xFFC0602A, TurnModels.color("claude-opus-5-5"))
        assertEquals(0xFFC0602A, TurnModels.color("claude-sonnet-5"))
        // Any other model: a colour of its own, the same every time.
        assertEquals(TurnModels.color("gemini-4-carbon"), TurnModels.color("gemini-4-carbon"))
        assertTrue(TurnModels.color("gemini-4-argon") != 0xFF1F8A8A)
    }

    @Test
    fun aMessageCaptionHasItsNumberAndTimeAndAnExpiredCache() {
        val row = ChatItem.UserText("u", "hi", at = 1_796_855_220, previousAt = 1_796_851_740, cacheExpired = true, number = 12)
        val (plain, expired) = TurnLines.caption(row, 1_796_855_400, words, utc)
        assertEquals("#12 · 22:27", plain)
        assertEquals("58m since last · cache expired", expired)
        val warm = TurnLines.caption(row.copy(cacheExpired = false), 1_796_855_400, words, utc)
        assertNull(warm.second)
        assertEquals("cache expired", TurnLines.caption(row.copy(previousAt = null), 1_796_855_400, words, utc).second)
        // An older attache-host sends neither: nothing to say.
        assertEquals("" to null, TurnLines.caption(ChatItem.UserText("u", "hi"), 0, words, utc))
    }

    @Test
    fun aUserRowAndTheStatusCarryTheTurnNumbers() {
        val row = AttacheHost.item(
            JSONObject(
                """{"type":"user","key":"u5","text":"go","at":9000,"previous_at":1192,"cache_expired":true,"number":5,
                "previous_turn":{"requests":3,"input":1200000,"cache_read":1164000,"cache_lost":1,"output":3100,
                "timed_output":3100,"model_ms":50000,"interrupted":true,"cost_usd":1.19,"reply_model":"claude-opus-5-5",
                "future_field":7}}""",
            ),
        ) as ChatItem.UserText
        assertEquals(9000L, row.at)
        assertEquals(1192L, row.previousAt)
        assertEquals(true, row.cacheExpired)
        assertEquals(5L, row.number)
        val t = row.previousTurn!!
        assertEquals(3L, t.requests)
        assertEquals(1L, t.cacheLost)
        assertTrue(t.interrupted)
        assertEquals(1.19, t.costUsd!!, 1e-9)
        assertEquals("claude-opus-5-5", t.replyModel)
        // An older attache-host: none of it, and nothing guessed.
        val old = AttacheHost.item(JSONObject("""{"type":"user","key":"u","text":"go","queued":true}""")) as ChatItem.UserText
        assertTrue(old.queued)
        assertNull(old.at)
        assertNull(old.number)
        assertNull(old.previousTurn)
        val status = AttacheHost.status(JSONObject("""{"source":"agy","last_at":9600,"turn":{"requests":2,"cost_usd":null}}"""))
        assertEquals(9600L, status.lastAt)
        assertEquals(TurnStats(requests = 2), status.turn)
        assertNull(AttacheHost.status(JSONObject("""{"source":"claude"}""")).turn)
    }
}
