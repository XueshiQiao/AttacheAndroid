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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.attache.tmux.TmuxCommandError
import org.attache.tmux.TmuxControl
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random

/**
 * The chat mode's way to the host: attache-host (XueshiQiao/Attache `host/`),
 * which the phone installs on connect ([TmuxControl.cli]). Everything about
 * agents, which pane runs which, what they are doing, their conversations,
 * comes from it, read from what the agents write for themselves; nothing the
 * desktop app installed is read any more.
 *
 * Short commands go through the tmux control channel that is already open
 * (`run-shell`), one round trip where a fresh SSH exec channel costs three,
 * about 1.5 s on the owner's relayed 5G link. `follow` is long-lived and gets
 * an exec channel of its own.
 */
/** What `input` did: sent, or why not. */
data class InputResult(val sent: Boolean, val why: String?)

/** What attache-host read off a Claude pane; nothing at all on another agent. */
data class ScreenReading(
    /** Claude's input box is on screen. */
    val prompt: Boolean,
    val approval: ApprovalPrompt?,
    val panel: List<String>?,
    /** attache-host's hash of [panel]: an Enter, the key that chooses, names
     * it and is pressed only on that very panel. */
    val panelFingerprint: String?,
    val activity: AgentActivity?,
    /** A question Claude asked (`AskUserQuestion`). */
    val question: QuestionPrompt? = null,
    /** The next message Claude suggests, drawn faint in its own empty input
     * box (attache-host 0.3.32, XueshiQiao/Attache#47). Offered in our
     * composer only: taking it fills our field and sends Claude nothing. */
    val suggestion: String? = null,
)

/** A saved project; [exists] is whether its folder was there when read. */
data class Project(val id: String, val name: String, val path: String, val command: String, val exists: Boolean)

/**
 * A name put on a tmux window ("Follow up", "Daily") so a window worth
 * coming back to stands apart from one to close when it is done. Which tags
 * there are is attache-host's, in the host's `~/.config/attache-tags.toml`;
 * which window carries which is the window's own tmux option
 * `@attache_tags`, tag ids joined by commas. [color] is one of
 * [AttacheHost.TAG_COLORS].
 */
data class WindowTag(val id: String, val name: String, val color: String)

/** What attache-host's cards say about a host's panes: each window's tags
 * (window id → tag ids) and each name a person gave a pane (pane id → name). */
data class Cards(val tags: Map<String, List<String>> = emptyMap(), val names: Map<String, String> = emptyMap())

/** What `projects` answers: the saved ones, and the commands to offer when one is saved. */
data class ProjectList(val projects: List<Project>, val commands: List<String>)

/** What `project open` answered: [why] it made no window, or the new
 * window (`@7`) and its pane (`%9`) when the host named them. */
data class ProjectOpening(val why: String?, val window: String?, val pane: String?)

/** The three things a project is, as typed. */
data class ProjectDraft(val name: String, val path: String, val command: String)

object AttacheHost {
    /**
     * Runs `attache-host <args>` and returns what it printed; null when
     * attache-host is not there or tmux refused.
     *
     * **What `run-shell` prints is not its reply.** Measured on tmux 3.6a over
     * a control client: the reply block arrives empty and the output follows
     * it as bare lines, which a client pairing replies with blocks never sees.
     * So the output goes into a tmux buffer, and `show-buffer`, which tmux runs
     * only after the script has finished, reads it as an ordinary reply. Three
     * lines, not one: a line of three commands gets three reply blocks.
     */
    suspend fun lines(tmux: TmuxControl, args: String): List<String>? {
        val cli = tmux.cli() ?: return null
        // On the daemon link when it is up: one request, one answer. A
        // command it would not start (refused, the link gone) is a failure,
        // as tmux's own error is below; its exit code is not, as below.
        tmux.viaLink(org.attache.link.HostLink.words(args))?.let { (out, exit) ->
            if (exit.why != null) return null
            return String(out, Charsets.UTF_8).lines().filter { it.isNotBlank() }
        }
        return linesVia(tmux::query, cli, args)
    }

