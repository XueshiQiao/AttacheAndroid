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

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateValue
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.attache.tmux.AGENT_SLASH_COMMANDS
import org.attache.tmux.AttacheFileInboxDialog
import org.attache.tmux.AttacheFileStorage
import org.attache.tmux.FileDownloadProgress
import org.attache.tmux.MAX_ATTACHED_IMAGES
import org.attache.tmux.PendingImageAttachment
import org.connectbot.R
import org.connectbot.ui.LocalTerminalManager
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentChatScreen(
    onNavigateBack: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenAgent: (AgentPane) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: AgentChatViewModel = hiltViewModel(),
) {
    val terminalManager = LocalTerminalManager.current
    LaunchedEffect(terminalManager) {
        terminalManager?.let { viewModel.setTerminalManager(it) }
    }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    // "Open chat" ends the frame after the conversation (or why there is
    // none) is on screen.
    val shownSomething = state.items.isNotEmpty() || state.transcript != TranscriptStatus.LOADING
    LaunchedEffect(shownSomething) {
        if (shownSomething) {
            androidx.compose.runtime.withFrameNanos { }
            org.attache.link.Timing.mark(viewModel.timingKey, "conversation drawn")
            org.attache.link.Timing.end(viewModel.timingKey, if (state.items.isNotEmpty()) "done" else "shown: ${state.transcript}")
        }
    }
    var showAppearance by remember { mutableStateOf(false) }
    var showStatus by remember { mutableStateOf(false) }
    if (showStatus) {
        state.status?.let { st -> StatusSheet(st, agent = state.agent, onDismiss = { showStatus = false }) } ?: run { showStatus = false }
    }
    if (showAppearance) ChatAppearanceDialog(onDismiss = { showAppearance = false })
    ResumeSheet(
        sheetState = state.resumeSheet,
        onPick = { savedConversation ->
            val otherPane = savedConversation.openPane
            when {
                savedConversation.isHere -> viewModel.closeConversations()

                // Two agents on one conversation do not see each other's
                // work, so the page goes to the one that has it.
                otherPane != null -> {
                    viewModel.closeConversations()
                    onOpenAgent(state.allAgents.firstOrNull { it.paneId == otherPane } ?: newWindowPane(otherPane, savedConversation.openWindow))
                }

                else -> viewModel.resumeConversation(savedConversation)
            }
        },
        onDismiss = viewModel::closeConversations,
    )
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.notice) {
        state.notice?.let {
            snackbar.showSnackbar(it)
            viewModel.clearNotice()
        }
    }
    val openTerminal = { viewModel.openInTerminal(onOpenTerminal) }
    // Only Claude's conversations, so far. The copy's page waits there for it
    // to start, as after a new window.
    val forkTo: ((ForkCut, ForkPlace) -> Unit)? = if (state.agent?.kind == "claude" && !state.agentExited) {
        { forkCut, forkPlace -> viewModel.fork(forkCut, forkPlace) { made -> onOpenAgent(newWindowPane(made.paneId, made.windowId)) } }
    } else {
        null
    }
    val originalClosed = stringResource(R.string.chat_fork_original_closed)
    val follow = remember { FollowState() }
    val context = LocalContext.current
    // Photos and videos from the system photo picker (the gallery, a tap
    // away); anything else from the system file chooser.
    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACHED_IMAGES)) { uris ->
        viewModel.attachFiles(context, uris)
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        viewModel.attachFiles(context, uris)
    }
    val pickFiles = {
        try {
            filePicker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            viewModel.reportNotice("No file picker found")
        }
    }

    // The file inbox is the terminal mode's own dialog, on the same channel:
    // received files, the host's recent files and folders, and downloads.
    var showFiles by remember { mutableStateOf(false) }
    val tmux by viewModel.tmuxControl.collectAsStateWithLifecycle()
    var newWindowSheet by remember { mutableStateOf(false) }
    var download by remember { mutableStateOf<FileDownloadProgress?>(null) }
    LaunchedEffect(tmux) {
        val control = tmux ?: return@LaunchedEffect
        launch { control.activeDownload.collect { download = it } }
        launch {
            control.completedDownloads.collect { file ->
                val result = snackbar.showSnackbar("Saved ${file.name}", actionLabel = "Open", duration = SnackbarDuration.Long)
                if (result == SnackbarResult.ActionPerformed) {
                    AttacheFileStorage.openFileExternally(context, file) { viewModel.reportNotice(it) }
                }
            }
        }
    }
    org.attache.tmux.PushOfferDialog(tmux)
    if (showFiles) {
        AttacheFileInboxDialog(
            control = tmux,
            activeDownload = download,
            onStartDownload = { path -> tmux?.enqueueDownload(path, "files sheet, chat") },
            onCancelDownload = {
                tmux?.cancelActiveDownload()
                download = null
            },
            onDismiss = { showFiles = false },
            onShowMessage = viewModel::reportNotice,
            onSendFile = {
                showFiles = false
                pickFiles()
            },
        )
    }

    // The other agents, a swipe from the left edge or a tap on the title
    // away, as the terminal mode's sidebar is: switching should not mean
    // going back to the list first.
    // Only a page in front of the person counts as seeing what the agent did.
    val appContext = context.applicationContext
    LifecycleResumeEffect(viewModel) {
        viewModel.setOnScreen(true)
        AgentNotifications.setOnScreen(appContext, viewModel.hostId, viewModel.paneId, true)
        onPauseOrDispose {
            viewModel.setOnScreen(false)
            AgentNotifications.setOnScreen(appContext, viewModel.hostId, viewModel.paneId, false)
        }
    }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val drawerScope = rememberCoroutineScope()
    LaunchedEffect(drawer.targetValue) {
        if (drawer.targetValue == DrawerValue.Open) viewModel.refreshAllAgents()
        viewModel.setDrawerOpen(drawer.targetValue == DrawerValue.Open)
    }
    val usage by viewModel.usage.usage.collectAsStateWithLifecycle()
    val usageDesktop by viewModel.usage.desktop.collectAsStateWithLifecycle()
    val tagState by viewModel.tags.state.collectAsStateWithLifecycle()
    var tagging by remember { mutableStateOf<AgentPane?>(null) }
    AgentTagDialogs(
        agent = tagging,
        state = tagState,
        tags = viewModel.tags,
        onFailed = { drawerScope.launch { snackbar.showSnackbar(it) } },
        onDismiss = { tagging = null },
    )
    val visits by RecentAgents.visits.collectAsStateWithLifecycle()
    val recents = remember(visits, state.allAgents) {
        RecentAgents.offer(visits[viewModel.hostId].orEmpty(), state.allAgents, current = viewModel.paneId)
    }
    val switchTo = { agent: AgentPane ->
        drawerScope.launch { drawer.close() }
        if (agent.paneId != viewModel.paneId) onOpenAgent(agent)
    }
    val haptics = LocalHapticFeedback.current
    // The title's long press renames this page's agent; the switcher's
    // long-press menu renames or closes any agent in it.
    var renaming by remember { mutableStateOf<AgentPane?>(null) }
    renaming?.let { renamed ->
        RenameAgentDialog(
            agent = renamed,
            onSave = { name ->
                renaming = null
                viewModel.rename(renamed, name) { ok ->
                    if (!ok) drawerScope.launch { snackbar.showSnackbar("Could not rename: the host did not answer") }
                }
            },
            onDismiss = { renaming = null },
        )
    }
    var closing by remember { mutableStateOf<AgentPane?>(null) }
    closing?.let { target ->
        CloseAgentDialog(
            agent = target,
            onConfirm = {
                closing = null
                viewModel.close(target) { ok ->
                    when {
                        !ok -> drawerScope.launch { snackbar.showSnackbar("Could not close: the host did not answer") }

                        // This page's own agent is gone: show another one, and
                        // go back to the list only when none is left.
                        target.paneId == viewModel.paneId -> {
                            val next = RecentAgents.afterClosing(
                                RecentAgents.visits.value[viewModel.hostId].orEmpty(),
                                state.allAgents,
                                closed = target.paneId,
                            )
                            if (next != null) onOpenAgent(next) else onNavigateBack()
                        }
                    }
                }
            },
            onDismiss = { closing = null },
        )
    }
    // The "+" over the agent list: an empty window or a saved project, in
    // a sheet as wide as the screen. The drawer has closed by then.
    tmux?.takeIf { newWindowSheet }?.let { control ->
        org.attache.tmux.NewWindowSheet(
            control = control,
            onDismiss = { newWindowSheet = false },
            // On to the new window at once: its chat page when it runs a
            // command, which waits there for the agent; the terminal
            // (already on it) when it is an empty one.
            onMade = { made ->
                newWindowSheet = false
                val pane = made.pane
                if (pane != null) onOpenAgent(newWindowPane(pane, made.window)) else onOpenTerminal()
            },
        )
    }
    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet(modifier = Modifier.widthIn(max = 320.dp)) {
                // The host page's list, with the agent on screen marked; the
                // usage card sits under it, as the desktop's sits under its
                // rail, and keeps the bottom inset itself.
                AgentPanel(
                    agents = state.allAgents,
                    tags = tagState,
                    usage = usage,
                    usageDesktop = usageDesktop,
                    current = viewModel.paneId,
                    onOpen = switchTo,
                    onRename = { renaming = it },
                    onClose = { closing = it },
                    onTags = { tagging = it },
                    header = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Agents",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 8.dp, top = 8.dp, bottom = 8.dp),
                            )
                            // A new window: empty, or one of the saved projects.
                            tmux?.let {
                                IconButton(
                                    onClick = {
                                        drawerScope.launch { drawer.close() }
                                        newWindowSheet = true
                                    },
                                    modifier = Modifier.testTag("agentDrawerNewWindow"),
                                ) {
                                    Icon(Icons.Filled.Add, contentDescription = "New window", tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        },
    ) {
        Scaffold(
            modifier = modifier,
            // The bottom is kept clear by hand (bottomSafeInset), which also
            // covers the systems whose navigation bar inset reads zero.
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                // A tap switches agents; a long press renames
                                // this one's pane.
                                modifier = Modifier.combinedClickable(
                                    onClick = { drawerScope.launch { drawer.open() } },
                                    onLongClick = if (state.agent != null) {
                                        {
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            renaming = state.agent
                                        }
                                    } else {
                                        null
                                    },
                                ),
                            ) {
                                Text(
                                    state.agent?.title ?: if (state.starting) "New window" else "Agent",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Icon(Icons.Filled.ArrowDropDown, contentDescription = "Other agents")
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.clickable(enabled = state.status != null) { showStatus = true },
                            ) {
                                state.agent?.let {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .background(phaseColor(it.phase), CircleShape),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                val status = state.status
                                if (status != null) {
                                    StatusLine(status)
                                } else {
                                    Text(
                                        subtitle(state),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onNavigateBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        IconButton(onClick = { showAppearance = true }) {
                            Icon(Icons.Outlined.Palette, contentDescription = "Appearance")
                        }
                        state.agent?.takeIf { it.kind.isNotEmpty() }?.let { agent ->
                            SplitButton(
                                agentLabel = WindowName.label(agent.kind),
                                onFork = forkTo?.let { fork -> { forkPlace -> fork(ForkCut.AllTurns, forkPlace) } },
                                onSplit = { down, shell ->
                                    viewModel.split(down, shell) { made ->
                                        val pane = made.pane
                                        when {
                                            made.why != null -> viewModel.reportNotice("Could not split: ${made.why}")

                                            // The new agent's page, which waits there
                                            // for it to start, as after a new window.
                                            !shell && pane != null -> onOpenAgent(newWindowPane(pane, made.window))

                                            // A shell has no page: the terminal, on the
                                            // pane tmux just made active.
                                            else -> viewModel.openWindowInTerminal(selectAgentPane = false, onOpenTerminal)
                                        }
                                    }
                                },
                            )
                        }
                        IconButton(onClick = openTerminal) {
                            Icon(Icons.Filled.Terminal, contentDescription = "Open terminal")
                        }
                    },
                )
            },
        ) { padding ->
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(top = padding.calculateTopPadding())
                    .padding(bottom = bottomSafeInset()),
            ) {
                // Said above the conversation, which stays readable: a
                // dropped connection used to look exactly like a quiet one.
                // Only once it has lasted: every page opens with its link
                // saying CONNECTING until it has looked at the host's
                // connection, a frame or two later, so the red bar flashed
                // during the page's entry animation on a connection that was
                // up all along (caught on the owner's screen recording,
                // 2026-11-08); and a link that is down on returning to the
                // page is usually back within the delay. A lost link is said
                // at once.
                val down = state.connection == ChatConnection.CONNECTING || state.connection == ChatConnection.DISCONNECTED
                var downShown by remember { mutableStateOf(false) }
                LaunchedEffect(down) {
                    downShown = false
                    if (down) {
                        delay(CONNECTING_BANNER_DELAY_MS)
                        downShown = true
                    }
                }
                // A window split into panes with an agent in more than one:
                // one page at a time on the phone (the owner, 2026-12-12),
                // and this strip goes between them.
                val agent = state.agent
                val siblings = agent?.let { a ->
                    state.allAgents.filter { it.windowId == a.windowId && a.windowId.isNotEmpty() }
                        .sortedBy { it.paneId.removePrefix("%").toIntOrNull() ?: Int.MAX_VALUE }
                }.orEmpty()
                if (agent != null && siblings.size > 1) {
                    PaneStrip(siblings, shown = agent.paneId, onOpen = onOpenAgent)
                }
                if (down && (state.linkLost || downShown)) {
                    LinkBanner(
                        connecting = state.connection == ChatConnection.CONNECTING,
                        lost = state.linkLost,
                        onReconnect = viewModel::reconnect,
                    )
                }
                Box(Modifier.weight(1f)) {
                    when {
                        state.connection == ChatConnection.NEEDS_TERMINAL -> Centered(
                            "The connection is asking for a password or a host key.",
                            action = "Answer in terminal" to openTerminal,
                        )

                        state.paneGone -> Centered("This pane has been closed.")

                        state.starting -> Centered("Starting in the new window…", progress = true)

                        state.mirror != null -> ScreenMirror(state.mirror.orEmpty(), onOpenTerminal = openTerminal)

                        state.transcript == TranscriptStatus.MISSING && state.items.isEmpty() -> Centered(
                            "This agent's conversation could not be found.",
                            action = "Open terminal" to openTerminal,
                        )

                        state.transcript == TranscriptStatus.LOADING && state.items.isEmpty() -> Centered("Loading…", progress = true)

                        state.items.isEmpty() && state.pending.isEmpty() -> Centered(stringResource(R.string.chat_nothing_said))

                        // The files a reply names are on this host, and a
                        // relative one is under this agent's folder.
                        else -> CompositionLocalProvider(
                            LocalChatMedia provides ChatMediaSource(tmux, viewModel.hostId.toString(), state.agent?.path.orEmpty()),
                        ) {
                            Conversation(
                                state,
                                follow,
                                onLoadEarlier = viewModel::loadEarlier,
                                onPutBack = viewModel::putBack,
                                onFork = forkTo,
                                onOpenOriginal = { original -> if (original != null) onOpenAgent(original) else viewModel.reportNotice(originalClosed) },
                            )
                        }
                    }
                }
                if (state.agentExited && !state.paneGone) {
                    Text(
                        "The agent is no longer running in this pane.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                if (state.agent?.phase == AgentPhase.WORKING && !state.agentExited) {
                    WorkingBar(state.activity, sinceEpochSec = state.agent?.sinceEpochSec, plan = state.plan)
                }
                state.panel?.let { panel ->
                    PanelDock(panel, onKey = viewModel::panelKey)
                }
                val prompt = state.prompt
                if (prompt != null) {
                    PromptDock(prompt, onAnswer = viewModel::answer)
                } else if (state.agent?.phase == AgentPhase.NEEDS_YOU) {
                    val question = state.question
                    if (question != null) {
                        QuestionDock(
                            question,
                            onChoose = viewModel::choose,
                            onSubmitChoices = viewModel::submitChoices,
                            onOpenTerminal = openTerminal,
                        )
                    } else {
                        UnreadablePromptDock(onOpenTerminal = openTerminal)
                    }
                }
                Composer(
                    enabled = state.connection == ChatConnection.READY && !state.linkLost && !state.paneGone && !state.agentExited &&
                        !state.starting &&
                        state.agent?.phase != AgentPhase.NEEDS_YOU && prompt == null && state.panel == null,
                    agentName = state.agent?.kind?.replaceFirstChar { it.uppercase() } ?: "the agent",
                    images = state.images,
                    onPickImages = {
                        try {
                            mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                        } catch (_: ActivityNotFoundException) {
                            viewModel.reportNotice("No photo picker found")
                        }
                    },
                    onPickFiles = pickFiles,
                    onRemoveImage = viewModel::removeImage,
                    onOpenFiles = { showFiles = true },
                    recents = recents,
                    onPickRecent = switchTo,
                    working = state.agent?.phase == AgentPhase.WORKING && !state.agentExited && state.panel == null,
                    onStop = viewModel::stop,
                    suggestion = state.suggestion,
                    text = viewModel.draft,
                    onTextChange = viewModel::editDraft,
                    sending = viewModel.sending,
                    onOpenConversations = if (viewModel.canResume()) viewModel::openConversations else null,
                    onSend = {
                        // What the person just sent is always brought into view,
                        // wherever they had scrolled to.
                        follow.stick = true
                        viewModel.send()
                    },
                )
            }
        }
    }
}

private fun subtitle(state: AgentChatUiState): String {
    val agent = state.agent ?: return "Chat · experimental"
    val phase = when (agent.phase) {
        AgentPhase.NEEDS_YOU -> "needs you"
        AgentPhase.WORKING -> "working"
        AgentPhase.DONE -> "done"
        AgentPhase.IDLE -> "idle"
    }
    return listOf(agent.kind.ifEmpty { "agent" }, agent.sessionName, agent.windowName, phase).joinToString(" · ")
}

@Composable
internal fun Conversation(
    state: AgentChatUiState,
    follow: FollowState,
    onLoadEarlier: () -> Unit,
    onPutBack: (PendingMessage) -> Unit = {},
    onFork: ((ForkCut, ForkPlace) -> Unit)? = null,
    onOpenOriginal: (AgentPane?) -> Unit = {},
) {
    // Newest at the bottom: a reversed layout, so index 0 is the last row.
    val working = state.agent?.phase == AgentPhase.WORKING && !state.agentExited
    val rows = remember(state.items, state.pending, state.earlierNotLoaded, working, state.status?.turn, state.status?.lastAt) {
        buildList<Any> {
            if (state.earlierNotLoaded) add(EarlierMarker)
            // Each turn ends with a line of its numbers, after its last row.
            addAll(TurnFooters.insert(WorkRuns.attach(PendingMessages.interleave(state.items, state.pending), working), working, state.status))
        }.asReversed()
    }
    val listState = rememberLazyListState()
    // Room let out below the last row so a run shut at the bottom of the
    // list can stay where it was tapped (`RowHold`).
    var slackPx by remember { mutableFloatStateOf(0f) }
    // Only when the page is about to move to the newest row anyway: taken in
    // while the person reads further up, it dropped what they were reading.
    LaunchedEffect(rows.size) { if (follow.stick) slackPx = 0f }
    val hold = remember(listState) { RowHold(listState, { slackPx }, { slackPx = it }) }
    val scope = rememberCoroutineScope()

    // Whether to follow new rows is decided when the person's own scroll
    // ends, never by what an insertion did to the position: a lazy list keeps
    // the row that was in view where it is, so a row added below it lands
    // off screen and the list no longer reads as being at the bottom.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) follow.stick = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 80
        }
    }
    // The running turn's line stays the newest row while rows arrive above
    // it, so the newest row that is not a turn's line counts too.
    val newest = rows.firstOrNull()?.let(::rowKey) to rows.firstOrNull { it !is TurnFooter }?.let(::rowKey)
    LaunchedEffect(newest) {
        if (follow.stick && rows.isNotEmpty()) listState.animateScrollToItem(0)
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            reverseLayout = true,
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp + with(LocalDensity.current) { slackPx.toDp() }),
            // Bottom: a short conversation sits by the input box, as in any
            // chat, rather than at the top of an empty screen.
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.Bottom),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(rows, key = ::rowKey) { row ->
                when (row) {
                    is ChatItem.UserText -> UserBubble(
                        row.text,
                        caption = messageCaption(row, if (row.queued) "Sent while it was working" else null),
                        modifier = Modifier.padding(top = TURN_GAP),
                        // One sent into a turn has no whole turn before it.
                        onFork = onFork?.takeIf { !row.queued }?.let { fork -> { forkPlace -> fork(ForkCut.Before(row.key), forkPlace) } },
                    )

                    is TurnFooter -> TurnFooterRow(
                        row,
                        onFork = onFork?.let { fork -> { forkPlace -> fork(ForkCut.Through(row.promptKey), forkPlace) } },
                    )

                    is PendingMessage -> UserBubble(
                        row.text,
                        caption = AnnotatedString(if (row.unconfirmed) "Not confirmed yet — tap to put it back in the box" else "Sending…"),
                        faded = true,
                        onCaption = if (row.unconfirmed) ({ onPutBack(row) }) else null,
                        modifier = Modifier.padding(top = TURN_GAP),
                    )

                    is ToolGroup -> ToolGroupCard(row)

                    is ChatItem.AgentText -> MarkdownText(row.text, Modifier.fillMaxWidth().narrationBar(row.narration))

                    is MarkedText -> MarkedReply(row, hold)

                    is LooseRun -> LooseRunRow(row, hold)

                    is ChatItem.Thinking -> ThinkingRow(row.text)

                    is ChatItem.CommandOutput -> CommandOutputCard(row)

                    is ChatItem.ToolStep -> ToolRow(row)

                    is ChatItem.Note -> NoteRow(row, state.allAgents, onOpenOriginal)

                    EarlierMarker -> EarlierRow(loading = state.loadingEarlier, loadedCount = state.items.size, onLoad = onLoadEarlier)
                }
            }
        }
        // Up and down step from one of the person's own messages to the
        // next, each put at the top of the view so the reply to it reads from
        // its start; down from the last one goes to the bottom and follows.
        // Translucent and flat: they sit over text, and a shadow under a
        // see-through button shows through it as a smudge.
        val jumpColor = FloatingActionButtonDefaults.containerColor.copy(alpha = 0.78f)
        val jumpElevation = FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp)
        if (rows.any(::isPrompt)) {
            SmallFloatingActionButton(
                onClick = {
                    val target = PromptJumps.above(rows, listState.layoutInfo) ?: return@SmallFloatingActionButton
                    follow.stick = false
                    scope.launch { listState.alignTop(target) }
                },
                containerColor = jumpColor,
                elevation = jumpElevation,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    // Above the down button's place even while it is hidden,
                    // so this one never moves under the thumb.
                    .padding(end = 12.dp, bottom = 12.dp + JUMP_BUTTON_SIZE + 8.dp),
            ) {
                Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Previous prompt")
            }
        }
        if (!follow.stick) {
            SmallFloatingActionButton(
                onClick = {
                    val target = PromptJumps.below(rows, listState.layoutInfo)
                    if (target == null) {
                        follow.stick = true
                        scope.launch { listState.animateScrollToItem(0) }
                    } else {
                        scope.launch { listState.alignTop(target) }
                    }
                },
                containerColor = jumpColor,
                elevation = jumpElevation,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp),
            ) {
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Next prompt")
            }
        }
    }
}

