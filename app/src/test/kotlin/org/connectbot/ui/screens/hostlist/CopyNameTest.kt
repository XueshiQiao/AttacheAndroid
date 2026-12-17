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
package org.connectbot.ui.screens.hostlist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CopyNameTest {
    @Test
    fun aCopyGetsRandomLettersDrawnAgainWhenTheNameIsTaken() {
        val draws = ArrayDeque(listOf("aaaa", "bbbb", "cccc"))
        val name = copyName(setOf("tmux Dev（复制 aaaa）", "tmux Dev（复制 bbbb）"), { draws.removeFirst() }) { "tmux Dev（复制 $it）" }
        assertEquals("tmux Dev（复制 cccc）", name)
    }

    @Test
    fun theLettersAreFourOfTheUnmistakableOnes() {
        val name = copyName(emptySet()) { it }
        assertEquals(4, name.length)
        assertTrue(name, name.all { it in "abcdefghijkmnpqrstuvwxyz23456789" })
    }
}
