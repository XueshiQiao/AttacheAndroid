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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The conversations the agent can go back to; a tap goes to one. Open while
 * [sheetState] is not null. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResumeSheet(sheetState: ResumeSheetState?, onPick: (SavedConversation) -> Unit, onDismiss: () -> Unit) {
    // Kept as it last was while it slides away: a sheet that is only taken
    // out is gone from one frame to the next.
    var shownState by remember { mutableStateOf(sheetState) }
    if (sheetState != null) shownState = sheetState
    // Whole at once: half open, the list was a few rows under the search.
    val slideState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    LaunchedEffect(sheetState == null) {
        if (sheetState == null && shownState != null) {
            slideState.hide()
            shownState = null
        }
    }
    shownState?.let { lastState ->
        ModalBottomSheet(onDismissRequest = onDismiss, sheetState = slideState) {
            ResumeList(
                sheetState = lastState,
                nowSeconds = System.currentTimeMillis() / 1000,
                onPick = { savedConversation -> if (sheetState != null) onPick(savedConversation) },
            )
        }
    }
}

@Composable
internal fun ResumeList(sheetState: ResumeSheetState, nowSeconds: Long, onPick: (SavedConversation) -> Unit, modifier: Modifier = Modifier) {
    var searchText by rememberSaveable { mutableStateOf("") }
    val isResuming = sheetState.resumingId != null
    // One height throughout, and the search and the note always there: sized
    // by what is in it, the sheet jumped when the list arrived and as a search
    // shortened it, and the rows moved under the finger that had tapped one.
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight(SHEET_HEIGHT)
            .padding(bottom = 12.dp),
    ) {
        Text("Resume a conversation", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 20.dp))
        val savedRows = sheetState.savedRows
        OutlinedTextField(
            value = searchText,
            onValueChange = { searchText = it },
            enabled = !isResuming && !savedRows.isNullOrEmpty(),
            singleLine = true,
            placeholder = { Text("Search titles and branches") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .testTag("resumeSearch"),
        )
        val foundRows = SavedConversations.findRows(savedRows.orEmpty(), searchText)
        when {
            isResuming -> ResumeNote("Waiting for the agent to open it…")
            sheetState.noteText != null -> ResumeNote(sheetState.noteText, isProblem = true)
            savedRows == null -> ResumeNote("Looking for earlier conversations…", isBusy = true)
            savedRows.isEmpty() -> ResumeNote("No earlier conversation in this folder")
            foundRows.isEmpty() -> ResumeNote("No conversation has these words")
            else -> ResumeNote(if (foundRows.size == 1) "1 conversation" else "${foundRows.size} conversations")
        }
        LazyColumn(Modifier.weight(1f)) {
            items(foundRows, key = { it.conversationId }) { savedRow ->
                SavedRow(
                    savedRow = savedRow,
                    aboutText = SavedConversations.aboutText(savedRow, nowSeconds),
                    isOpening = savedRow.conversationId == sheetState.resumingId,
                    canPick = !isResuming,
                    onPick = { onPick(savedRow) },
                )
            }
        }
    }
}

@Composable
private fun ResumeNote(noteText: String, isProblem: Boolean = false, isBusy: Boolean = false) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
    ) {
        if (isBusy) CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
        Text(
            noteText,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SavedRow(savedRow: SavedConversation, aboutText: String, isOpening: Boolean, canPick: Boolean, onPick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = canPick, onClick = onPick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(savedRow.titleText, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                aboutText,
                style = MaterialTheme.typography.bodySmall,
                color = if (savedRow.isHere || savedRow.openPane != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isOpening) {
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                modifier = Modifier
                    .padding(start = 12.dp)
                    .size(20.dp),
            )
        }
    }
}

/** Of the screen: enough rows to choose from, and the page still behind it. */
private const val SHEET_HEIGHT = 0.7f