private fun isPrompt(row: Any) = row is ChatItem.UserText || row is PendingMessage

/** What happened between turns. Where a copy leaves its original, the
 * original by the name it has now, and a tap goes to it. */
@Composable
private fun NoteRow(note: ChatItem.Note, agents: List<AgentPane>, onOpenOriginal: (AgentPane?) -> Unit) {
    val original = note.conversation?.let { id -> agents.firstOrNull { it.conversation == id } }
    Text(
        if (original != null) stringResource(R.string.chat_forked_from, original.title) else note.text,
        style = MaterialTheme.typography.labelMedium,
        color = if (original != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = note.conversation != null) { onOpenOriginal(original) }
            .padding(vertical = 4.dp),
    )
}

/**
 * Which of the person's messages the up and down buttons go to. The list is
 * reversed, so index 0 is the newest row, and an item's offset is counted
 * from the bottom of the view: its top edge sits at `offset + size`, and the
 * top of the view, inside the padding, at [line].
 */
internal object PromptJumps {
    /** Within this of the top counts as at the top: a scroll lands a pixel
     * or so off, and the same message must not be chosen twice. */
    private const val SLACK_PX = 8

    fun line(info: LazyListLayoutInfo) = info.viewportEndOffset - info.afterContentPadding

    /** The nearest message whose top is above the top of the view. */
    fun above(rows: List<Any>, info: LazyListLayoutInfo): Int? {
        val visible = info.visibleItemsInfo
        val last = visible.lastOrNull()?.index ?: return null
        return rows.indices.firstOrNull { i ->
            isPrompt(rows[i]) && (
                i > last ||
                    visible.firstOrNull { it.index == i }?.let { it.offset + it.size > line(info) + SLACK_PX } == true
                )
        }
    }

