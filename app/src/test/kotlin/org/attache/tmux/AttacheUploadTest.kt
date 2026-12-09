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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AttacheUploadTest {
    @Test
    fun aPlainNameIsKept() {
        assertEquals("report-2026_final.pdf", safeRemoteName("report-2026_final.pdf"))
    }

    @Test
    fun spacesQuotesAndSlashesBecomeUnderscores() {
        // The path is pasted into a prompt, split on spaces, and goes into a
        // single-quoted shell word on the way to the host.
        assertEquals("my_photo_s_copy_1_.jpg", safeRemoteName("my photo's copy (1).jpg"))
        val odd = safeRemoteName("a'b\"c/d\\e;f\$g`h\ni.txt")
        assertTrue(odd, odd.all { it.isLetterOrDigit() || it in "._-" })
        assertTrue(odd.endsWith(".txt"))
    }

    @Test
    fun aChineseNameStaysReadable() {
        assertEquals("会议纪要.docx", safeRemoteName("会议纪要.docx"))
    }

    @Test
    fun aLongNameIsCutButKeepsItsExtension() {
        val name = safeRemoteName("x".repeat(300) + ".mp4")
        assertEquals(80, name.length)
        assertTrue(name.endsWith(".mp4"))
    }

    @Test
    fun nothingUsableBecomesFile() {
        assertEquals("file", safeRemoteName(""))
        assertEquals("file", safeRemoteName("   "))
        assertEquals("file", safeRemoteName("..."))
        assertEquals("hidden", safeRemoteName(".hidden"))
    }

    @Test
    fun attachmentsAreNamedByWhatTheyAre() {
        fun a(image: Boolean, video: Boolean) = PendingImageAttachment(0, null, isImage = image, isVideo = video)
        assertEquals("2 images", describeAttachments(listOf(a(true, false), a(true, false))))
        assertEquals("1 video", describeAttachments(listOf(a(false, true))))
        assertEquals("2 files", describeAttachments(listOf(a(true, false), a(false, false))))
    }
}
