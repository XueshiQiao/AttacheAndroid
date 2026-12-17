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
package org.attache.tailscale

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TailscaleEventsTest {
    @Test
    fun tsnetsEventsAreReadFromItsStatus() {
        val raw = """{"running":true,"events":[{"t":1700000000000,"what":"tsnet started"},{"t":1700000001200,"what":"state Running"},{"t":1700000002000,"what":"path: relay sin"}]}"""
        assertEquals(
            listOf(1_700_000_000_000L to "tsnet started", 1_700_000_001_200L to "state Running", 1_700_000_002_000L to "path: relay sin"),
            TailscaleManager.parseEvents(raw),
        )
        // An older bridge has no events; a broken status gives none.
        assertEquals(emptyList<Pair<Long, String>>(), TailscaleManager.parseEvents("""{"running":true}"""))
        assertEquals(emptyList<Pair<Long, String>>(), TailscaleManager.parseEvents("not json"))
    }
}