    /** The nearest message whose top is below the top of the view; null
     * when there is none, and down goes to the bottom instead. */
    fun below(rows: List<Any>, info: LazyListLayoutInfo): Int? {
        val visible = info.visibleItemsInfo
        val first = visible.firstOrNull()?.index ?: return null
        return rows.indices.lastOrNull { i ->
            isPrompt(rows[i]) && (
                i < first ||
                    visible.firstOrNull { it.index == i }?.let { it.offset + it.size < line(info) - SLACK_PX } == true
                )
        }
    }
}

/** Scrolls the row at [index] to the top of the view: slid when it is on
 * screen, jumped to when it is not, since sliding past screens of text
 * reads as nothing at all. Near the bottom it stops where the list ends. */
private suspend fun LazyListState.alignTop(index: Int) {
    val shown = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
    if (shown != null) {
        animateScrollBy((shown.offset + shown.size - PromptJumps.line(layoutInfo)).toFloat())
        return
    }
    // Lands at the bottom of the view, measured; then lifted to the top.
    scrollToItem(index)
    val landed = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    scrollBy((landed.offset + landed.size - PromptJumps.line(layoutInfo)).toFloat())
}

/** Whether the conversation follows new rows to the bottom. */
@Stable
class FollowState {
    var stick by mutableStateOf(true)
}