    /** [lines], given a way to send one tmux command and read its reply. */
    internal suspend fun linesVia(query: suspend (String) -> List<String>, cli: String, args: String): List<String>? {
        // Per call: the phone and the tablet can ask the same server at once.
        val buffer = "attache-host-" + Random.nextLong().toULong().toString(16)
        val script = "${shell(cli)} $args 2>/dev/null | tmux load-buffer -b $buffer -"
        try {
            query("run-shell " + tmuxQuote(script.replace("#", "##")))
            org.attache.link.timingStep("run-shell answered")
            return try {
                // The buffer ends in a newline, which comes back as an empty line.
                query("show-buffer -b $buffer").filter { it.isNotBlank() }.also { org.attache.link.timingStep("show-buffer answered") }
            } catch (_: TmuxCommandError) {
                // Nothing printed: tmux makes no buffer of nothing.
                emptyList()
            }
        } catch (e: TmuxCommandError) {
            return null
        } finally {
            withContext(NonCancellable) {
                try {
                    query("delete-buffer -b $buffer")
                } catch (_: Exception) {
                }
            }
        }
    }

    /** Runs `attache-host <args>` for its effect only. */
    suspend fun run(tmux: TmuxControl, args: String): Boolean {
        val cli = tmux.cli() ?: return false
        tmux.viaLink(org.attache.link.HostLink.words(args))?.let { (_, exit) -> return exit.why == null }
        return runVia(tmux::query, cli, args)
    }

    /** [run], given a way to send one tmux command. */
    internal suspend fun runVia(query: suspend (String) -> List<String>, cli: String, args: String): Boolean = try {
        query("run-shell " + tmuxQuote("${shell(cli)} $args >/dev/null 2>&1".replace("#", "##")))
        true
    } catch (_: TmuxCommandError) {
        false
    }

    // Projects (attache-host 0.3.9): a folder and the command to start in
    // it, kept on the host in ~/.config/attache-projects.toml, so a window
    // can be closed and made again with one tap, here and on the desktop.
    // Only ids are written into a command as themselves; the three pieces of
    // the person's own text go base64-encoded.

    private val PROJECT_ID = Regex("[A-Za-z0-9_-]{1,128}")
    private val SESSION_ID = Regex("\\$\\d+")
    private val WINDOW_ID = Regex("@\\d+")
    private val PANE_ID = Regex("%\\d+")

    /** "=" is the base64 of nothing, so an empty text still passes an argument. */
    private fun b64(text: String): String = android.util.Base64.encodeToString(text.toByteArray(), android.util.Base64.NO_WRAP).ifEmpty { "=" }

    /** The line that answers with [flag], when there is one. */
    private fun answer(lines: List<String>?, flag: String): JSONObject? = lines?.firstNotNullOfOrNull {
        try {
            JSONObject(it).takeIf { o -> o.has(flag) }
        } catch (_: Exception) {
            null
        }
    }

    /** Null when it happened; else why not, in words to show. */
    private fun refusal(lines: List<String>?, flag: String): String? {
        if (lines == null) return "the host did not answer"
        val o = answer(lines, flag) ?: return "attache-host on the host does not know projects yet (it needs 0.3.13)"
        return if (o.optBoolean(flag)) null else o.optString("why").ifEmpty { "attache-host refused" }
    }

    /**
     * The saved projects, in the file's order, and the person's often-used
     * commands; null when the host could not be asked or did not answer
     * whole. A whole answer ends with a `{"commands":[…]}` line: without it
     * (an attache-host that failed prints nothing) there is no telling "none
     * saved" from "not read".
     */
    suspend fun projects(tmux: TmuxControl): ProjectList? {
        val out = lines(tmux, "projects") ?: return null
        val last = try {
            JSONObject(out.lastOrNull() ?: return null).optJSONArray("commands") ?: return null
        } catch (_: Exception) {
            return null
        }
        val commands = (0 until last.length()).map { last.optString(it) }.filter { it.isNotEmpty() }
        return ProjectList(parseProjects(out), commands)
    }

