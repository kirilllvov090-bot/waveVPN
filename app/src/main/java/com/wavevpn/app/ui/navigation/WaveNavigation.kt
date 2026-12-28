package com.wavevpn.app.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.wavevpn.app.ui.components.BottomNavTab
import com.wavevpn.app.ui.components.OrganicBottomBar
import com.wavevpn.app.ui.screens.home.HomeScreen
import com.wavevpn.app.ui.screens.myip.MyIpScreen
import com.wavevpn.app.ui.screens.servers.ServersScreen
import com.wavevpn.app.ui.screens.settings.SettingsScreen
import com.wavevpn.app.ui.screens.splittunnel.SplitTunnelScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.Serializable
import timber.log.Timber

@Serializable object HomeRoute
@Serializable object ServersRoute
@Serializable object SettingsRoute
@Serializable object SplitTunnelRoute
@Serializable object MyIpRoute

@Composable
fun WaveVpnNavHost(
    serversUpdatedEvents: Flow<Long> = emptyFlow()
) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDest = backStackEntry?.destination

    var showServersUpdatedBanner by remember { mutableStateOf(false) }
    var serversUpdatedNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(serversUpdatedEvents) {
        serversUpdatedEvents.collect {
            serversUpdatedNonce++
            showServersUpdatedBanner = true
        }
    }

    LaunchedEffect(serversUpdatedNonce) {
        if (serversUpdatedNonce > 0) {
            delay(2400L)
            showServersUpdatedBanner = false
        }
    }

    val currentTab: BottomNavTab? = when {
        currentDest == null || currentDest.hasRoute<HomeRoute>() -> BottomNavTab.HOME
        currentDest.hasRoute<ServersRoute>() -> BottomNavTab.SERVERS
        currentDest.hasRoute<SettingsRoute>() -> BottomNavTab.SETTINGS
        else -> null
    }

    fun navigateTopTab(route: Any) {
        runCatching {
            val startId = navController.graph.findStartDestination().id
            navController.navigate(route) {
                popUpTo(startId) {
                    saveState = true
                    inclusive = false
                }
                launchSingleTop = true
                restoreState = true
            }
        }.onFailure { err ->
            Timber.w(err, "Tab navigation error ignored")
        }
    }

    fun navigateHome() {
        runCatching {
            val popped = navController.popBackStack<HomeRoute>(inclusive = false)
            if (!popped) {
                navController.navigate(HomeRoute) {
                    launchSingleTop = true
                }
            }
        }.onFailure { err ->
            Timber.w(err, "Home navigation error ignored")
        }
    }

    fun navigateDetail(route: Any) {
        runCatching {
            navController.navigate(route) {
                launchSingleTop = true
            }
        }.onFailure { err ->
            Timber.w(err, "Detail navigation error ignored")
        }
    }

    fun safePopBack() {
        runCatching {
            if (navController.previousBackStackEntry != null) {
                navController.popBackStack()
            }
        }.onFailure { err ->
            Timber.w(err, "Back navigation error ignored")
        }
    }

    val reducedAnimations = com.wavevpn.app.ui.theme.LocalReducedAnimations.current

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = HomeRoute,
            modifier = Modifier.fillMaxSize(),
            enterTransition = {
                fadeIn(
                    animationSpec = tween(
                        durationMillis = if (reducedAnimations) 80 else 150,
                        easing = FastOutSlowInEasing
                    )
                )
            },
            exitTransition = {
                fadeOut(
                    animationSpec = tween(
                        durationMillis = if (reducedAnimations) 60 else 110,
                        easing = FastOutSlowInEasing
                    )
                )
            },
            popEnterTransition = {
                fadeIn(
                    animationSpec = tween(
                        durationMillis = if (reducedAnimations) 80 else 150,
                        easing = FastOutSlowInEasing
                    )
                )
            },
            popExitTransition = {
                fadeOut(
                    animationSpec = tween(
                        durationMillis = if (reducedAnimations) 60 else 110,
                        easing = FastOutSlowInEasing
                    )
                )
            }
        ) {
            composable<HomeRoute> {
                HomeScreen(
                    onOpenServers = { navigateTopTab(ServersRoute) }
                )
            }
            composable<ServersRoute> {
                ServersScreen()
            }
            composable<SettingsRoute> {
                SettingsScreen(
                    onOpenMyIp = { navigateDetail(MyIpRoute) },
                    onOpenSplitTunnel = { navigateDetail(SplitTunnelRoute) },
                    onOpenServers = { navigateTopTab(ServersRoute) }
                )
            }
            composable<SplitTunnelRoute> {
                SplitTunnelScreen(onBack = { safePopBack() })
            }
            composable<MyIpRoute> {
                MyIpScreen(onBack = { safePopBack() })
            }
        }

        // Floating Organic 3-button Bottom Navigation Bar on Home / Servers / Settings
        AnimatedVisibility(
            visible = currentTab != null,
            enter = fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                slideInVertically(
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                    initialOffsetY = { it / 2 }
                ),
            exit = fadeOut(tween(150, easing = FastOutSlowInEasing)) +
                slideOutVertically(
                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                    targetOffsetY = { it / 2 }
                ),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            OrganicBottomBar(
                currentTab = currentTab ?: BottomNavTab.HOME,
                onServersClick = { navigateTopTab(ServersRoute) },
                onSettingsClick = { navigateTopTab(SettingsRoute) },
                onHomeClick = { navigateHome() }
            )
        }

        // Compact top pill notification when subscription servers finish updating
        AnimatedVisibility(
            visible = showServersUpdatedBanner,
            enter = fadeIn(tween(if (reducedAnimations) 80 else 160, easing = FastOutSlowInEasing)) +
                slideInVertically(
                    animationSpec = tween(if (reducedAnimations) 100 else 200, easing = FastOutSlowInEasing),
                    initialOffsetY = { -it }
                ),
            exit = fadeOut(tween(if (reducedAnimations) 80 else 150, easing = FastOutSlowInEasing)) +
                slideOutVertically(
                    animationSpec = tween(if (reducedAnimations) 100 else 180, easing = FastOutSlowInEasing),
                    targetOffsetY = { -it }
                ),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 10.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                tonalElevation = 4.dp,
                shadowElevation = 6.dp,
                border = BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                ),
                modifier = Modifier.testTag("servers_updated_top_banner")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Серверы обновлены",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        }
    }
}