private fun rowKey(row: Any): String = when (row) {
    is ChatItem -> row.key

    is PendingMessage -> "pending-${row.id}"

    is ToolGroup -> row.key

    // The line's own key: the same item before and after a run hangs on it.
    is MarkedText -> row.text.key

    is LooseRun -> row.key

    is TurnFooter -> row.key

    else -> "earlier"
}

/** Consecutive tool calls, drawn as one card so what the agent did stands
 * apart from what it said. */
internal data class ToolGroup(val key: String, val steps: List<ChatItem.ToolStep>)

internal object ToolGroups {
    /** Keyed by its first step, so a group that grows keeps its place. */
    fun group(rows: List<Any>): List<Any> {
        val out = ArrayList<Any>(rows.size)
        var run = ArrayList<ChatItem.ToolStep>()
        fun close() {
            if (run.isNotEmpty()) out.add(ToolGroup("group-${run.first().key}", run))
            run = ArrayList()
        }
        for (row in rows) {
            if (row is ChatItem.ToolStep) {
                run.add(row)
            } else {
                close()
                out.add(row)
            }
        }
        close()
        return out
    }
}

@Composable
private fun ToolGroupCard(group: ToolGroup) {
    val rail = MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
                // A rail down the marks, joining the steps into one run.
                .drawBehind {
                    val x = 7.dp.toPx()
                    drawLine(rail, Offset(x, 12.dp.toPx()), Offset(x, size.height - 12.dp.toPx()), strokeWidth = 1.5.dp.toPx())
                },
        ) {
            for (step in group.steps) ToolRow(step)
        }
    }
}

private object EarlierMarker

/**
 * A line of the agent's with its run of thinking and tools as a badge after
 * its last word: "4 · 1✗", a wheel while it goes on. A tap opens the run
 * beneath the line, and the line stays where it was tapped, so a second tap
 * shuts it again (`holdInPlace`).
 */

/** The connection is down or coming up, said in one line with a way to
 * push it. The wheel and "…ing" only while an attempt is really in flight:
 * a connection nothing was bringing back used to say "Connecting…" too. */
@Composable
private fun LinkBanner(connecting: Boolean, lost: Boolean, onReconnect: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (connecting) {
                CircularProgressIndicator(
                    Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Spacer(Modifier.width(10.dp))
            }
            Text(
                when {
                    connecting && lost -> "Connection lost — reconnecting…"
                    connecting -> "Connecting…"
                    lost -> "Connection lost"
                    else -> "Not connected"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onReconnect) { Text("Reconnect") }
        }
    }
}

/** Open or shut, and how to switch while the line stays put. */
private class FoldSwitch(
    /** The steps are on the page. */
    val open: Boolean,
    /** The steps are being laid out, unseen, to learn their height first. */
    val measuring: Boolean,
    val toggle: () -> Unit,
    val measure: Modifier,
    /** On the steps: reports their height, and takes none while measuring. */
    val steps: Modifier,
)

/**
 * The page must be drawn once per switch, already in place (owner's rule:
 * the tapped line never moves). A frame-by-frame test caught the first
 * opening drawing the line 258dp higher for one frame, then putting it back:
 * the steps' height was only known once they were on the page. So opening
 * lays the steps out first without placing them, and only then puts them on
 * the page in the same frame as the list is moved by their height. Shutting
 * knows their height already and does both at once.
 */
@Composable
private fun rememberFold(key: String, hold: RowHold): FoldSwitch {
    var open by rememberSaveable(key) { mutableStateOf(false) }
    var measuring by remember { mutableStateOf(false) }
    var stepsHeight by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var top by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(measuring, stepsHeight) {
        if (measuring && stepsHeight > 0) {
            val before = top
            measuring = false
            open = true
            hold.keepTopNow(stepsHeight.toFloat())
            hold.keep(before) { top }
        }
    }
    val toggle: () -> Unit = {
        if (open) {
            val before = top
            open = false
            hold.keepTopNow(-stepsHeight.toFloat())
            scope.launch { hold.keep(before) { top } }
        } else if (!measuring) {
            stepsHeight = 0
            measuring = true
        }
    }
    val measure = Modifier.onGloballyPositioned { top = it.positionInRoot().y }
    val steps = Modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        if (placeable.height != stepsHeight) stepsHeight = placeable.height
        if (measuring) layout(placeable.width, 0) {} else layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    return FoldSwitch(open, measuring, toggle, measure, steps)
}

@Composable
private fun MarkedReply(row: MarkedText, hold: RowHold) {
    val fold = rememberFold(row.key, hold)
    val open = fold.open
    val toggle = fold.toggle
    Column(
        Modifier
            .fillMaxWidth()
            .testTag("line:${row.key}")
            .then(fold.measure),
    ) {
        MarkdownText(row.text.text, Modifier.fillMaxWidth().narrationBar(row.text.narration), badge = runBadge(row.steps, row.thoughts, row.failed, row.live, toggle, tag = "fold:${row.key}"))
        row.running?.let { RunningLine(it, Modifier.padding(start = if (row.text.narration) 12.dp else 0.dp)) }
        if (open || fold.measuring) RunSteps(row.run, fold.steps)
    }
}

/** Narration is set apart from a reply by a grey bar before it (asked for
 * on 2026-11-15), the same as on the desktop. */
