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

import org.connectbot.data.entity.Host
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The control channel's attach command, run through a real `/bin/sh` against
 * a real tmux on an isolated server (`-L`), to see that `no-output` is set by
 * the attach itself. Set later with `refresh-client -f`, it can stall the
 * channel for good (see `TmuxTrial.controlCommand`), so this is the property
 * that matters, and it depends on shell quoting no reading of the Kotlin
 * string can vouch for.
 *
 * Only the part from the version check on is run: the orphan reap before it
 * kills `tmux -C` processes, and this test must not touch any on this machine.
 */
class TmuxTrialTest {
    private val socket = "attache-mobile-test-flags-${ProcessHandle.current().pid()}"
    private val tmux = listOf("/opt/homebrew/bin/tmux", "/usr/local/bin/tmux", "/usr/bin/tmux").firstOrNull { File(it).canExecute() }

    @After
    fun stop() {
        if (tmux != null) ProcessBuilder(tmux, "-L", socket, "kill-server").redirectErrorStream(true).start().waitFor()
    }

    /** A command on the test server, which is started with -f /dev/null so
     * it never loads the person's ~/.tmux.conf (and its resurrect). */
    private fun t(vararg args: String): String {
        val p = ProcessBuilder(tmux!!, "-L", socket, "-f", "/dev/null", *args).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    /** /bin/sh running [script] with a bare `tmux` sent to the test server. */
    private fun sh(script: String, tmuxEnv: String, stdin: String = ""): String {
        val pb = ProcessBuilder("/bin/sh", "-c", "export PATH=${File(tmux!!).parent}:/usr/bin:/bin; $script").redirectErrorStream(true)
        pb.environment()["TMUX"] = tmuxEnv
        val p = pb.start()
        p.outputStream.write(stdin.toByteArray())
        p.outputStream.flush()
        if (stdin.isNotEmpty()) Thread.sleep(1_500)
        p.outputStream.close()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    @Test
    fun everySshHostAttachesWhateverItsName() {
        assertEquals(TmuxTrial.Target(null, "Dev"), TmuxTrial.targetFor(Host(nickname = "tmux Dev", hostname = "h")))
        assertEquals(TmuxTrial.Target("x", "probe"), TmuxTrial.targetFor(Host(nickname = "tmux -L x probe", hostname = "h")))
        assertEquals(TmuxTrial.Target(null, null), TmuxTrial.targetFor(Host(nickname = "tmux Dev（复制 7k3q）", hostname = "h")))
        assertEquals(TmuxTrial.Target(null, null), TmuxTrial.targetFor(Host(nickname = "My Mac", hostname = "h")))
        assertNull(TmuxTrial.targetFor(Host(nickname = "My Mac", hostname = "h", protocol = "local")))
        assertNull(TmuxTrial.targetFor(Host(nickname = "tmux Dev", hostname = "h", protocol = "telnet")))
        // A host with no tmux keeps its login shell rather than ending it.
        assertTrue(TmuxTrial.attachCommand(TmuxTrial.Target(null, null)).contains("if command -v tmux"))
    }

    @Test
    fun withoutASessionNameTheOneAttachedLastIsTakenElseMain() {
        assumeTrue("tmux is not installed", tmux != null)
        t("new-session", "-d", "-s", "older")
        t("new-session", "-d", "-s", "newer")
        // Attached once each, newer last.
        for (name in listOf("older", "newer")) {
            ProcessBuilder(tmux!!, "-L", socket, "-f", "/dev/null", "-C", "attach", "-t", name).start().apply { outputStream.close(); waitFor() }
            Thread.sleep(1_100)
        }
        val path = t("display", "-p", "#{socket_path}").trim()
        val env = "$path,0,0"
        assertEquals("newer", sh(TmuxTrial.SESSION_PICK + "; echo \"\$S\"", env).trim())
        // The control channel lands there too.
        val full = TmuxTrial.controlCommand(TmuxTrial.Target(null, null))
        val out = sh(full.substring(full.indexOf("case ")), env, "display-message -p 'in #{session_name}'\n")
        assertTrue(out, out.lines().any { it == "in newer" })
        // No server there at all: main.
        val none = File(File(path).parentFile, "attache-mobile-test-none-${ProcessHandle.current().pid()}").path
        assertEquals("main", sh(TmuxTrial.SESSION_PICK + "; echo \"\$S\"", "$none,0,0").trim())
    }

    @Test
    fun theAttachItselfTurnsOffPaneOutput() {
        assumeTrue("tmux is not installed", tmux != null)
        // The server first, without the person's ~/.tmux.conf: the command's
        // own new-session would start it loading that file.
        t("new-session", "-d", "-s", "probe")
        val full = TmuxTrial.controlCommand(TmuxTrial.Target(socket, "probe"))
        val from = full.indexOf("case ")
        assertTrue("the command checks the tmux version", from > 0)
        val script = "export PATH=${File(tmux!!).parent}:/usr/bin:/bin; " + full.substring(from)
        assertTrue("and still reaches tmux by -L only", script.contains("tmux -u -L $socket -C new-session -A \$F -s 'probe'"))

        val shell = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
        shell.outputStream.write("display-message -p '#{client_flags}'\n".toByteArray())
        shell.outputStream.flush()
        Thread.sleep(1_500)
        shell.outputStream.close()
        val out = shell.inputStream.bufferedReader().readText()
        shell.waitFor()
        val flags = out.lines().firstOrNull { it.contains("control-mode") }.orEmpty().split(',')
        assertTrue("no-output is on from the attach: $out", "no-output" in flags)
        assertTrue("and ignore-size: $out", "ignore-size" in flags)
    }
}
