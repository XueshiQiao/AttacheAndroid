/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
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

package org.connectbot.ui.navigation

import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.NavOptions
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import androidx.navigation.navOptions
import org.attache.chat.AgentChatScreen
import org.attache.chat.AgentChatViewModel
import org.attache.chat.AgentListScreen
import org.attache.chat.ChatTheme
import org.attache.tailscale.TailscaleScreen
import org.connectbot.data.EntityIds
import org.connectbot.data.entity.Host
import org.connectbot.ui.screens.colors.ColorsScreen
import org.connectbot.ui.screens.colors.PaletteEditorScreen
import org.connectbot.ui.screens.console.ConsoleScreen
import org.connectbot.ui.screens.contact.ContactScreen
import org.connectbot.ui.screens.eula.EulaScreen
import org.connectbot.ui.screens.generatepubkey.GeneratePubkeyScreen
import org.connectbot.ui.screens.help.HelpScreen
import org.connectbot.ui.screens.hints.HintsScreen
import org.connectbot.ui.screens.hosteditor.HostEditorScreen
import org.connectbot.ui.screens.hostlist.HostListScreen
import org.connectbot.ui.screens.keyboard.KeyboardLayoutRoute
import org.connectbot.ui.screens.keyboard.KeyboardSettingsScreen
import org.connectbot.ui.screens.keyboard.LocalKeyboardUsageNavigator
import org.connectbot.ui.screens.knownhostlist.KnownHostListScreen
import org.connectbot.ui.screens.portforwardlist.PortForwardEditorScreen
import org.connectbot.ui.screens.portforwardlist.PortForwardListScreen
import org.connectbot.ui.screens.profiles.ProfileEditorScreen
import org.connectbot.ui.screens.profiles.ProfileListScreen
import org.connectbot.ui.screens.pubkeyeditor.PubkeyEditorScreen
import org.connectbot.ui.screens.pubkeylist.PubkeyListScreen
import org.connectbot.ui.screens.settings.SettingsScreen
import org.connectbot.util.IconStyle
import timber.log.Timber
import java.util.UUID

private const val PUSH_MS = 300
private const val AGENT_FADE_MS = 220

/** One agent's chat page. */
private const val CHAT_PAGE = "${NavDestinations.CHAT}/{${NavArgs.HOST_ID}}/{${AgentChatViewModel.PANE_ARG}}"

/** The page a push goes over: a third of the way left, as on iOS. */
private fun pushedUnder() = slideOutHorizontally(tween(PUSH_MS)) { -it / 3 }

private fun returnedFromUnder() = slideInHorizontally(tween(PUSH_MS)) { -it / 3 }