@Composable
private fun Modifier.narrationBar(narration: Boolean): Modifier {
    if (!narration) return this
    val bar = MaterialTheme.colorScheme.outlineVariant
    return this
        .drawBehind {
            val x = 1.dp.toPx()
            drawLine(bar, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        }
        .padding(start = 12.dp)
}

/** A run nothing was said beside: the badge on a line of its own. */
@Composable
private fun LooseRunRow(row: LooseRun, hold: RowHold) {
    val fold = rememberFold(row.key, hold)
    val open = fold.open
    val toggle = fold.toggle
    Column(
        Modifier
            .fillMaxWidth()
            .then(fold.measure),
    ) {
        val badge = runBadge(row.steps, row.thoughts, row.failed, row.live, toggle, tag = "fold:${row.key}")
        Box(Modifier.size(width = (badge.widthEm * 16).dp, height = 26.dp)) { badge.content() }
        row.running?.let { RunningLine(it) }
        if (open || fold.measuring) RunSteps(row.run, fold.steps)
    }
}

private fun runBadge(steps: Int, thoughts: Int, failed: Int, live: Boolean, onTap: () -> Unit, tag: String = ""): MdBadge {
    val count = if (steps > 0) "$steps" else "$thoughts"
    val label = count + if (failed > 0) " · $failed✗" else ""
    // As tall as a line of the text and a good deal wider than its digits:
    // the owner found the first one too small to hit.
    return MdBadge(widthEm = 0.6f * label.length + 2.4f + if (live) 1f else 0f, heightEm = 1.55f) {
        Surface(
            onClick = onTap,
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxSize().testTag(tag),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
            ) {
                if (live) {
                    CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 1.5.dp)
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    buildAnnotatedString {
                        append(count)
                        if (failed > 0) {
                            append(" · ")
                            withStyle(SpanStyle(color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)) {
                                append("$failed✗")
                            }
                        }
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** The step still out, under its line, while the run goes on. */
@Composable
private fun RunningLine(step: ChatItem.ToolStep, modifier: Modifier = Modifier) {
    Text(
        "…  ${step.name}  ${step.summary}",
        style = MaterialTheme.typography.labelMedium,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        // Under the text it belongs to, past a narration's bar.
        modifier = modifier.padding(top = 4.dp),
    )
}

/** A run opened: its thinking and its tool steps, as they were drawn before. */
@Composable
private fun RunSteps(run: List<ChatItem>, modifier: Modifier = Modifier) {
    Column(modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (item in ToolGroups.group(run)) {
            when (item) {
                is ChatItem.Thinking -> ThinkingRow(item.text)
                is ToolGroup -> ToolGroupCard(item)
            }
        }
    }
}

/**
 * Puts a line back where it was tapped, opened or shut. The list is laid out
 * from the bottom, so a line that opens grows its run by pushing itself up,
 * and one that shuts drops. The list is scrolled back by what it moved; which
 * way a scroll moves a reversed list is checked rather than assumed (made
 * worse, it is undone and done the other way). At the end of the list —
 * where the person usually is — a dropped line cannot be scrolled back up:
 * room is let out below the last row instead, which lifts everything back.
 */
internal class RowHold(
    private val list: LazyListState,
    private val room: () -> Float,
    private val setRoom: (Float) -> Unit,
) {
    private fun addRoom(px: Float) = setRoom(room() + px)

    /**
     * In the same frame as a line grows by [grow] px (shrinks, when
     * negative): moves the list so the line's top stays where it is. Growing
     * pushes it up, so the list goes down — first by taking back room let
     * out below, then by scrolling; shrinking drops it, so the list goes up
     * by scrolling, and at the end of the list by letting out room below.
     */
    fun keepTopNow(grow: Float) {
        if (abs(grow) < 1f) return
        if (grow > 0) {
            // Room let out below only lifts the page while the list sits at
            // its end; elsewhere it is off screen and moves nothing.
            val fromRoom = if (!list.canScrollBackward) minOf(room(), grow) else 0f
            if (fromRoom > 0f) setRoom(room() - fromRoom)
            val rest = grow - fromRoom
            // The row at the bottom of the view sinks further under its edge,
            // applied in the next layout, at the new heights. A raw delta
            // would scroll by the old heights and, at the end of the list,
            // carry the bottom row past the very line that is opening — the
            // line then grew downward, off the screen (caught by the test).
            if (rest > 0f) {
                list.requestScrollToItem(
                    list.firstVisibleItemIndex,
                    list.firstVisibleItemScrollOffset + rest.roundToInt(),
                )
            }
        } else {
            // Shrinking: scrolled back at once, which moves the bottom row
            // away from the line, never past it; what cannot be scrolled (at
            // the end of the list) is let out as room below.
            val up = -grow
            val scrolled = abs(list.dispatchRawDelta(-up))
            if (up - scrolled > 0.5f) addRoom(up - scrolled)
        }
    }

    suspend fun keep(before: Float, now: () -> Float) {
        settle()
        val moved = now() - before
        if (abs(moved) < 1f) return
        list.scrollBy(-moved)
        settle()
        if (abs(now() - before) > abs(moved)) {
            list.scrollBy(2 * moved)
            settle()
        }
        val left = now() - before
        if (left > 1f) {
            addRoom(left)
            settle()
        }
    }

    private suspend fun settle() {
        withFrameNanos {}
        withFrameNanos {}
    }
}

@Composable
private fun UserBubble(
    text: String,
    modifier: Modifier = Modifier,
    caption: AnnotatedString? = null,
    faded: Boolean = false,
    onCaption: (() -> Unit)? = null,
    onFork: ((ForkPlace) -> Unit)? = null,
) {
    Column(horizontalAlignment = Alignment.End, modifier = modifier.fillMaxWidth()) {
        Surface(
            shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
            color = if (faded) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Before the caption: at the row's end the button that jumps to
            // the message above lies over it, and took the tap (seen on the
            // emulator with the last message, at the bottom of the list).
            onFork?.let { ForkAction(MaterialTheme.typography.labelSmall, onPlace = it, wordPadding = PaddingValues(end = 8.dp, top = 2.dp, bottom = 2.dp)) }
            caption?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .then(if (onCaption != null) Modifier.clickable(onClick = onCaption).padding(vertical = 8.dp) else Modifier),
                )
            }
        }
    }
}

@Composable
private fun ToolRow(step: ChatItem.ToolStep) {
    var open by rememberSaveable(step.key) { mutableStateOf(false) }
    val mark = when {
        step.result == null -> "…"
        step.isError -> "✗"
        else -> "✓"
    }
    val markColor = when {
        step.result == null -> MaterialTheme.colorScheme.onSurfaceVariant
        step.isError -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }
    Column(
        Modifier
            .fillMaxWidth()
            .animateContentSize()
            .clickable { open = !open },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // On a disc of the card's colour, so the rail runs behind it.
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(14.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
            ) {
                Text(mark, color = markColor, style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.width(6.dp))
            Text(step.name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.width(6.dp))
            Text(
                step.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // Shown without a tap, as the terminal shows them: what a file
        // change changed, and the first lines a command printed. Reads,
        // searches and the rest stay one line, as they do there.
        val output = step.result?.takeIf { step.name == "Bash" && it.isNotBlank() }?.trimEnd()
        when {
            open -> {
                Spacer(Modifier.height(6.dp))
                if (step.detail.isNotBlank()) CodeBlock(step.detail)
                if (step.diff.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    DiffBlock(step.diff)
                }
                step.result?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(4.dp))
                    CodeBlock(it.lineSequence().take(RESULT_LINES).joinToString("\n"))
                }
            }

            step.diff.isNotEmpty() -> {
                Spacer(Modifier.height(4.dp))
                DiffBlock(step.diff.take(DIFF_PREVIEW))
                if (step.diff.size > DIFF_PREVIEW) MoreLines(step.diff.size - DIFF_PREVIEW)
            }

            output != null -> {
                val lines = output.lines()
                Text(
                    lines.take(OUTPUT_PREVIEW).joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = OUTPUT_PREVIEW,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 18.dp, top = 2.dp),
                )
                if (lines.size > OUTPUT_PREVIEW) MoreLines(lines.size - OUTPUT_PREVIEW)
            }
        }
    }
}

@Composable
private fun MoreLines(count: Int) {
    Text(
        "$count more line${if (count == 1) "" else "s"}",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 18.dp, top = 2.dp),
    )
}

/** Red for removed, green for added, as the terminal draws a change. */
@Composable
private fun DiffBlock(lines: List<DiffLine>) {
    val removed = Color(0x33E5484D)
    val added = Color(0x3330A46C)
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        // Every row as wide as the widest, and never narrower than the card,
        // so a change reads as a band rather than as ragged highlights.
        BoxWithConstraints {
            val cardWidth = maxWidth
            Column(
                Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 6.dp)
                    .width(IntrinsicSize.Max)
                    .widthIn(min = cardWidth),
            ) {
                for (line in lines) {
                    val background = when (line.kind) {
                        '-' -> removed
                        '+' -> added
                        else -> Color.Transparent
                    }
                    Text(
                        if (line.kind == '…') "  ⋯" else "${line.kind} ${line.text}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        softWrap = false,
                        color = if (line.kind == '…') MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(background)
                            .padding(horizontal = 10.dp),
                    )
                }
            }
        }
    }
}

