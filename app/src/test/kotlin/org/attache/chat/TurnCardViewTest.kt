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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The turn card as drawn: collapsed, opened by a tap, warning, running. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TurnCardViewTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    private val now = System.currentTimeMillis() / 1000

    private val finished = TurnFooter(
        key = "turn:a",
        startAt = now - 600,
        endAt = now - 418,
        turn = TurnStats(requests = 14, input = 1_600_000, cacheRead = 1_520_000, output = 13_000, costUsd = 1.19, replyModel = "claude-opus-5-5"),
        running = false,
        copy = "The 3D ring now has spin-in.",
    )
    private val lost = TurnFooter(
        key = "turn:b",
        startAt = now - 400,
        endAt = now - 123,
        turn = TurnStats(
            requests = 14, input = 6_400_000, cacheRead = 5_440_000, output = 13_000, cacheLost = 1, tools = 23, files = 3,
            added = 188, removed = 38, replyModel = "gemini-4-hydrogen-high",
        ),
        running = false,
        copy = "Switched to the narrator voice.",
    )
    private val running = TurnFooter(
        key = "turn:c",
        startAt = now - 62,
        endAt = null,
        turn = TurnStats(requests = 4),
        running = true,
        copy = "",
    )

    private fun render(dark: Boolean = false) {
        composeTestRule.setContent {
            MaterialTheme(colorScheme = if (dark) ChatThemeChoice.TOKYO_NIGHT.palette!!.scheme() else lightColorScheme()) {
                Column(
                    Modifier
                        .background(MaterialTheme.colorScheme.background)
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TurnFooterRow(finished)
                    TurnFooterRow(lost)
                    TurnFooterRow(running)
                }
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
    fun collapsedCardsShowOneLineAndATapOpensTheNumbers() {
        render()
        composeTestRule.onNodeWithText("opus-5-5", substring = true).assertExists()
        composeTestRule.onNodeWithText("cache lost").assertExists()
        // Copy on the two finished turns, none on the running one.
        composeTestRule.onAllNodesWithText("Copy").assertCountEquals(2)
        composeTestRule.onNodeWithText(" working 1m0", substring = true).assertExists()
        composeTestRule.onAllNodesWithText("ended").assertCountEquals(0)
        shot("turn-cards-collapsed")

        composeTestRule.onNodeWithText("hydrogen-high", substring = true).performClick()
        composeTestRule.onNodeWithText("cache lost on").assertExists()
        composeTestRule.onNodeWithText("gemini-4-hydrogen-high").assertExists()
        composeTestRule.onNodeWithText("3 · +188 −38").assertExists()
        composeTestRule.onAllNodesWithText("ended").assertCountEquals(1)
        shot("turn-cards-open")

        composeTestRule.onNodeWithText("hydrogen-high", substring = true).performClick()
        composeTestRule.onAllNodesWithText("ended").assertCountEquals(0)
    }

    @Test
    fun aDarkThemeKeepsTheWarningReadable() {
        render(dark = true)
        composeTestRule.onNodeWithText("hydrogen-high", substring = true).performClick()
        composeTestRule.onNodeWithText("cache lost on").assertExists()
        shot("turn-cards-dark-open")
    }
}