@Composable
fun ConnectBotNavHost(
    navController: NavHostController,
    onNavigateToConsole: (Host) -> Unit,
    modifier: Modifier = Modifier,
    startDestination: String = NavDestinations.HOST_LIST,
    makingShortcut: Boolean = false,
    onSelectShortcut: (Host, String?, IconStyle) -> Unit = { _, _, _ -> },
) {
    CompositionLocalProvider(
        LocalKeyboardUsageNavigator provides { usage ->
            val route = when (usage.kind) {
                "key" -> "keyboard_layout/${usage.ownerId}"
                "automation" -> "${NavDestinations.AUTOMATION_EDITOR}/${usage.ownerId}"
                "profile" -> "${NavDestinations.PROFILE_EDITOR}/${usage.ownerId}"
                else -> "${NavDestinations.HOST_EDITOR}?${NavArgs.HOST_ID}=${usage.ownerId}"
            }
            navController.navigateSafely(route)
        },
    ) {
        NavHost(
            navController = navController,
            startDestination = startDestination,
            modifier = modifier,
        ) {
            composable(
                NavDestinations.HOST_LIST,
                // Under a pushed Tailscale page, the list moves a little
                // left and back, as a page under an iOS push does.
                exitTransition = { if (targetState.destination.route == NavDestinations.TAILSCALE) pushedUnder() else null },
                popEnterTransition = { if (initialState.destination.route == NavDestinations.TAILSCALE) returnedFromUnder() else null },
            ) {
                HostListScreen(
                    makingShortcut = makingShortcut,
                    onNavigateToConsole = onNavigateToConsole,
                    onNavigateToChat = { host ->
                        navController.navigateSafely("${NavDestinations.CHAT}/${host.id}")
                    },
                    onSelectShortcut = onSelectShortcut,
                    onNavigateToEditHost = { host ->
                        if (host != null) {
                            navController.navigateSafely("${NavDestinations.HOST_EDITOR}?${NavArgs.HOST_ID}=${host.id}")
                        } else {
                            navController.navigateSafely(NavDestinations.HOST_EDITOR)
                        }
                    },
                    onNavigateToSettings = {
                        navController.navigateSafely(NavDestinations.SETTINGS)
                    },
                    onNavigateToPubkeys = {
                        navController.navigateSafely(NavDestinations.PUBKEY_LIST)
                    },
                    onNavigateToPortForwards = { host ->
                        navController.navigateSafely("${NavDestinations.PORT_FORWARD_LIST}/${host.id}")
                    },
                    onNavigateToProfiles = {
                        navController.navigateSafely(NavDestinations.PROFILES)
                    },
                    onNavigateToHelp = {
                        navController.navigateSafely(NavDestinations.HELP)
                    },
                    onNavigateToTailscale = {
                        navController.navigateSafely(NavDestinations.TAILSCALE)
                    },
                )
            }

            // Pushed in from the right and popped back out to it, the way the
            // owner asked for it: a page of the app, not a window over it.
            composable(
                NavDestinations.TAILSCALE,
                enterTransition = { slideInHorizontally(tween(PUSH_MS)) { it } },
                exitTransition = { pushedUnder() },
                popEnterTransition = { returnedFromUnder() },
                popExitTransition = { slideOutHorizontally(tween(PUSH_MS)) { it } },
            ) {
                TailscaleScreen(onNavigateBack = { navController.safePopBackStack() })
            }

            composable(
                route = "${NavDestinations.CONSOLE}/{${NavArgs.HOST_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.HOST_ID) { type = NavType.StringType },
                ),
            ) {
                ConsoleScreen(
                    onNavigateBack = {
                        if (!navController.safePopBackStack()) {
                            navController.navigate(NavDestinations.HOST_LIST) {
                                popUpTo(0) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    },
                    onNavigateToPortForwards = { hostIdForPortForwards ->
                        navController.navigateSafely("${NavDestinations.PORT_FORWARD_LIST}/$hostIdForPortForwards")
                    },
                    onNavigateToSettings = {
                        navController.navigateSafely(NavDestinations.SETTINGS_HIGHLIGHT_CONN_PERSIST)
                    },
                    onNavigateToTailscale = {
                        navController.navigateSafely(NavDestinations.TAILSCALE)
                    },
                )
            }

            composable(
                route = "${NavDestinations.CHAT}/{${NavArgs.HOST_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.HOST_ID) { type = NavType.StringType },
                ),
            ) { entry ->
                val chatHostId = entry.arguments?.getString(NavArgs.HOST_ID)
                ChatTheme {
                    AgentListScreen(
                        onNavigateBack = { navController.safePopBackStack() },
                        onOpenTerminal = {
                            chatHostId?.let { navController.navigateToConsole(UUID.fromString(it)) }
                        },
                        onOpenAgent = { agent ->
                            // In place of the list rather than on top of it:
                            // the chat page's drawer is the same list, a swipe
                            // away, so Back from a chat goes home instead of
                            // to a second copy of it (the owner's call,
                            // 2026-12-10).
                            val paneNumber = agent.paneId.removePrefix("%")
                            org.attache.link.Timing.start("chat:$chatHostId:${agent.paneId}", "open chat")
                            navController.navigateSafely(
                                "${NavDestinations.CHAT}/$chatHostId/$paneNumber",
                                navOptions { popUpTo("${NavDestinations.CHAT}/{${NavArgs.HOST_ID}}") { inclusive = true } },
                            )
                        },
                    )
                }
            }

            composable(
                route = CHAT_PAGE,
                arguments = listOf(
                    navArgument(NavArgs.HOST_ID) { type = NavType.StringType },
                    navArgument(AgentChatViewModel.PANE_ARG) { type = NavType.StringType },
                ),
                // From one agent to another the page left stays whole under
                // the one that fades in. The default fades both at once, and
                // the dark window behind them showed through: half a second
                // of grey over a light page (a recording, 2026-12-31).
                enterTransition = { if (initialState.destination.route == CHAT_PAGE) fadeIn(tween(AGENT_FADE_MS)) else null },
                exitTransition = { if (targetState.destination.route == CHAT_PAGE) ExitTransition.KeepUntilTransitionsFinished else null },
            ) { entry ->
                val chatHostId = entry.arguments?.getString(NavArgs.HOST_ID)
                ChatTheme {
                    AgentChatScreen(
                        onNavigateBack = { navController.safePopBackStack() },
                        onOpenTerminal = {
                            chatHostId?.let { navController.navigateToConsole(UUID.fromString(it)) }
                        },
                        onOpenAgent = { agent ->
                            // In place of this chat rather than on top of it, so
                            // Back still leads home however many agents were
                            // switched between.
                            val paneNumber = agent.paneId.removePrefix("%")
                            navController.navigate("${NavDestinations.CHAT}/$chatHostId/$paneNumber") {
                                popUpTo("${NavDestinations.CHAT}/{${NavArgs.HOST_ID}}/{${AgentChatViewModel.PANE_ARG}}") {
                                    inclusive = true
                                }
                            }
                        },
                    )
                }
            }

            composable(
                route = "${NavDestinations.HOST_EDITOR}?${NavArgs.HOST_ID}={${NavArgs.HOST_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.HOST_ID) {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                ),
            ) {
                HostEditorScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToProfile = { profileId ->
                        navController.navigateSafely("${NavDestinations.PROFILE_EDITOR}/$profileId")
                    },
                    onNavigateToAutomation = { hostId ->
                        navController.navigateSafely("${NavDestinations.AUTOMATION_EDITOR}/$hostId")
                    },
                    onNavigateToKnownHosts = { hostId ->
                        navController.navigateSafely("${NavDestinations.KNOWN_HOST_LIST}/$hostId")
                    },
                )
            }

            composable(
                route = "${NavDestinations.AUTOMATION_EDITOR}/{${NavArgs.HOST_ID}}",
                arguments = listOf(navArgument(NavArgs.HOST_ID) { type = NavType.StringType }),
            ) {
                org.connectbot.ui.screens.automation.AutomationEditorScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                )
            }

            composable(NavDestinations.PUBKEY_LIST) {
                PubkeyListScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToGenerate = { navController.navigateSafely(NavDestinations.GENERATE_PUBKEY) },
                    onNavigateToEdit = { pubkey ->
                        navController.navigateSafely("${NavDestinations.PUBKEY_EDITOR}/${pubkey.id}")
                    },
                )
            }

            composable(
                route = "${NavDestinations.KNOWN_HOST_LIST}/{${NavArgs.HOST_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.HOST_ID) { type = NavType.StringType },
                ),
            ) {
                KnownHostListScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                )
            }

            composable(NavDestinations.GENERATE_PUBKEY) {
                GeneratePubkeyScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                )
            }

            composable(
                route = "${NavDestinations.PUBKEY_EDITOR}/{${NavArgs.PUBKEY_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.PUBKEY_ID) { type = NavType.StringType },
                ),
            ) {
                PubkeyEditorScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                )
            }

            composable(
                route = "${NavDestinations.PORT_FORWARD_LIST}/{${NavArgs.HOST_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.HOST_ID) { type = NavType.StringType },
                ),
            ) { entry ->
                PortForwardListScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToEditor = { forwardId ->
                        entry.arguments?.getString(NavArgs.HOST_ID)?.let { hostId ->
                            navController.navigateSafely("${NavDestinations.PORT_FORWARD_EDITOR}/$hostId/${forwardId ?: EntityIds.NONE}")
                        }
                    },
                )
            }

            composable(
                route = "${NavDestinations.PORT_FORWARD_EDITOR}/{${NavArgs.HOST_ID}}/{${NavArgs.FORWARD_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.HOST_ID) { type = NavType.StringType },
                    navArgument(NavArgs.FORWARD_ID) { type = NavType.StringType },
                ),
            ) {
                PortForwardEditorScreen(onNavigateBack = { navController.safePopBackStack() })
            }

            composable(
                route = "${NavDestinations.SETTINGS}?highlight={highlight}",
                arguments = listOf(
                    navArgument("highlight") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
            ) {
                val highlight = it.arguments?.getString("highlight")
                SettingsScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    highlightItem = highlight,
                    onNavigateToKeyboard = { navController.navigateSafely("keyboard_settings") },
                )
            }

            composable("keyboard_layout/{layoutId}", arguments = listOf(navArgument("layoutId") { type = NavType.StringType })) { entry ->
                KeyboardLayoutRoute(java.util.UUID.fromString(entry.arguments?.getString("layoutId")), onNavigateBack = { navController.safePopBackStack() })
            }
            composable("keyboard_settings") {
                KeyboardSettingsScreen(onNavigateBack = { navController.safePopBackStack() })
            }

            composable(NavDestinations.COLORS) {
                ColorsScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToPaletteEditor = { schemeId ->
                        navController.navigateSafely("${NavDestinations.PALETTE_EDITOR}/$schemeId")
                    },
                )
            }

            composable(
                route = "${NavDestinations.PALETTE_EDITOR}/{${NavArgs.SCHEME_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.SCHEME_ID) { type = NavType.StringType },
                ),
            ) {
                PaletteEditorScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToDuplicate = { newSchemeId ->
                        navController.navigate(
                            route = "${NavDestinations.PALETTE_EDITOR}/$newSchemeId",
                            navOptions = NavOptions.Builder()
                                .setPopUpTo(
                                    route = "${NavDestinations.PALETTE_EDITOR}/{${NavArgs.SCHEME_ID}}",
                                    inclusive = true,
                                )
                                .build(),
                        )
                    },
                )
            }

            composable(NavDestinations.PROFILES) {
                ProfileListScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToEdit = { profile ->
                        navController.navigateSafely("${NavDestinations.PROFILE_EDITOR}/${profile.id}")
                    },
                    onNavigateToColors = {
                        navController.navigateSafely(NavDestinations.COLORS)
                    },
                )
            }

            composable(
                route = "${NavDestinations.PROFILE_EDITOR}/{${NavArgs.PROFILE_ID}}",
                arguments = listOf(
                    navArgument(NavArgs.PROFILE_ID) { type = NavType.StringType },
                ),
            ) {
                ProfileEditorScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToColors = {
                        navController.navigateSafely(NavDestinations.COLORS)
                    },
                )
            }

            composable(NavDestinations.HELP) {
                HelpScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                    onNavigateToHints = { navController.navigateSafely(NavDestinations.HINTS) },
                    onNavigateToEula = { navController.navigateSafely(NavDestinations.EULA) },
                    onNavigateToContact = { navController.navigateSafely(NavDestinations.CONTACT) },
                )
            }

            composable(NavDestinations.CONTACT) {
                ContactScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                )
            }

            composable(NavDestinations.EULA) {
                EulaScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                )
            }

            composable(NavDestinations.HINTS) {
                HintsScreen(
                    onNavigateBack = { navController.safePopBackStack() },
                )
            }
        }
    }
}