/** What a slash command or a `!` command printed, under the command. */
@Composable
private fun CommandOutputCard(output: ChatItem.CommandOutput) {
    val cardColor = if (output.isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant
    var open by rememberSaveable(output.key) { mutableStateOf(false) }
    val lines = output.text.lines()
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { open = !open },
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = cardColor,
            modifier = Modifier.fillMaxWidth(),
        ) {
            SelectionContainer {
                Text(
                    AnsiText.of(
                        if (open) output.raw else output.raw.lines().take(COMMAND_PREVIEW).joinToString("\n"),
                        background = cardColor,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    softWrap = false,
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp),
                )
            }
        }
        if (!open && lines.size > COMMAND_PREVIEW) MoreLines(lines.size - COMMAND_PREVIEW)
    }
}

/** Thinking, where Claude Code kept its text: the opening lines, the rest
 * on a tap. Most current transcripts keep none, and those show nothing. */
@Composable
private fun ThinkingRow(text: String) {
    var open by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .clickable { open = !open },
    ) {
        Text("Thinking", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (open) Int.MAX_VALUE else THINKING_PREVIEW,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * A panel Claude has open over its input box, as it looks on screen, with
 * the keys such a panel takes. Every panel gets the same treatment, so a
 * command that opens a new one needs nothing here.
 */
@Composable
private fun PanelDock(lines: List<String>, onKey: (String) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Claude has a panel open",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp),
            ) {
                Text(
                    lines.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    softWrap = false,
                    modifier = Modifier
                        .verticalScroll(rememberScrollState(Int.MAX_VALUE))
                        .horizontalScroll(rememberScrollState())
                        .padding(8.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((label, key) in listOf("↑" to "Up", "↓" to "Down", "Enter" to "Enter", "Tab" to "Tab", "Esc" to "Escape")) {
                    FilledTonalButton(
                        onClick = { onKey(key) },
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier.weight(1f),
                    ) { Text(label, maxLines = 1) }
                }
            }
        }
    }
}

/** The menu the agent is waiting on, as buttons. An answer with a risk
 * takes a second tap that says what the risk is. */
@Composable
private fun PromptDock(prompt: ApprovalPrompt, onAnswer: (ApprovalPrompt.Option) -> Unit) {
    var confirming by remember(prompt.fingerprint) { mutableStateOf<ApprovalPrompt.Option?>(null) }
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (prompt.subject.isNotEmpty()) {
                CodeBlock(prompt.subject.joinToString("\n"))
            }
            Text(prompt.question, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            for (option in prompt.options) {
                FilledTonalButton(
                    onClick = { if (option.risk != null) confirming = option else onAnswer(option) },
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "${option.number}. ${option.label}" + if (option.risk != null) "  ⚠" else "",
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
    confirming?.let { option ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text("${option.number}. ${option.label}") },
            text = { Text("This ${option.risk}. Answer with it anyway?") },
            confirmButton = {
                Button(onClick = {
                    confirming = null
                    onAnswer(option)
                }) { Text("Answer") }
            },
            dismissButton = { TextButton(onClick = { confirming = null }) { Text("Cancel") } },
        )
    }
}

/**
 * A question Claude asked: where in the questions this is when there are
 * several (ticked when answered, then Review), the question, and an answer a
 * row. A multiple choice ticks a row per tap and moves on with its own
 * button; the review lists the answers given, to submit or cancel. Answers
 * that need typing point to the terminal rather than doing nothing here.
 */
@Composable
private fun QuestionDock(
    question: QuestionPrompt,
    onChoose: (QuestionPrompt.Option) -> Unit,
    onSubmitChoices: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                Text(
                    "● Claude is asking",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                    modifier = Modifier.padding(end = 4.dp),
                )
                if (question.tabs.isNotEmpty()) {
                    // The current tab shows on the host only in colour, so the
                    // first one still open is taken for it, as attache-host does.
                    val current = if (question.review) question.tabs.size else question.tabs.indexOfFirst { !it.answered }.let { if (it < 0) question.tabs.size else it }
                    question.tabs.forEachIndexed { k, tab ->
                        QuestionStep("${k + 1} ${tab.title}" + if (tab.answered) " ✓" else "", current = k == current, done = tab.answered)
                    }
                    QuestionStep("Review", current = question.review, done = false)
                } else if (question.header.isNotEmpty()) {
                    QuestionStep(question.header, current = true, done = false)
                }
            }
            Text(question.question, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (question.review) {
                for ((asked, answer) in question.answers) {
                    Column {
                        Text(asked, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        Text("→ $answer", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    }
                }
            }
            for (option in question.options) {
                if (option.typed) continue
                QuestionAnswerRow(option, checkbox = if (question.multi) option.checked else null, onClick = { onChoose(option) })
            }
            val typed = question.options.filter { it.typed }.map { it.label.trimEnd('.') }
            if (typed.isNotEmpty() || (question.multi && question.submitRow)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (typed.isNotEmpty()) {
                        Text(
                            "Other answers: ${typed.joinToString(" · ")} — in the terminal",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            textDecoration = TextDecoration.Underline,
                            modifier = Modifier
                                .weight(1f)
                                .clickable(onClick = onOpenTerminal)
                                .padding(vertical = 6.dp),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (question.multi && question.submitRow) {
                        Button(onClick = onSubmitChoices) {
                            Text(if (question.tabs.isEmpty()) "Done" else "Next question")
                        }
                    }
                }
            }
        }
    }
}

/** A step of the questions: "1 Card position ✓", the current one lit. */
@Composable
private fun QuestionStep(text: String, current: Boolean, done: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(50),
        color = if (current) colors.primary.copy(alpha = 0.22f) else colors.surface.copy(alpha = 0.6f),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
            color = when {
                current -> colors.onSecondaryContainer
                done -> colors.onSurfaceVariant
                else -> colors.onSurfaceVariant.copy(alpha = 0.7f)
            },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

/** One answer: the whole row is the button, its description beneath. */
@Composable
private fun QuestionAnswerRow(option: QuestionPrompt.Option, checkbox: Boolean?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = colors.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                checkbox?.let { if (it) "☑" else "☐" } ?: "${option.number}",
                style = MaterialTheme.typography.labelLarge,
                color = if (checkbox == true) colors.primary else colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(24.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    option.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (option.description.isEmpty()) FontWeight.Normal else FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (option.description.isNotEmpty()) {
                    Text(
                        option.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The split menu: the agent again beside or below, as a new conversation,
 * or a shell (docs/split-panes.md in the desktop repository); and with
 * [onFork] a copy of this one, every finished turn of it. */
@Composable
private fun SplitButton(agentLabel: String, onSplit: (down: Boolean, shell: Boolean) -> Unit, onFork: ((ForkPlace) -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Outlined.VerticalSplit, contentDescription = "Split")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf(
                Triple("New $agentLabel beside", false, false),
                Triple("New $agentLabel below", true, false),
                Triple("Shell beside", false, true),
                Triple("Shell below", true, true),
            ).forEach { (label, down, shell) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        open = false
                        onSplit(down, shell)
                    },
                )
            }
            if (onFork != null) {
                HorizontalDivider()
                ForkPlaceItems { forkPlace ->
                    open = false
                    onFork(forkPlace)
                }
            }
        }
    }
}

/** One chip per agent of the window, in tmux's pane order, the one on
 * screen selected; a tap opens that agent's page. */
@Composable
private fun PaneStrip(agents: List<AgentPane>, shown: String, onOpen: (AgentPane) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        agents.forEach { a ->
            androidx.compose.material3.FilterChip(
                selected = a.paneId == shown,
                onClick = { if (a.paneId != shown) onOpen(a) },
                label = { Text(a.title.ifEmpty { WindowName.label(a.kind) }, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp)) },
                leadingIcon = {
                    Box(
                        Modifier
                            .size(8.dp)
                            .background(phaseColor(a.phase), CircleShape),
                    )
                },
            )
        }
    }
}

@Composable
private fun UnreadablePromptDock(onOpenTerminal: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Waiting for you, with a question this screen can't answer yet.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = onOpenTerminal) { Text("Terminal") }
        }
    }
}

