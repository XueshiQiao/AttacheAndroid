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

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLogTest {
    @Test
    fun anEpochLineGivesItsTimeLevelTagAndMessage() {
        val (t, lt, msg) = AppLog.parse("1700000000.123  4321  4350 W SSH     : slow: 3 s", 0)
        assertEquals(1_700_000_000_123L, t)
        assertEquals('W' to "SSH", lt)
        assertEquals("slow: 3 s", msg)
        // Microseconds (-v usec) are cut to milliseconds; a tag with a space keeps it.
        val (t2, lt2, _) = AppLog.parse("  1700000000.123456 1 2 E Compose Runtime: x", 0)
        assertEquals(1_700_000_000_123L, t2)
        assertEquals('E' to "Compose Runtime", lt2)
    }

    @Test
    fun aLineInNoKnownFormKeepsItsText() {
        val (t, lt, msg) = AppLog.parse("\tat org.attache.Foo.bar(Foo.kt:3)", 42)
        assertEquals(42L, t)
        assertEquals('?' to "", lt)
        assertEquals("\tat org.attache.Foo.bar(Foo.kt:3)", msg)
    }

    @Test
    fun theBufferKeepsTheNewestAndHandsOutWhatCameAfter() {
        val log = AppLog(capacity = 3)
        assertEquals(0L, log.latest.value)
        for (i in 1..5) log.add(i.toLong(), 'I', "T", "m$i")
        assertEquals(5L, log.latest.value)
        assertEquals(3, log.size())
        assertEquals(listOf("m3", "m4", "m5"), log.since(0, 10).map { it.msg })
        assertEquals(listOf("m4"), log.since(3, 1).map { it.msg })
        assertEquals(emptyList<LogEntry>(), log.since(5, 10))
    }

    @Test
    fun aLineTheAppPutInItselfIsNotTakenAgainFromLogcat() {
        val log = AppLog()
        log.addOwn(1, 'I', "SSH", "connected\nsecond line")
        log.addOwn(2, 'W', "SSH", "twice")
        log.addOwn(3, 'W', "SSH", "twice")
        // logcat brings each back, one line of the message at a time.
        for ((tag, msg) in listOf("SSH" to "connected", "SSH" to "second line", "SSH" to "twice", "SSH" to "twice")) {
            log.addFromLogcat(9, 'I', tag, msg)
        }
        // A third "twice" and another tag's line are new.
        log.addFromLogcat(10, 'W', "SSH", "twice")
        log.addFromLogcat(11, 'E', "AndroidRuntime", "FATAL EXCEPTION: main")
        assertEquals(
            listOf("connected\nsecond line", "twice", "twice", "twice", "FATAL EXCEPTION: main"),
            log.since(0, 10).map { it.msg },
        )
    }

    @Test
    fun moreThanTheLimitInASecondIsCountedNotKept() {
        val log = AppLog(perSecond = 3)
        for (i in 1..10) log.add(i.toLong(), 'D', "sshlib", "packet $i", now = 5_000)
        log.add(11, 'I', "T", "next second", now = 6_000)
        assertEquals(
            listOf("packet 1", "packet 2", "packet 3", "7 lines in a second over 3 were not kept", "next second"),
            log.since(0, 20).map { it.msg },
        )
    }
}