/**
 * If the lifecycle is not resumed it means this NavBackStackEntry already processed a nav event.
 *
 * This is used to de-duplicate navigation events.
 */
private fun NavBackStackEntry?.lifecycleIsResumed() = this?.lifecycle?.currentState == Lifecycle.State.RESUMED

/**
 * Safely pops the back stack, preventing double navigation when the user rapidly taps
 * the back button. This checks if the current destination's lifecycle state is RESUMED
 * before allowing the navigation to proceed.
 */
internal fun NavHostController.safePopBackStack() = if (currentBackStackEntry.lifecycleIsResumed()) popBackStack() else false

/**
 * A more robust navigate function that avoids navigating to the
 * same destination currently on screen.
 *
 * This checks the destination of the navigation action against the current
 * destination.
 *
 * @param route The destination route to navigate to.
 * @param navOptions Optional NavOptions to apply to this navigation.
 */
fun NavController.navigateSafely(
    route: String,
    navOptions: NavOptions? = null,
) {
    // Find the destination for the given route.
    val destination = graph.findNode(route)

    if (destination != null) {
        // Check if the target destination is the same as the current one.
        if (destination.id != currentDestination?.id) {
            navigate(route, navOptions)
        }
    } else {
        Timber.w("Navigating to unknown NavGraph destination $route")
        navigate(route, navOptions)
    }
}

/** Opens the requested session with its own ViewModel when switching consoles. */
fun NavController.navigateToConsole(hostId: UUID) {
    val sameConsole = currentDestination?.route == "${NavDestinations.CONSOLE}/{${NavArgs.HOST_ID}}" &&
        currentBackStackEntry?.arguments?.getString(NavArgs.HOST_ID) == hostId.toString()
    navigate("${NavDestinations.CONSOLE}/$hostId") {
        launchSingleTop = sameConsole
    }
}
