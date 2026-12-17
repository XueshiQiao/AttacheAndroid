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

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class AttacheHostFinderTest {
    private fun have(path: String, version: String) = "HAVE:$path\t{\"version\":\"$version\",\"protocol\":2}"

    @Test
    fun theNewestCopyThatIsNewEnoughIsUsed() {
        val printed = listOf(have("/h/.local/bin/attache-host", "0.5.0"), have("/opt/homebrew/bin/attache-host", "0.5.10"), "noise").joinToString("\n")
        assertEquals(AttacheHostFinder.Choice.Found("/opt/homebrew/bin/attache-host", "0.5.10"), AttacheHostFinder.choose(printed))
        assertNull(AttacheHostFinder.advice(AttacheHostFinder.choose(printed)))
    }

    @Test
    fun onlyOldCopiesOrNoneSayWhatToInstall() {
        val old = AttacheHostFinder.choose(have("/h/.local/bin/attache-host", "0.4.2"))
        assertEquals(AttacheHostFinder.Choice.TooOld("/h/.local/bin/attache-host", "0.4.2"), old)
        assertTrue(AttacheHostFinder.advice(old)!!.contains("older than ${AttacheHostFinder.MIN_VERSION}"))
        // A copy that prints no version (an old attache-cli renamed, a
        // broken file) does not count.
        val none = AttacheHostFinder.choose("HAVE:/x/attache-host\t\nHAVE:/y/attache-host\tnot json")
        assertEquals(AttacheHostFinder.Choice.Missing, none)
        assertTrue(AttacheHostFinder.advice(none)!!.contains(AttacheHostFinder.INSTALL))
        assertEquals(AttacheHostFinder.Choice.Missing, AttacheHostFinder.choose(""))
    }

    @Test
    fun versionsCompareByNumber() {
        assertTrue(AttacheHostFinder.older("0.4.3", "0.4.10"))
        assertFalse(AttacheHostFinder.older("0.4.10", "0.4.3"))
        assertFalse(AttacheHostFinder.older("0.4.3", "0.4.3"))
        assertTrue(AttacheHostFinder.older("0.4", "0.4.1"))
    }

    /** The probe as a host's shell runs it: copies in the bin folder setting
     * (with `~`), printed with their versions; none there, nothing printed. */
    @Test
    fun theProbeFindsTheCopyInTheBinFolder() {
        val home = Files.createTempDirectory("finder").toFile()
        try {
            val bin = File(home, ".local/bin").apply { mkdirs() }
            File(bin, "attache-host").apply {
                writeText("#!/bin/sh\necho '{\"version\":\"0.5.7\",\"protocol\":2}'\n")
                setExecutable(true)
            }
            fun run(binDir: String): String {
                val p = ProcessBuilder("/bin/sh", "-c", AttacheHostFinder.probe(binDir))
                p.environment()["HOME"] = home.absolutePath
                return p.start().inputStream.readBytes().toString(Charsets.UTF_8)
            }
            val out = run("~/.local/bin")
            assertTrue(out, out.lines().first().startsWith("HAVE:${home.absolutePath}/.local/bin/attache-host\t{\"version\":\"0.5.7\""))
            val chosen = AttacheHostFinder.choose(out)
            // Homebrew's copy on this machine, if any, may be newer; the
            // scratch one is found either way.
            assertTrue(chosen.toString(), chosen is AttacheHostFinder.Choice.Found)
            val elsewhere = run("~/nowhere")
            assertFalse(elsewhere, elsewhere.contains(home.absolutePath))
        } finally {
            home.deleteRecursively()
        }
    }
}