    internal fun parseProjects(out: List<String>): List<Project> {
        return out.mapNotNull {
            try {
                val o = JSONObject(it)
                val id = o.getString("id")
                if (!PROJECT_ID.matches(id)) return@mapNotNull null
                Project(id, o.getString("name"), o.getString("path"), o.optString("command"), o.optBoolean("exists", true))
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Saves a new project, or changes the one with [id]. Null when saved, else why not. */
    suspend fun saveProject(tmux: TmuxControl, id: String?, draft: ProjectDraft): String? {
        if (id != null && !PROJECT_ID.matches(id)) return "not a project id"
        val which = if (id == null) "" else "--id $id "
        val args = "project save $which--name ${b64(draft.name)} --path ${b64(draft.path)} --command ${b64(draft.command)}"
        return refusal(lines(tmux, args), "saved")
    }

    suspend fun removeProject(tmux: TmuxControl, id: String): String? {
        if (!PROJECT_ID.matches(id)) return "not a project id"
        return refusal(lines(tmux, "project remove $id"), "removed")
    }

    // Window tags (attache-host 0.3.22). Only ids and colour names are
    // written into a command as themselves; a tag's name goes base64-encoded.

    /** The colour names attache-host accepts, in the order a picker offers them. */
    val TAG_COLORS = listOf("gray", "red", "orange", "yellow", "green", "teal", "blue", "purple", "pink")

    /** The host's tags in the file's order; null when the host could not be
     * asked or its attache-host does not know tags. */
    suspend fun tags(tmux: TmuxControl): List<WindowTag>? = parseTags(lines(tmux, "tags") ?: return null)

    internal fun parseTags(out: List<String>): List<WindowTag>? {
        val list = out.firstNotNullOfOrNull {
            try {
                JSONObject(it).optJSONArray("tags")
            } catch (_: Exception) {
                null
            }
        } ?: return null
        return (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id")
            val name = o.optString("name")
            if (!PROJECT_ID.matches(id) || name.isEmpty()) return@mapNotNull null
            WindowTag(id, name, o.optString("color").takeIf { it in TAG_COLORS } ?: TAG_COLORS[0])
        }
    }

    /** Makes a tag, or with [id] changes that one. The tag as kept, or why not. */
    suspend fun saveTag(tmux: TmuxControl, id: String?, name: String, color: String): Pair<WindowTag?, String?> {
        if (id != null && !PROJECT_ID.matches(id)) return null to "not a tag id"
        if (color !in TAG_COLORS || name.isBlank()) return null to "a tag needs a name and one of the colours"
        val idArg = id?.let { "--id $it " } ?: ""
        val out = lines(tmux, "tag save $idArg--name ${b64(name.trim())} --color $color")
        tagRefusal(out, "saved")?.let { return null to it }
        val o = answer(out, "saved") ?: return null to "attache-host answered without the tag"
        val kept = o.optString("id")
        if (!PROJECT_ID.matches(kept)) return null to "attache-host answered without the tag"
        return WindowTag(kept, o.optString("name"), o.optString("color")) to null
    }

    /** Forgets a tag and takes it off every window. Null when done, or why not. */
    suspend fun removeTag(tmux: TmuxControl, id: String): String? {
        if (!PROJECT_ID.matches(id)) return "not a tag id"
        return tagRefusal(lines(tmux, "tag remove $id"), "removed")
    }

    private fun tagRefusal(lines: List<String>?, flag: String): String? {
        if (lines == null) return "the host did not answer"
        val o = answer(lines, flag) ?: return "attache-host on the host does not know tags yet (it needs 0.3.22)"
        return if (o.optBoolean(flag)) null else o.optString("why").ifEmpty { "attache-host refused" }
    }

    /** Every window's tag ids on the server, keyed by window id; windows with
     * none are absent. From attache-host's cards (`attache-host cards`, 0.3.36,
     * XueshiQiao/Attache#51): tmux holds no tags. */
    suspend fun windowTags(tmux: TmuxControl): Map<String, List<String>>? = try {
        val line = lines(tmux, "cards")?.firstOrNull { it.contains("\"cards\"") } ?: return null
        parseCards(JSONObject(line)).tags
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The `cards` line of `agents --watch` (or of `attache-host cards`):
     * each window's tags and each name a person gave a pane. */
    fun parseCards(event: JSONObject): Cards {
        val tags = mutableMapOf<String, List<String>>()
        val names = mutableMapOf<String, String>()
        val rows = event.optJSONArray("panes")
        for (i in 0 until (rows?.length() ?: 0)) {
            val row = rows?.optJSONObject(i) ?: continue
            val pane = row.optString("pane")
            val window = row.optString("window")
            val ids = row.optJSONArray("tags")
            val kept = (0 until (ids?.length() ?: 0)).mapNotNull { ids?.optString(it)?.takeIf { id -> PROJECT_ID.matches(id) } }.distinct()
            if (kept.isNotEmpty() && WINDOW_ID.matches(window)) tags[window] = kept
            val name = if (row.isNull("name")) "" else row.optString("name")
            if (name.isNotEmpty() && PANE_ID.matches(pane)) names[pane] = name
        }
        return Cards(tags, names)
    }

    /** Makes [window] carry exactly [ids], on attache-host's cards; every
     * client hears of it from its watch. False when refused. */
    suspend fun setWindowTags(tmux: TmuxControl, window: String, ids: List<String>): Boolean {
        if (!WINDOW_ID.matches(window)) return false
        val kept = ids.filter { PROJECT_ID.matches(it) }
        val out = lines(tmux, "tag window $window ${kept.joinToString(",")}".trimEnd())
        return tagRefusal(out, "set") == null
    }

    /** A new window in [session] (`$3`), in the project's folder, running
     * its command. tmux selects it and says so itself. Null when opened. */
    suspend fun openProject(tmux: TmuxControl, id: String, session: String): ProjectOpening {
        if (!PROJECT_ID.matches(id) || !SESSION_ID.matches(session)) {
            return ProjectOpening("not a project or a session id", null, null)
        }
        // Quoted: this is a shell line, and `$3` unquoted is a variable.
        val out = lines(tmux, "project open $id --session '$session'")
        refusal(out, "opened")?.let { return ProjectOpening(it, null, null) }
        val o = answer(out, "opened")
        return ProjectOpening(
            why = null,
            window = o?.optString("window")?.takeIf { WINDOW_ID.matches(it) },
            pane = o?.optString("pane")?.takeIf { PANE.matches(it) },
        )
    }

    /**
     * A new pane beside [pane] (below with [down]), in its folder: the agent
     * the pane runs, started the same way as a new conversation, or with
     * [shell] the shell (attache-host 0.3.52 `split`; the decisions are in the
     * desktop repository's docs/split-panes.md). tmux makes the new pane its
     * window's active one. [ProjectOpening.why] is null when it was made.
     */
    suspend fun split(tmux: TmuxControl, pane: String, down: Boolean, shell: Boolean): ProjectOpening {
        if (!PANE.matches(pane)) return ProjectOpening("not a pane id", null, null)
        val flags = (if (down) " --down" else "") + (if (shell) " --shell" else "")
        // Quoted: this is a shell line, and `%3` is safe but kept like the others.
        val out = lines(tmux, "split '$pane'$flags")
        refusal(out, "split")?.let { return ProjectOpening(it, null, null) }
        val o = answer(out, "split") ?: return ProjectOpening("attache-host on the host is too old to split", null, null)
        return ProjectOpening(
            why = null,
            window = o.optString("window").takeIf { WINDOW_ID.matches(it) },
            pane = o.optString("pane").takeIf { PANE.matches(it) },
        )
    }

    /** A copy of the conversation in [paneId], opened at [forkPlace]
     * ([ConversationFork]). A long one takes the host seconds to write. */
    suspend fun fork(tmux: TmuxControl, paneId: String, forkCut: ForkCut, forkPlace: ForkPlace): ForkOutcome {
        require(PANE.matches(paneId)) { "not a pane id" }
        val sessionId = if (forkPlace == ForkPlace.WINDOW) tmux.query("display-message -p -t $paneId '#{session_id}'").firstOrNull()?.trim() else null
        val hostWords = ConversationFork.hostWords(paneId, forkCut, forkPlace, sessionId)
            ?: return ForkOutcome.NotForked("That message is not in the conversation any more")
        return ConversationFork.parseOutcome(lines(tmux, hostWords))
    }

    /** What saving [window] (`@7`) would start from; null when the host could not say. */
    suspend fun draftProject(tmux: TmuxControl, window: String): ProjectDraft? {
        if (!WINDOW_ID.matches(window)) return null
        val o = answer(lines(tmux, "project draft $window"), "draft")?.takeIf { it.optBoolean("draft") } ?: return null
        return ProjectDraft(o.optString("name"), o.optString("path"), o.optString("command"))
    }

    /** Every agent, or the one in [pane]; null when attache-host could not be asked. */
    suspend fun agents(tmux: TmuxControl, pane: String? = null): List<AgentPane>? {
        require(pane == null || PANE.matches(pane)) { "not a pane id" }
        val out = lines(tmux, if (pane == null) "agents" else "agents --pane $pane") ?: return null
        return parseAgents(out)
    }

    /**
     * Makes [name] [pane]'s title (attache-host 0.3.5), which the agent in it
     * then cannot change, so the phone, the desktop and every terminal on
     * tmux show the same name; a blank [name] gives the title back to the
     * agent. Nothing is typed into the agent. True when tmux took it.
     */
    suspend fun rename(tmux: TmuxControl, pane: String, name: String): Boolean {
        if (!PANE.matches(pane)) return false
        // "=" is the base64 of nothing, so a reset still passes an argument.
        val b64 = name.trim().takeIf { it.isNotEmpty() }
            ?.let { android.util.Base64.encodeToString(it.toByteArray(), android.util.Base64.NO_WRAP) } ?: "="
        val out = lines(tmux, "rename $pane --name $b64") ?: return false
        return out.any {
            try {
                JSONObject(it).optBoolean("renamed")
            } catch (_: Exception) {
                false
            }
        }
    }

    /** The person has looked at this conversation: Done becomes Idle. */
    suspend fun seen(tmux: TmuxControl, kind: String, conversation: String) {
        if (ID.matches(kind) && ID.matches(conversation)) run(tmux, "seen $kind $conversation")
    }

    /**
     * Types [text] into [pane], then Enter: one message at a time per pane,
     * whichever device sends it. attache-host sends it only if Claude's own
     * input box is on screen with nothing over it, read again on the host
     * just before typing.
     */
    suspend fun send(tmux: TmuxControl, pane: String, text: String): InputResult {
        require(PANE.matches(pane)) { "not a pane id" }
        val b64 = android.util.Base64.encodeToString(text.toByteArray(), android.util.Base64.NO_WRAP)
        return parseInput(lines(tmux, "input $pane --text $b64 --enter"))
    }

    /** What the agent in [paneId] can go back to, or why there is no list. */
    suspend fun savedConversations(tmux: TmuxControl, paneId: String): Pair<List<SavedConversation>?, String?> {
        require(PANE.matches(paneId)) { "not a pane id" }
        return SavedConversations.parseList(lines(tmux, "conversations $paneId"))
    }

    /**
     * Makes the agent in [paneId] go back to a conversation. attache-host types
     * the agent's own `/resume <id>`, checked to be alone in its input box,
     * and answers once the agent's own record says it is on it, or after 30 s.
     */
    suspend fun resumeConversation(tmux: TmuxControl, paneId: String, conversationId: String): ResumeOutcome {
        require(PANE.matches(paneId) && ID.matches(conversationId)) { "not a pane or a conversation id" }
        return SavedConversations.parseOutcome(lines(tmux, "resume $paneId --to $conversationId"))
    }

    /**
     * Presses [key] in [pane], but only while [condition] holds on the host,
     * checked holding the pane right before the key goes out: what the phone
     * was shown is a request, not a permission. `approval:<fingerprint>` for
     * a digit on that very menu, `panel` for a panel's arrows, Tab and Esc,
     * `panel:<fingerprint>` for those and Enter on that very panel, and
     * `working` for the Esc that stops a turn. A key that lands elsewhere can cost the
     * session its prompt cache (an Esc on the idle prompt is half of the two
     * that open the rewind menu, a Tab turns thinking on or off).
     */
    suspend fun key(tmux: TmuxControl, pane: String, key: String, condition: String): InputResult {
        require(PANE.matches(pane) && KEY.matches(key) && CONDITION.matches(condition)) { "not a pane, a key or a condition" }
        return parseInput(lines(tmux, "input $pane --key $key --if $condition"))
    }

    /**
     * Picks row [row] of the question on screen: an answer's number, or
     * `submit` for a multiple choice's Submit row. attache-host moves the
     * cursor there with arrows, reads the screen again, and presses Enter
     * only if the cursor arrived on that very question ([fingerprint]).
     */
    suspend fun choose(tmux: TmuxControl, pane: String, row: String, fingerprint: String): InputResult {
        require(PANE.matches(pane) && ROW.matches(row) && FINGERPRINT.matches(fingerprint)) { "not a pane, a row or a fingerprint" }
        return parseInput(lines(tmux, "input $pane --choose $row --if question:$fingerprint"))
    }

    /** What `input` printed; a host that printed nothing (attache-host
     * missing, or one from before protocol 2) sent nothing either. */
    fun parseInput(lines: List<String>?): InputResult {
        val o = lines?.lastOrNull()?.let {
            try {
                JSONObject(it)
            } catch (_: Exception) {
                null
            }
        } ?: return InputResult(false, "unreachable")
        return InputResult(o.optBoolean("sent"), o.optStringOrNull("why"))
    }

    /** The shell command that keeps this host's agents (or [pane]'s agent
     * and screen) coming over an exec channel. */
    fun watchCommand(cli: String, pane: String? = null): String {
        require(pane == null || PANE.matches(pane)) { "not a pane id" }
        return "${shell(cli)} agents --watch" + (pane?.let { " --pane $it" } ?: "")
    }

    /** The shell command that keeps the host's AI subscription usage
     * coming (`usage --watch`, attache-host 0.3.0; refreshed by the Mac
     * desktop app since 0.3.3). An older attache-host prints its usage text
     * and exits, which reads as no usage at all. */
    fun usageWatchCommand(cli: String): String = "${shell(cli)} usage --watch"

    /** The agents in a `watch` event, as [parseAgents] reads `agents`. */
    fun agentsEvent(o: JSONObject): List<AgentPane> {
        val a = o.optJSONArray("agents") ?: JSONArray()
        return parseAgents((0 until a.length()).mapNotNull { a.optJSONObject(it)?.toString() })
    }

    /** What attache-host read off the pane's screen (`screen`, or a watch's
     * `screen` event). */
    fun screen(o: JSONObject): ScreenReading {
        val approval = o.optJSONObject("approval")?.let { a ->
            val opts = a.optJSONArray("options") ?: JSONArray()
            val subject = a.optJSONArray("subject") ?: JSONArray()
            ApprovalPrompt(
                subject = (0 until subject.length()).map { subject.optString(it) },
                question = a.optString("question"),
                options = (0 until opts.length()).mapNotNull { i ->
                    val opt = opts.optJSONObject(i) ?: return@mapNotNull null
                    ApprovalPrompt.Option(opt.optInt("number"), opt.optString("label"), opt.optStringOrNull("risk"))
                },
                fingerprint = a.optString("fingerprint"),
            ).takeIf { it.options.isNotEmpty() && FINGERPRINT.matches(it.fingerprint) }
        }
        val panel = o.optJSONArray("panel")?.let { p -> (0 until p.length()).map { p.optString(it) } }
        val activity = o.optJSONObject("activity")?.let { AgentActivity(it.optString("verb"), it.optStringOrNull("detail")) }
        val panelFingerprint = o.optStringOrNull("panel_fingerprint")?.takeIf { FINGERPRINT.matches(it) }
        val question = o.optJSONObject("question")?.let(::question)
        val suggestion = o.optStringOrNull("suggestion")?.takeIf { it.isNotBlank() }
        return ScreenReading(o.optBoolean("prompt"), approval, panel, panelFingerprint, activity, question, suggestion)
    }

    /** A `question` in a screen reading; null without a fingerprint or rows,
     * since then nothing on it can be answered. */
    fun question(q: JSONObject): QuestionPrompt? {
        val opts = q.optJSONArray("options") ?: JSONArray()
        val tabs = q.optJSONArray("tabs") ?: JSONArray()
        val answers = q.optJSONArray("answers") ?: JSONArray()
        return QuestionPrompt(
            header = q.optString("header"),
            question = q.optString("question"),
            tabs = (0 until tabs.length()).mapNotNull { i ->
                tabs.optJSONObject(i)?.let { QuestionPrompt.Tab(it.optString("title"), it.optBoolean("answered")) }
            },
            multi = q.optBoolean("multi"),
            review = q.optBoolean("review"),
            answers = (0 until answers.length()).mapNotNull { i ->
                answers.optJSONObject(i)?.let { it.optString("question") to it.optString("answer") }
            },
            options = (0 until opts.length()).mapNotNull { i ->
                val o = opts.optJSONObject(i) ?: return@mapNotNull null
                if (!o.has("number")) return@mapNotNull null
                QuestionPrompt.Option(
                    number = o.optInt("number"),
                    label = o.optString("label"),
                    description = o.optString("description"),
                    typed = o.optBoolean("typed"),
                    checked = o.optBoolean("checked"),
                )
            },
            submitRow = q.optBoolean("submit_row"),
            fingerprint = q.optString("fingerprint"),
        ).takeIf { it.options.isNotEmpty() && FINGERPRINT.matches(it.fingerprint) }
    }

    /** Why attache-host did not send, in words for a notice. */
    fun refusal(why: String?): String = when (why) {
        "question" -> "Answer the question first"
        "panel" -> "Close the panel first"
        "no_prompt" -> "Claude's input box is not on screen"
        "no_agent" -> "No agent runs in this pane"
        "enter_withheld" -> "A menu came up in Claude as it was typed, so it was not sent; answer it, then tap Send again"
        "panel_changed" -> "The panel changed"
        "question_gone" -> "The question was answered already"
        "question_changed" -> "The question changed"
        "no_such_option" -> "That answer is not on the menu"
        "panel_closed" -> "The panel has closed"
        "typed_answer" -> "That answer needs typing, in the terminal"
        "not_working" -> "It has already stopped"
        "not_claude" -> "Only Claude's screen can be answered from here"
        "busy" -> "Another device is typing into this pane"
        "unreachable" -> "attache-host did not answer, so this may or may not have been sent"
        else -> "tmux did not take it"
    }.let { if (why == "enter_withheld" || why == "unreachable") it else "$it, so nothing was sent" }

    /** The shell command that follows a conversation over an exec channel. */
    fun followCommand(cli: String, kind: String, transcript: String, before: Long? = null): String {
        require(ID.matches(kind) && isFollowablePath(transcript)) { "not a kind or a transcript" }
        val tail = before?.let { " --before $it" }.orEmpty()
        return "${shell(cli)} follow $kind ${shell(transcript)}$tail"
    }

    /** A transcript path goes onto a shell command line, so only an absolute
     * `.jsonl` path with nothing a terminal would act on gets that far; it is
     * single-quoted on top of that. */
    fun isFollowablePath(path: String): Boolean = path.startsWith("/") && path.endsWith(".jsonl") &&
        path.length <= 4096 && path.none { it < ' ' || it == '\u007f' }

    fun parseAgents(lines: List<String>): List<AgentPane> = lines.mapNotNull { line ->
        val o = try {
            JSONObject(line)
        } catch (_: Exception) {
            return@mapNotNull null
        }
        val pane = o.optString("pane").takeIf { PANE.matches(it) } ?: return@mapNotNull null
        val windowName = o.optString("window_name")
        // A renamed pane's title is the person's, shown as it is, not
        // cleaned as an agent's own title would be.
        val name = o.optStringOrNull("name")?.trim()?.ifEmpty { null }
        val topic = o.optStringOrNull("topic")?.trim()?.ifEmpty { null }
        val kind = o.optString("kind")
        val label = o.optStringOrNull("label")?.trim()?.ifEmpty { null } ?: WindowName.label(kind)
        AgentPane(
            paneId = pane,
            sessionName = o.optString("session"),
            windowId = o.optString("window"),
            windowName = windowName,
            path = o.optString("path"),
            kind = kind,
            phase = when (o.optString("state")) {
                "working" -> AgentPhase.WORKING
                "needs_you" -> AgentPhase.NEEDS_YOU
                "done" -> AgentPhase.DONE
                else -> AgentPhase.IDLE
            },
            sinceEpochSec = o.optLongOrNull("since"),
            title = name ?: topic ?: label,
            transcriptPath = o.optStringOrNull("transcript"),
            model = o.optStringOrNull("model"),
            conversation = o.optStringOrNull("conversation"),
            name = name,
            topic = topic,
            label = label,
        )
    }.sortedWith(compareBy<AgentPane>({ it.phase.ordinal }, { -(it.sinceEpochSec ?: 0L) }))

    /**
     * The rows after an `items` event: rows [from]… replaced, or all of them
     * on a [fresh] read. A row this app cannot read stays as null, because
     * `from` counts it: dropping it made every later `from` land a row off,
     * so rows went missing or showed twice — what a client one release
     * behind did the day `narration` was added.
     */
    fun splice(rows: List<ChatItem?>, from: Int, items: JSONArray, fresh: Boolean): List<ChatItem?> {
        val parsed = (0 until items.length()).map { i -> items.optJSONObject(i)?.let(::item) }
        return if (fresh) parsed else rows.take(from) + parsed
    }

    /** One row of a conversation, as `follow` sends it. */
    fun item(o: JSONObject): ChatItem? {
        val key = o.optString("key").ifEmpty { return null }
        return when (o.optString("type")) {
            "user" -> ChatItem.UserText(
                key,
                o.optString("text"),
                queued = o.optBoolean("queued"),
                at = o.optLongOrNull("at"),
                previousAt = o.optLongOrNull("previous_at"),
                cacheExpired = o.optBooleanOrNull("cache_expired"),
                number = o.optLongOrNull("number"),
                previousTurn = o.optJSONObject("previous_turn")?.let(::turn),
            )

            "agent" -> ChatItem.AgentText(key, o.optString("text"))

            // attache-host 0.3.17: a line written to the person that the
            // transcript files as thinking. Shown, not folded with the work.
            "narration" -> ChatItem.AgentText(key, o.optString("text"), narration = true)

            "thinking" -> ChatItem.Thinking(key, o.optString("text"))

            "tool" -> ChatItem.ToolStep(
                key = key,
                name = o.optString("name"),
                summary = o.optString("summary"),
                detail = o.optString("detail"),
                result = o.optStringOrNull("result"),
                isError = o.optBoolean("error"),
                diff = (o.optJSONArray("diff") ?: JSONArray()).let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        val pair = a.optJSONArray(i) ?: return@mapNotNull null
                        DiffLine(pair.optString(0).firstOrNull() ?: ' ', pair.optString(1))
                    }
                },
            )

            "output" -> ChatItem.CommandOutput(key, o.optString("text"), isError = o.optBoolean("error"), raw = o.optString("raw"))

            "note" -> ChatItem.Note(key, o.optString("text"), conversation = o.optString("conversation").takeIf(ID::matches))

            else -> null
        }
    }

    /** `{"t":"plan","steps":[{"title","status"}]}`; an untitled step is dropped. */
    fun plan(o: JSONObject): List<PlanStep> {
        val steps = o.optJSONArray("steps") ?: return emptyList()
        return (0 until steps.length()).mapNotNull { i ->
            val step = steps.optJSONObject(i) ?: return@mapNotNull null
            val title = step.optString("title").trim()
            if (title.isEmpty()) null else PlanStep(title, step.optString("status", "pending"))
        }
    }

    /** What the header shows, as `follow` sends it. */
    fun status(o: JSONObject): AgentStatus = AgentStatus(
        source = o.optString("source").ifEmpty { "agent" },
        model = o.optStringOrNull("model"),
        modelId = o.optStringOrNull("model_id"),
        effort = o.optStringOrNull("effort"),
        contextPercent = o.optLongOrNull("context_percent")?.toInt(),
        contextWindow = o.optLongOrNull("context_window"),
        contextTokens = o.optLongOrNull("context_tokens"),
        costUsd = if (o.has("cost_usd") && !o.isNull("cost_usd")) o.optDouble("cost_usd") else null,
        linesAdded = o.optLongOrNull("lines_added")?.toInt(),
        linesRemoved = o.optLongOrNull("lines_removed")?.toInt(),
        thinking = if (o.has("thinking") && !o.isNull("thinking")) o.optBoolean("thinking") else null,
        fastMode = if (o.has("fast_mode") && !o.isNull("fast_mode")) o.optBoolean("fast_mode") else null,
        cacheWarm = if (o.has("cache_warm") && !o.isNull("cache_warm")) o.optBoolean("cache_warm") else null,
        cacheExpiresAt = o.optLongOrNull("cache_expires_at"),
        limits = (o.optJSONArray("limits") ?: JSONArray()).let { a ->
            (0 until a.length()).mapNotNull { i ->
                val l = a.optJSONObject(i) ?: return@mapNotNull null
                AgentStatus.Limit(l.optString("label"), l.optInt("used_percent"), l.optLongOrNull("resets_at"))
            }
        },
        version = o.optStringOrNull("version"),
        lastAt = o.optLongOrNull("last_at"),
        turn = o.optJSONObject("turn")?.let(::turn),
    )

    /** A turn's numbers, `previous_turn` on a person's message or `turn` on
     * the status line. What is absent, or not a count, reads as 0, as in the
     * TUI's `Turn::parse`, so a host one release behind shows less. */
    fun turn(o: JSONObject): TurnStats {
        fun n(k: String): Long = if (o.isNull(k)) 0L else o.optLong(k, 0L).coerceAtLeast(0L)
        return TurnStats(
            requests = n("requests"),
            input = n("input"),
            cacheRead = n("cache_read"),
            cacheWrite = n("cache_write"),
            cacheLost = n("cache_lost"),
            output = n("output"),
            thinking = n("thinking"),
            timedOutput = n("timed_output"),
            modelMs = n("model_ms"),
            tools = n("tools"),
            toolsFailed = n("tools_failed"),
            files = n("files"),
            added = n("added"),
            removed = n("removed"),
            interrupted = o.optBoolean("interrupted"),
            costUsd = if (o.isNull("cost_usd")) null else o.optDouble("cost_usd").takeIf { !it.isNaN() && it >= 0.0 },
            replyModel = o.optStringOrNull("reply_model"),
        )
    }

    private val PANE = Regex("^%\\d+$")
    private val ID = Regex("^[A-Za-z0-9_-]{1,128}$")
    private val KEY = Regex("^(Enter|Escape|Up|Down|Left|Right|Tab|[1-8])$")
    private val FINGERPRINT = Regex("^[0-9a-f]{16}$")
    private val ROW = Regex("^([1-9][0-9]?|submit)$")
    private val CONDITION = Regex("^(approval:[0-9a-f]{16}|panel(:[0-9a-f]{16})?|working)$")

    /** Single-quoted for sh. */
    private fun shell(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Single-quoted for tmux's command parser. */
    private fun tmuxQuote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun JSONObject.optStringOrNull(k: String): String? = if (has(k) && !isNull(k)) optString(k).ifEmpty { null } else null

    private fun JSONObject.optLongOrNull(k: String): Long? = if (has(k) && !isNull(k)) optLong(k) else null

    private fun JSONObject.optBooleanOrNull(k: String): Boolean? = if (has(k) && !isNull(k)) optBoolean(k) else null
}