/**
 * The top of the loaded history. Scrolling it into view is the request for
 * more, so there is nothing to tap unless loading failed and the person
 * wants to try again.
 */
@Composable
private fun EarlierRow(loading: Boolean, loadedCount: Int, onLoad: () -> Unit) {
    // Again after each load that left the top still in view, so a short
    // stretch of history keeps filling the screen; not again when a load
    // added nothing, which would only repeat the same request.
    val load by rememberUpdatedState(onLoad)
    LaunchedEffect(loadedCount) { load() }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (loading) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            TextButton(onClick = onLoad) { Text("Load earlier messages") }
        }
    }
}

/**
 * Claude's own status line, `✻ Jitterbugging… (13s · ↓ 649 tokens)`, right
 * above the input box where the eye already is. The screen is read every two
 * seconds, so the spinner turns here, on the phone, to show the bar is alive
 * between reads. When the line cannot be read it still says the agent is at
 * work, and for how long by its own clock.
 */
@Composable
internal fun WorkingBar(activity: AgentActivity?, sinceEpochSec: Long?, plan: List<PlanStep> = emptyList()) {
    val transition = rememberInfiniteTransition(label = "spinner")
    val frame by transition.animateValue(
        initialValue = 0,
        targetValue = SPINNER.size,
        typeConverter = Int.VectorConverter,
        animationSpec = infiniteRepeatable(tween(durationMillis = SPINNER.size * 110, easing = LinearEasing)),
        label = "frame",
    )
    val pulse by transition.animateFloat(
        initialValue = 0.5f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulse",
    )
    val nowSec by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(1_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    val detail = activity?.detail ?: sinceEpochSec?.let { "for ${elapsed(nowSec - it)}" }
    // One quiet line on the page's own background, the way Claude Code
    // draws it above its prompt; stopping lives in the send button.
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 2.dp),
    ) {
        Text(
            SPINNER[frame.coerceIn(0, SPINNER.size - 1)],
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.width(18.dp),
        )
        Text(
            activity?.verb ?: "Working…",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            // agy's verb is often its thinking summary, a sentence long.
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.alpha(pulse).weight(1f, fill = false),
        )
        detail?.let {
            Spacer(Modifier.width(8.dp))
            Text(
                it,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (plan.isNotEmpty()) PlanSteps(plan)
}

/**
 * The plan under the working line, a step a row the way agy draws it: ✓ done,
 * ● the one it is on, ○ still to come. Each title whole, wrapped if need be,
 * where agy cuts it to the pane's width.
 */
@Composable
private fun PlanSteps(plan: List<PlanStep>) {
    val colors = MaterialTheme.colorScheme
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 36.dp, end = 18.dp, bottom = 4.dp),
    ) {
        for (step in plan) {
            val (glyph, mark) = when (step.status) {
                "done" -> "✓" to Color(0xFF3FB950)
                "in_progress" -> "●" to colors.primary
                "failed" -> "✗" to colors.error
                "skipped" -> "–" to colors.outline
                else -> "○" to colors.outline
            }
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    glyph,
                    style = MaterialTheme.typography.labelMedium,
                    color = mark,
                    modifier = Modifier.width(18.dp),
                )
                Text(
                    step.title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (step.status == "in_progress") FontWeight.SemiBold else FontWeight.Normal,
                    color = if (step.status == "in_progress") colors.onSurface else colors.onSurfaceVariant,
                )
            }
        }
    }
}

private val SPINNER = listOf("·", "✢", "✳", "✶", "✻", "✽", "✻", "✶", "✳", "✢")

private fun elapsed(seconds: Long): String = when {
    seconds < 0 -> "0s"
    seconds < 60 -> "${seconds}s"
    seconds < 3_600 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds / 3_600}h ${seconds % 3_600 / 60}m"
}

