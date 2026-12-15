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

import android.annotation.SuppressLint
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The agent list with a window split between two agents: folded, unfolded
 * by a tap, and unfolded because the page being read is one of them. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w320dp-h720dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentPanelViewTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val now = System.currentTimeMillis() / 1000

    private fun agent(pane: String, window: String, phase: AgentPhase, title: String, kind: String = "claude", path: String = "/src/app", ago: Long = 120) = AgentPane(
        paneId = pane,
        sessionName = "main",
        windowId = window,
        windowName = path.substringAfterLast('/'),
        path = path,
        kind = kind,
        phase = phase,
        sinceEpochSec = now - ago,
        title = title,
    )

    private val agents = listOf(
        agent("%3", "@1", AgentPhase.NEEDS_YOU, "Login times out", path = "/src/Attache"),
        agent("%5", "@1", AgentPhase.WORKING, "Write the tests", path = "/src/Attache", ago = 60),
        agent("%8", "@2", AgentPhase.WORKING, "Drawer cards", path = "/src/AttacheAndroid", ago = 240),
        agent("%9", "@2", AgentPhase.WORKING, "Run the unit tests", kind = "codex", path = "/src/AttacheAndroid", ago = 360),
        agent("%11", "@4", AgentPhase.WORKING, "Migration script", path = "/src/infra", ago = 540),
        agent("%12", "@5", AgentPhase.DONE, "Update the zsh config", kind = "codex", path = "/src/dotfiles", ago = 720),
        agent("%14", "@6", AgentPhase.IDLE, "Weekly notes", path = "/src/blog", ago = 10_800),
        agent("%15", "@7", AgentPhase.IDLE, "Antigravity", kind = "agy", path = "/src/infra2", ago = 90_000),
    )

    private val tags = TagState(
        tags = listOf(WindowTag("f", "Follow up", "orange")),
        windowTags = mapOf("@1" to listOf("f")),
    )

    private fun render(current: String?, dark: Boolean = false) {
        composeTestRule.setContent {
            MaterialTheme(colorScheme = if (dark) ChatThemeChoice.TOKYO_NIGHT.palette!!.scheme() else lightColorScheme()) {
                AgentPanel(
                    agents = agents,
                    tags = tags,
                    usage = emptyMap(),
                    usageDesktop = null,
                    onOpen = {},
                    onRename = {},
                    onClose = {},
                    onTags = {},
                    current = current,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surfaceContainerLow),
                )
            }
        }
    }

    // Robolectric runs this at API 34 (@Config above); minSdk does not apply.
    @SuppressLint("NewApi")
    private fun shot(name: String) {
        val dir = System.getenv("ATTACHE_SHOTS_DIR") ?: return
        val bitmap = composeTestRule.onRoot().captureToImage().asAndroidBitmap()
        File(dir).mkdirs()
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun aFoldedWindowShowsItsMostUrgentAgentAndATapShowsTheRest() {
        render(current = "%15")
        composeTestRule.onNodeWithTag("agentRow-%3").assertExists()
        composeTestRule.onNodeWithTag("agentRow-%5").assertDoesNotExist()
        shot("drawer-folded")
        composeTestRule.onNodeWithText("Attache").performClick()
        composeTestRule.onNodeWithTag("agentRow-%5").assertExists()
        shot("drawer-unfolded")
    }

    @Test
    fun theWindowOfThePageBeingReadIsUnfolded() {
        render(current = "%5")
        composeTestRule.onNodeWithTag("agentRow-%3").assertExists()
        composeTestRule.onNodeWithTag("agentRow-%5").assertExists()
        // The other split window stays folded.
        composeTestRule.onNodeWithTag("agentRow-%9").assertDoesNotExist()
        shot("drawer-current")
    }

    @Test
    fun darkScheme() {
        render(current = "%5", dark = true)
        shot("drawer-dark")
    }
}
