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

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber

@RunWith(AndroidJUnit4::class)
class AppLogTreeTest {
    @Test
    fun timberLinesGoIntoTheAppsLogWithTheirLevelAndTag() {
        val tree = AppLogTree()
        Timber.plant(tree)
        try {
            val before = AppLog.app.latest.value
            Timber.tag("sshlib").d("Writing packet type 94")
            Timber.tag("Link").w("down: %s", "closed")
            Timber.tag("Link").e(IllegalStateException("boom"), "failed")
            val got = AppLog.app.since(before, 10)
            assertEquals(2, got.size)
            assertEquals(Triple('W', "Link", "down: closed"), Triple(got[0].level, got[0].tag, got[0].msg))
            assertEquals('E', got[1].level)
            assertTrue(got[1].msg, got[1].msg.startsWith("failed\njava.lang.IllegalStateException: boom"))
        } finally {
            Timber.uproot(tree)
        }
    }
}