@Composable
internal fun Composer(
    enabled: Boolean,
    agentName: String,
    images: List<PendingImageAttachment>,
    onPickImages: () -> Unit,
    onPickFiles: () -> Unit,
    onRemoveImage: (Long) -> Unit,
    onOpenFiles: () -> Unit,
    text: String,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    sending: Boolean = false,
    working: Boolean = false,
    onStop: () -> Unit = {},
    recents: List<Pair<AgentPane, Long>> = emptyList(),
    onPickRecent: (AgentPane) -> Unit = {},
    suggestion: String? = null,
    onOpenConversations: (() -> Unit)? = null,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var commandsOpen by remember { mutableStateOf(false) }
    var recentOpen by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    if (confirmStop) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop this turn?") },
            text = { Text("The same as pressing Esc in the terminal. You can tell it to carry on afterwards.") },
            confirmButton = {
                Button(onClick = {
                    confirmStop = false
                    onStop()
                }) { Text("Stop") }
            },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text("Cancel") } },
        )
    }
    val uploading = images.any { it.remotePath == null }
    val canSend = enabled && !uploading && !sending && (text.isNotBlank() || images.isNotEmpty())
    Column(Modifier.fillMaxWidth()) {
        // The terminal mode's tool keys that mean something here. Recent
        // first, where a thumb reaches it; Files apart at the far end,
        // because it is what came from the host rather than what goes to it.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 6.dp, top = 4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
            ) {
                // The terminal mode's recent windows, as agents: the last chats
                // opened, a tap away.
                Box {
                    ToolChip("Recent", Icons.Filled.History, recents.isNotEmpty()) { recentOpen = true }
                    DropdownMenu(expanded = recentOpen, onDismissRequest = { recentOpen = false }) {
                        val nowMs = System.currentTimeMillis()
                        for ((agent, atMs) in recents) {
                            DropdownMenuItem(
                                leadingIcon = {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .background(phaseColor(agent.phase), CircleShape),
                                    )
                                },
                                text = {
                                    Column {
                                        Text(agent.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "${agent.sessionName} · ${agent.windowName} · ${age((nowMs - atMs) / 1000)} ago",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                },
                                onClick = {
                                    recentOpen = false
                                    onPickRecent(agent)
                                },
                            )
                        }
                    }
                }
                Box {
                    ToolChip("Commands", null, enabled) { commandsOpen = true }
                    DropdownMenu(expanded = commandsOpen, onDismissRequest = { commandsOpen = false }) {
                        for (command in AGENT_SLASH_COMMANDS) {
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(command.text, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            command.summary + (command.only?.let { " · $it only" } ?: ""),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                                onClick = {
                                    commandsOpen = false
                                    if (onOpenConversations != null && SavedConversations.asksForList(command.text)) {
                                        // A list to look at: nothing runs yet.
                                        onOpenConversations()
                                    } else {
                                        // Into the box rather than sent, so arguments
                                        // can follow and nothing runs by accident.
                                        onTextChange(command.text + " ")
                                    }
                                },
                            )
                        }
                    }
                }
                ToolChip("Photos", Icons.Filled.Image, enabled, onPickImages)
                ToolChip("File", Icons.Filled.AttachFile, enabled, onPickFiles)
            }
            ToolChip("Files", Icons.Filled.Folder, true, onOpenFiles)
        }
        if (images.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                for (image in images) ImageThumb(image, onRemove = { onRemoveImage(image.id) })
            }
        }
        // Claude's suggested next message, while the field is empty: a tap
        // puts it in the field to send or change, as Tab does in the
        // terminal. Nothing goes to Claude until Send.
        if (suggestion != null && enabled && text.isEmpty()) {
            Surface(
                onClick = { onTextChange(suggestion) },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                modifier = Modifier
                    .padding(start = 12.dp, end = 12.dp, bottom = 4.dp)
                    .testTag("suggestion"),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        suggestion,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        "  Tap to use",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.Bottom,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = onTextChange,
                enabled = enabled,
                // Not changed under a Send that is waiting for its answer:
                // the words leave when they are known to be sent.
                readOnly = sending,
                placeholder = { Text(if (uploading) "Uploading images…" else "Message $agentName…") },
                maxLines = 5,
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    unfocusedBorderColor = Color.Transparent,
                    disabledBorderColor = Color.Transparent,
                ),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            // While the agent works and nothing is typed, the send button is
            // the stop button, as in any chat app; typing turns it back, and
            // a message sent then waits in Claude's queue.
            if (working && text.isBlank() && images.isEmpty()) {
                // The field's single-line height, so the button and the empty
                // field are the same height rather than 48 next to 56.
                FilledTonalIconButton(onClick = { confirmStop = true }, modifier = Modifier.size(OutlinedTextFieldDefaults.MinHeight)) {
                    Icon(Icons.Filled.Stop, contentDescription = "Stop")
                }
            } else {
                FilledIconButton(
                    enabled = canSend,
                    onClick = {
                        // The words stay until the host says they were sent.
                        onSend()
                        // Sent: the reply is what to look at now, and the
                        // keyboard would cover most of it.
                        keyboard?.hide()
                        focus.clearFocus()
                    },
                    modifier = Modifier.size(OutlinedTextFieldDefaults.MinHeight),
                ) {
                    // The plane's box is centred but its weight is not: the
                    // triangle's centroid sits 3.5 units left of the middle
                    // of 24, so a centred plane reads as off to the left.
                    // 2dp splits the difference between box and centroid.
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = "Send",
                        modifier = Modifier.offset(x = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolChip(label: String, icon: ImageVector?, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled, contentPadding = PaddingValues(horizontal = 10.dp)) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
        } else {
            Text("/", fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(4.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun ImageThumb(image: PendingImageAttachment, onRemove: () -> Unit) {
    Box(
        Modifier
            .size(64.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        val thumb = image.thumbnail
        if (thumb != null) {
            Image(thumb, contentDescription = image.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            if (image.isVideo) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        } else {
            // A file with no picture: its icon and its name, so two PDFs can
            // be told apart before sending.
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 4.dp)
                    // The label has the foot: the name keeps above it.
                    .padding(bottom = if (image.viaStorage) 16.dp else 0.dp),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.InsertDriveFile,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
                image.name?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = if (image.viaStorage) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        if (image.remotePath == null) {
            LinearProgressIndicator(
                progress = { image.progressFraction },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
            )
        } else if (image.viaStorage) {
            org.attache.tmux.ViaStorageLabel(Modifier.align(Alignment.BottomCenter))
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(3.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
        ) {
            Text("×", color = Color.White, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun Centered(text: String, progress: Boolean = false, action: Pair<String, () -> Unit>? = null) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
    ) {
        if (progress) {
            CircularProgressIndicator()
            Spacer(Modifier.height(16.dp))
        }
        Text(text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        action?.let { (label, onClick) ->
            Spacer(Modifier.height(16.dp))
            Button(onClick = onClick) { Text(label) }
        }
    }
}

private const val RESULT_LINES = 40

/** The space above each message of the person's: where a new turn begins. */
private val TURN_GAP = 14.dp

/** A small floating button's side, for stacking the two jump buttons. */
private val JUMP_BUTTON_SIZE = 40.dp

/** How long CONNECTING lasts before the page says so. */
private const val CONNECTING_BANNER_DELAY_MS = 800L
private const val DIFF_PREVIEW = 12
private const val OUTPUT_PREVIEW = 4
private const val COMMAND_PREVIEW = 30
private const val THINKING_PREVIEW = 4

/**
 * The agent's own status line in a row: model, effort, how full the context
 * is and how long the prompt cache stays warm. Context turns amber past 60%
 * and red past 85%, where compaction and its cost are near.
 */
@Composable
internal fun StatusLine(status: AgentStatus) {
    val nowSec by produceState(System.currentTimeMillis() / 1000) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis() / 1000
        }
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val text = buildAnnotatedString {
        val parts = ArrayList<Pair<String, Color?>>()
        // "Gemini 4 Argon (Medium)" carries its effort in brackets, and the
        // effort follows anyway; the row is too narrow to say it twice.
        status.model?.let { parts += it.substringBefore(" (").trim() to null }
        status.effort?.let { parts += it to null }
        status.contextPercent?.let { pct ->
            val color = when {
                pct >= 85 -> Color(0xFFE5484D)
                pct >= 60 -> Color(0xFFF5A524)
                else -> null
            }
            parts += "$pct%" to color
        }
        cacheText(status, nowSec)?.let { parts += it to null }
        parts.forEachIndexed { i, (part, color) ->
            if (i > 0) append(" · ")
            if (color != null) withStyle(SpanStyle(color = color, fontWeight = FontWeight.SemiBold)) { append(part) } else append(part)
        }
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private fun cacheText(status: AgentStatus, nowSec: Long): String? {
    val warm = status.cacheWarm ?: return null
    val left = status.cacheExpiresAt?.minus(nowSec)
    return when {
        !warm || (left != null && left <= 0) -> "cache cold"
        left != null -> "cache ${age(left)}"
        else -> "cache warm"
    }
}

/** Everything the status line carries, for when the row is not enough. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StatusSheet(status: AgentStatus, agent: AgentPane?, onDismiss: () -> Unit) {
    val nowSec = System.currentTimeMillis() / 1000
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
        ) {
            Text(status.model ?: "Agent", style = MaterialTheme.typography.titleLarge)
            val rows = buildList {
                add("Agent" to listOfNotNull(status.source, status.version).joinToString(" "))
                agent?.let { add("Where" to "${it.sessionName} · ${it.windowName}") }
                status.effort?.let { add("Effort" to it) }
                status.thinking?.let { add("Thinking" to if (it) "on" else "off") }
                status.fastMode?.let { add("Fast mode" to if (it) "on" else "off") }
                status.contextPercent?.let { pct ->
                    val of = listOfNotNull(status.contextTokens?.let(::tokens), status.contextWindow?.let(::tokens)).joinToString(" of ")
                    add("Context" to "$pct% used" + if (of.isNotEmpty()) " · $of" else "")
                }
                cacheText(status, nowSec)?.let { c ->
                    add("Prompt cache" to c + (status.cacheHitRatio?.let { " · ${Math.round(it * 100)}% hits" } ?: ""))
                }
                status.costUsd?.let { add("Cost" to "$" + String.format(java.util.Locale.US, "%.2f", it)) }
                if (status.linesAdded != null || status.linesRemoved != null) {
                    add("Lines" to "+${status.linesAdded ?: 0} −${status.linesRemoved ?: 0}")
                }
                for (limit in status.limits) {
                    val resets = limit.resetsAt?.minus(nowSec)?.takeIf { it > 0 }?.let { " · resets in ${age(it)}" } ?: ""
                    add("${limit.label} limit" to "${limit.usedPercent}% used$resets")
                }
            }
            for ((label, value) in rows) {
                Row {
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(120.dp),
                    )
                    Text(value, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

private fun tokens(n: Long): String = when {
    n >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", n / 1_000_000.0).replace(".0M", "M")
    n >= 1_000 -> "${n / 1_000}k"
    else -> n.toString()
}

/**
 * The pane as it looks now, for an agent whose conversation the phone cannot
 * read: its own drawing, colours kept, newest at the bottom. Read only;
 * typing still goes through the composer below.
 */
@Composable
internal fun ScreenMirror(lines: List<String>, onOpenTerminal: () -> Unit) {
    val vertical = rememberScrollState()
    LaunchedEffect(lines) { vertical.scrollTo(vertical.maxValue) }
    Column(Modifier.fillMaxSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 4.dp),
        ) {
            Text(
                "Live screen · read only",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onOpenTerminal) { Text("Open terminal") }
        }
        val card = MaterialTheme.colorScheme.surfaceContainer
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = card,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                AnsiText.of(lines.joinToString("\n"), background = card),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                softWrap = false,
                modifier = Modifier
                    .verticalScroll(vertical)
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            )
        }
    }
}
