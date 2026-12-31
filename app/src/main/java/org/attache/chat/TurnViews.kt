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

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import org.connectbot.R

private fun epochNow(): Long = System.currentTimeMillis() / 1000

/**
 * Epoch seconds, moved on once a second while [ticking] and the screen is
 * started: a running turn's clock. Nothing else runs on the tick — it only
 * redraws this line.
 */
@Composable
private fun rememberEpochNow(ticking: Boolean): Long {
    var now by remember { mutableLongStateOf(epochNow()) }
    if (ticking) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val ms = System.currentTimeMillis()
                    now = ms / 1000
                    delay(1000 - ms % 1000)
                }
            }
        }
    }
    return now
}

/**
 * The card under one of the agent's turns (the owner's design C,
 * `docs/android-turn-card-compact.html` in the desktop repository). Collapsed
 * it is one line — the model, how long the turn took, what it cost, how much
 * was cached — with Copy and a chevron; tapped, it opens a grid of every
 * number the turn has. A turn whose requests found the prompt cache gone is
 * drawn with an orange border and ground and a solid "cache lost" badge.
 */
@Composable
internal fun TurnFooterRow(footer: TurnFooter, modifier: Modifier = Modifier, onFork: ((ForkPlace) -> Unit)? = null) {
    val resources = LocalResources.current
    val words = remember(resources) { TurnWords(resources) }
    val now = rememberEpochNow(ticking = footer.running)
    val card = TurnLines.card(footer, now, words)
    var open by rememberSaveable(footer.key) { mutableStateOf(false) }
    // A running turn's words are not all there yet: no Copy until it ends.
    val showCopy = footer.copy.isNotEmpty() && !footer.running
    val canOpen = card.cells.isNotEmpty()
    if (card.model == null && card.lead == null && card.rest.isEmpty() && !showCopy && !canOpen) return

    val scheme = MaterialTheme.colorScheme
    val warn = chatWarn()
    val dark = chatIsDark()
    val ink = scheme.onSurface
    val dim = scheme.onSurfaceVariant
    val accent = scheme.primary
    val rule = scheme.outlineVariant
    val shape = RoundedCornerShape(10.dp)
    val ground = when {
        !card.warn -> scheme.surfaceContainer
        dark -> warn.copy(alpha = 0.14f).compositeOver(scheme.background)
        else -> Color(0xFFFFF3E6)
    }
    val head = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp)
    val context = LocalContext.current
    val copied = stringResource(R.string.chat_turn_copied)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ground)
            .border(if (card.warn) 1.5.dp else 1.dp, if (card.warn) warn else rule, shape)
            .clickable(
                enabled = canOpen,
                onClickLabel = stringResource(R.string.chat_turn_toggle_details),
                onClick = { open = !open },
            )
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FlowRow(
                verticalArrangement = Arrangement.Center,
                itemVerticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                val tone = if (card.running) accent else dim
                card.modelColor?.let { c ->
                    Box(
                        Modifier
                            .padding(end = 5.dp)
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(Color(c)),
                    )
                }
                val first = buildAnnotatedString {
                    card.model?.let { withStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold)) { append(it) } }
                    card.lead?.let {
                        if (length > 0) withStyle(SpanStyle(color = dim)) { append(TurnCard.SEPARATOR) }
                        val style = if (card.running) SpanStyle(color = accent, fontWeight = FontWeight.SemiBold) else SpanStyle(color = dim)
                        withStyle(style) { append(it) }
                    }
                }
                if (first.isNotEmpty()) Text(first, style = head)
                card.lostPill?.let {
                    Text(
                        it,
                        style = head.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Bold),
                        color = Color.White,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(warn)
                            .padding(horizontal = 5.dp),
                    )
                }
                card.rest.forEachIndexed { k, item ->
                    val sep = if (k == 0 && first.isEmpty() && card.lostPill == null) "" else TurnCard.SEPARATOR
                    Text(sep + item, style = head, color = tone)
                }
            }
            if (showCopy) {
                Text(
                    stringResource(R.string.chat_turn_copy),
                    style = head,
                    color = accent,
                    modifier = Modifier
                        .clickable {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("turn", footer.copy))
                            // Android 13 and later say so themselves.
                            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                            }
                        }
                        .padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                )
            }
            // Nor is a turn still going one to fork from.
            if (onFork != null && !footer.running) ForkAction(head, onPlace = onFork)
            if (canOpen) {
                Text(if (open) "▴" else "▾", style = head, color = dim.copy(alpha = 0.6f), modifier = Modifier.padding(start = 6.dp))
            }
        }
        if (open && canOpen) {
            Canvas(
                Modifier
                    .padding(top = 6.dp)
                    .fillMaxWidth()
                    .height(1.dp),
            ) {
                drawLine(
                    color = rule,
                    start = Offset(0f, size.height / 2),
                    end = Offset(size.width, size.height / 2),
                    strokeWidth = size.height,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                )
            }
            // Three to a row, as many rows as there are numbers.
            Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                card.cells.chunked(GRID_COLUMNS).forEach { cells ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (cell in cells) TurnCellView(cell, warn, Modifier.weight(1f))
                        repeat(GRID_COLUMNS - cells.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

private const val GRID_COLUMNS = 3

@Composable
private fun TurnCellView(cell: TurnCell, warn: Color, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            cell.label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp, lineHeight = 11.sp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            cell.value,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontSize = if (cell.small) 11.sp else 13.sp,
                lineHeight = if (cell.small) 13.sp else 15.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = if (cell.warn) warn else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * The caption under one of the person's messages: `#12 · 22:27`, the amber
 * note that the prompt cache had lapsed, and [extra] (such as "Sent while it
 * was working") after them. Null when there is nothing to say.
 */
@Composable
internal fun messageCaption(row: ChatItem.UserText, extra: String?): AnnotatedString? {
    val resources = LocalResources.current
    val words = remember(resources) { TurnWords(resources) }
    val now = remember(row.key) { epochNow() }
    val (plain, expired) = remember(row, words, now) { TurnLines.caption(row, now, words) }
    val amber = chatAmber()
    if (plain.isEmpty() && expired == null && extra == null) return null
    return buildAnnotatedString {
        append(plain)
        if (expired != null) {
            if (length > 0) append(TurnCard.SEPARATOR)
            withStyle(SpanStyle(color = amber)) { append(expired) }
        }
        if (extra != null) {
            if (length > 0) append(TurnCard.SEPARATOR)
            append(extra)
        }
    }
}
