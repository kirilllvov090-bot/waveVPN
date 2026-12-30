package com.wavevpn.app.ui.screens.home

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wavevpn.app.domain.model.AutoSelectCountries
import com.wavevpn.app.domain.model.ConnectionState
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.ui.components.CircularRainbowFavoritesButton
import com.wavevpn.app.ui.components.WaveBackground
import com.wavevpn.app.ui.components.WaveConnectButton
import com.wavevpn.app.ui.components.WaveSideActionButton
import com.wavevpn.app.ui.theme.WaveMonoFontFamily
import com.wavevpn.app.ui.theme.WaveOrganicShapes
import kotlinx.coroutines.delay

@Composable
fun HomeScreen(
    onOpenServers: () -> Unit,
    viewModel: HomeViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var activeSheet by remember { mutableStateOf<HomeSheetType?>(null) }
    var pendingVpnAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    BackHandler(enabled = activeSheet != null) {
        activeSheet = null
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val action = pendingVpnAction
        pendingVpnAction = null
        if (result.resultCode == Activity.RESULT_OK) {
            if (action != null) action() else viewModel.startConnectionAfterPermissionGranted()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        val action = pendingVpnAction
        val prepareIntent = runCatching { viewModel.prepareVpnIntent() }.getOrNull()
        if (prepareIntent != null) {
            runCatching { vpnPermissionLauncher.launch(prepareIntent) }
                .onFailure {
                    pendingVpnAction = null
                    if (action != null) action() else viewModel.onConnectButtonClicked()
                }
        } else {
            pendingVpnAction = null
            if (action != null) action() else viewModel.onConnectButtonClicked()
        }
    }

    fun executeWithVpnPermissions(action: () -> Unit) {
        val needsNotifPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED

        if (needsNotifPerm) {
            pendingVpnAction = action
            runCatching {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }.onFailure {
                val prepareIntent = runCatching { viewModel.prepareVpnIntent() }.getOrNull()
                if (prepareIntent != null) {
                    runCatching { vpnPermissionLauncher.launch(prepareIntent) }
                } else {
                    pendingVpnAction = null
                    action()
                }
            }
        } else {
            val prepareIntent = runCatching { viewModel.prepareVpnIntent() }.getOrNull()
            if (prepareIntent != null) {
                pendingVpnAction = action
                runCatching { vpnPermissionLauncher.launch(prepareIntent) }
                    .onFailure {
                        pendingVpnAction = null
                        action()
                    }
            } else {
                action()
            }
        }
    }

    val latestConnectionState by rememberUpdatedState(uiState.connectionState)
    val latestExecuteWithVpnPermissions by rememberUpdatedState(::executeWithVpnPermissions)
    val handleConnectClick = remember(viewModel) {
        {
            val state = latestConnectionState
            if (state is ConnectionState.Connected ||
                state is ConnectionState.Connecting ||
                state is ConnectionState.Disconnecting
            ) {
                viewModel.onConnectButtonClicked()
            } else {
                latestExecuteWithVpnPermissions { viewModel.onConnectButtonClicked() }
            }
        }
    }

    val isSheetOpen = activeSheet != null

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val screenWidth = maxWidth
        val screenHeight = maxHeight

        // Responsive sizing: generous center Connect button (text never clips) that smoothly shrinks
        // whenever either side menu opens, with zero overlap on any phone width
        val closedSideSize = if (screenWidth < 380.dp) 54.dp else 60.dp
        val targetCenterSize = if (isSheetOpen) {
            (screenHeight * 0.205f).coerceIn(146.dp, 172.dp)
        } else {
            (screenWidth - closedSideSize * 2 - 28.dp).coerceIn(210.dp, 264.dp)
        }
        val targetSideSize = if (isSheetOpen) 50.dp else closedSideSize
        val sheetHeight = (screenHeight * 0.49f).coerceIn(280.dp, 445.dp)

        val centerButtonSize by animateDpAsState(
            targetValue = targetCenterSize,
            animationSpec = spring(
                dampingRatio = 0.86f,
                stiffness = 340f
            ),
            label = "center_wave_size"
        )
        val sideButtonSize by animateDpAsState(
            targetValue = targetSideSize,
            animationSpec = spring(
                dampingRatio = 0.86f,
                stiffness = 340f
            ),
            label = "side_wave_size"
        )
        val heroSpacerTop by animateDpAsState(
            targetValue = if (isSheetOpen) 6.dp else 20.dp,
            animationSpec = spring(
                dampingRatio = 0.88f,
                stiffness = 360f
            ),
            label = "hero_spacer_top"
        )

        WaveBackground(connectionState = uiState.connectionState)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(top = 10.dp, bottom = if (isSheetOpen) sheetHeight + 16.dp else 108.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier.widthIn(max = 560.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Header: WaveVPN identity + Connection status badge (timer isolated inside badge)
                HomeTopStatusHeader(
                    connectionState = uiState.connectionState,
                    compact = isSheetOpen
                )

                Spacer(modifier = Modifier.height(if (isSheetOpen) 8.dp else 14.dp))

                // Active / selected server organic card (animated flag + name + ping)
                SelectedServerPillCard(
                    uiState = uiState,
                    onClick = onOpenServers
                )

                // Optional warning / error / failover banner
                AnimatedVisibility(
                    visible = uiState.statusBanner != null && !isSheetOpen,
                    enter = fadeIn() + slideInVertically { -it / 2 },
                    exit = fadeOut() + slideOutVertically { -it / 2 }
                ) {
                    uiState.statusBanner?.let { banner ->
                        Surface(
                            shape = WaveOrganicShapes.ExpressiveCard,
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = banner,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = viewModel::dismissBanner
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Закрыть",
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(heroSpacerTop))

                // Hero 3-Button Row: [Auto-Select Wavy Globe] — [Main Wave Connect] — [Favorites Wavy Star]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left: Auto-Select Wavy Button
                    WaveSideActionButton(
                        icon = Icons.Rounded.TravelExplore,
                        contentDescription = "Авто-выбор сервера",
                        isActive = activeSheet == HomeSheetType.AUTO_SELECT,
                        onClick = {
                            activeSheet = if (activeSheet == HomeSheetType.AUTO_SELECT) {
                                null
                            } else {
                                HomeSheetType.AUTO_SELECT
                            }
                        },
                        testTag = "home_auto_select_button",
                        buttonSize = sideButtonSize,
                        useTertiaryAccent = false,
                        phaseOffset = 0.4f
                    )

                    // Center: Hero Wave Connect / Disconnect Button (shrinks & calms waves when menu opens)
                    WaveConnectButton(
                        connectionState = uiState.connectionState,
                        onClick = handleConnectClick,
                        buttonSize = centerButtonSize,
                        quietWaves = isSheetOpen
                    )

                    // Right: Favorites Star Wavy Button
                    WaveSideActionButton(
                        icon = if (activeSheet == HomeSheetType.FAVORITES || uiState.favoriteServers.isNotEmpty()) {
                            Icons.Rounded.Star
                        } else {
                            Icons.Rounded.StarOutline
                        },
                        contentDescription = "Избранные серверы",
                        isActive = activeSheet == HomeSheetType.FAVORITES,
                        onClick = {
                            activeSheet = if (activeSheet == HomeSheetType.FAVORITES) {
                                null
                            } else {
                                HomeSheetType.FAVORITES
                            }
                        },
                        testTag = "home_favorites_button",
                        buttonSize = sideButtonSize,
                        useTertiaryAccent = true,
                        badgeCount = uiState.favoriteServers.size,
                        phaseOffset = 2.1f
                    )
                }

                // Circular Refresh Server button centered right beneath the Connect button
                val isServerBusyRefreshing = uiState.isRefreshingServer ||
                    uiState.connectionState is ConnectionState.Connecting
                AnimatedVisibility(
                    visible = !isSheetOpen,
                    enter = fadeIn(tween(220)) + scaleIn(initialScale = 0.85f),
                    exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.85f)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(top = 6.dp)
                    ) {
                        CircularRefreshServerButton(
                            isRefreshing = isServerBusyRefreshing,
                            onClick = {
                                val st = uiState.connectionState
                                if (st is ConnectionState.Connected || st is ConnectionState.Connecting) {
                                    executeWithVpnPermissions { viewModel.onRefreshServerClicked() }
                                } else {
                                    viewModel.onRefreshServerClicked()
                                }
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Independent second Favorites folder button ("Избранное 2") centered beneath
                // the Refresh button and above bottom navigation ("Серверы / Настройки")
                AnimatedVisibility(
                    visible = !isSheetOpen,
                    enter = fadeIn(tween(220)) + scaleIn(initialScale = 0.85f),
                    exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.85f)
                ) {
                    Box(
                        modifier = Modifier.padding(top = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularRainbowFavoritesButton(
                            badgeCount = uiState.favorite2Servers.size,
                            isActive = activeSheet == HomeSheetType.FAVORITES_2,
                            onClick = {
                                activeSheet = if (activeSheet == HomeSheetType.FAVORITES_2) {
                                    null
                                } else {
                                    HomeSheetType.FAVORITES_2
                                }
                            }
                        )
                    }
                }
            }
        }

        // Compact Material 3 Expressive Bottom Drawer (~half screen, wavy drag handle)
        HomeCompactBottomSheet(
            activeSheet = activeSheet,
            sheetHeight = sheetHeight,
            uiState = uiState,
            onDismiss = { activeSheet = null },
            onSelectFastestNonMoscow = {
                activeSheet = null
                viewModel.selectFastestExcludingMoscow()
            },
            onSelectAutoCountry = { countryCode ->
                activeSheet = null
                viewModel.selectAutoCountry(countryCode)
            },
            onSelectCustomAutoGroup = { groupId ->
                activeSheet = null
                viewModel.selectCustomAutoGroup(groupId)
            },
            onSelectFavoriteServer = { server ->
                activeSheet = null
                viewModel.selectFavoriteServer(server)
            },
            onToggleFavorite = viewModel::toggleFavorite,
            onToggleFavorite2 = viewModel::removeFromFavorite2,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun CircularRefreshServerButton(
    isRefreshing: Boolean,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    // Keep animated values as State<Float> read inside graphicsLayer for zero per-frame recompositions
    val scaleState = animateFloatAsState(
        targetValue = if (isPressed) 0.91f else 1f,
        animationSpec = spring(
            dampingRatio = 0.84f,
            stiffness = 400f
        ),
        label = "refresh_server_scale"
    )
    val rotationAnim = remember { Animatable(0f) }
    LaunchedEffect(isRefreshing) {
        if (isRefreshing) {
            while (true) {
                val start = rotationAnim.value % 360f
                rotationAnim.snapTo(start)
                rotationAnim.animateTo(
                    targetValue = start + 360f,
                    animationSpec = tween(durationMillis = 900, easing = LinearEasing)
                )
            }
        } else if (rotationAnim.value % 360f != 0f) {
            val remainder = rotationAnim.value % 360f
            val target = if (remainder > 180f) 360f else 0f
            rotationAnim.snapTo(remainder)
            rotationAnim.animateTo(
                targetValue = target,
                animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
            )
            rotationAnim.snapTo(0f)
        }
    }

    val containerColor by animateColorAsState(
        targetValue = if (isRefreshing) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
        },
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "refresh_server_bg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (isRefreshing) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.primary
        },
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "refresh_server_fg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isRefreshing) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        },
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "refresh_server_border"
    )

    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = if (isRefreshing) 6.dp else 4.dp,
        shadowElevation = 3.dp,
        border = BorderStroke(1.2.dp, borderColor),
        modifier = Modifier
            .size(52.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .testTag("home_refresh_server_button")
            .semantics { contentDescription = "Обновить сервер" }
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Rounded.Sync,
                contentDescription = "Обновить сервер",
                tint = contentColor,
                modifier = Modifier
                    .size(24.dp)
                    .graphicsLayer { rotationZ = rotationAnim.value }
            )
        }
    }
}

@Composable
private fun HomeTopStatusHeader(
    connectionState: ConnectionState,
    compact: Boolean
) {
    val statusText by remember(connectionState) {
        derivedStateOf {
            when (connectionState) {
                is ConnectionState.Connected -> "Подключено"
                is ConnectionState.Connecting -> "Подключение…"
                is ConnectionState.Disconnecting -> "Отключение…"
                is ConnectionState.Error -> "Ошибка подключения"
                is ConnectionState.Disconnected -> "Отключено"
            }
        }
    }

    val statusDotColor = when (connectionState) {
        is ConnectionState.Connected -> MaterialTheme.colorScheme.secondary
        is ConnectionState.Connecting -> MaterialTheme.colorScheme.tertiary
        is ConnectionState.Error -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.outline
    }

    if (compact) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "WaveVPN",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
            StatusBadgePill(
                statusText = statusText,
                statusDotColor = statusDotColor,
                connectionState = connectionState
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "WaveVPN",
                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            StatusBadgePill(
                statusText = statusText,
                statusDotColor = statusDotColor,
                connectionState = connectionState
            )
        }
    }
}

@Composable
private fun StatusBadgePill(
    statusText: String,
    statusDotColor: androidx.compose.ui.graphics.Color,
    connectionState: ConnectionState
) {
    Surface(
        shape = WaveOrganicShapes.OrganicPill,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
        tonalElevation = 4.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(statusDotColor)
            )
            AnimatedContent(
                targetState = statusText,
                transitionSpec = {
                    fadeIn(tween(180, easing = FastOutSlowInEasing)) togetherWith
                        fadeOut(tween(120, easing = FastOutSlowInEasing))
                },
                label = "status_text"
            ) { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            if (connectionState is ConnectionState.Connected) {
                Text(
                    text = "•",
                    color = MaterialTheme.colorScheme.outline
                )
                Icon(
                    imageVector = Icons.Rounded.Timer,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
                ConnectedSessionTimerText(connectedSinceMs = connectionState.connectedSinceMs)
            }
        }
    }
}

/**
 * Isolated 1-second timer composable so periodic ticks never recompose HomeScreen or its Canvas layers.
 */
@Composable
private fun ConnectedSessionTimerText(connectedSinceMs: Long) {
    var elapsedSeconds by remember(connectedSinceMs) {
        mutableLongStateOf(((System.currentTimeMillis() - connectedSinceMs) / 1000L).coerceAtLeast(0L))
    }
    LaunchedEffect(connectedSinceMs) {
        while (true) {
            elapsedSeconds = ((System.currentTimeMillis() - connectedSinceMs) / 1000L).coerceAtLeast(0L)
            delay(1000L)
        }
    }
    Text(
        text = formatDuration(elapsedSeconds),
        style = MaterialTheme.typography.labelMedium.copy(fontFamily = WaveMonoFontFamily),
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun SelectedServerPillCard(
    uiState: HomeUiState,
    onClick: () -> Unit
) {
    val connected = uiState.connectionState as? ConnectionState.Connected
    val connecting = uiState.connectionState as? ConnectionState.Connecting

    val title: String
    val subtitle: String
    val badgeEmoji: String
    val pingMs: Long?

    when {
        connected != null -> {
            badgeEmoji = connected.server.flagEmoji
            title = connected.server.name
            pingMs = connected.server.latencyMs?.takeIf { it > 0L }
            val modePrefix = when (connected.mode) {
                SelectionMode.AUTO_FRANCE -> "Авто-Франция"
                SelectionMode.AUTO_COUNTRY -> {
                    val spec = AutoSelectCountries.findByCode(uiState.settings.autoCountryCode)
                    if (spec != null) "Авто-${spec.displayName}" else "Авто-выбор"
                }
                SelectionMode.AUTO_EXCEPT_MOSCOW -> "Без Москвы"
                SelectionMode.AUTO_GLOBAL -> "Авто-быстрый"
                SelectionMode.AUTO_CUSTOM -> {
                    val custom = uiState.settings.customAutoSelectGroups.firstOrNull {
                        it.id == uiState.settings.selectedCustomAutoId
                    }
                    custom?.name ?: "Свой автовыбор"
                }
                SelectionMode.MANUAL -> "Вручную"
            }
            subtitle = "$modePrefix • ${connected.server.protocolBadge}"
        }
        connecting != null -> {
            badgeEmoji = connecting.targetServer?.flagEmoji ?: "\uD83C\uDF0A"
            title = connecting.targetServer?.name ?: "Подбор сервера…"
            pingMs = connecting.targetServer?.latencyMs?.takeIf { it > 0L }
            subtitle = connecting.statusHint
        }
        uiState.settings.selectionMode == SelectionMode.AUTO_FRANCE -> {
            badgeEmoji = "\uD83C\uDDEB\uD83C\uDDF7"
            title = "Авто-Франция"
            pingMs = uiState.bestFrancePreview?.latencyMs?.takeIf { it > 0L }
            subtitle = when {
                uiState.bestFrancePreview != null -> "Выбран: ${uiState.bestFrancePreview.name}"
                uiState.totalServers == 0 -> "Добавьте подписку для подключения"
                else -> "FR-серверы не найдены • нажмите для выбора"
            }
        }
        uiState.settings.selectionMode == SelectionMode.AUTO_COUNTRY -> {
            val spec = AutoSelectCountries.findByCode(uiState.settings.autoCountryCode)
            val stat = uiState.countryAutoStats.firstOrNull {
                it.spec.countryCode.equals(uiState.settings.autoCountryCode, ignoreCase = true)
            }
            badgeEmoji = spec?.flagEmoji ?: "\uD83C\uDF0D"
            title = spec?.let { "Авто-${it.displayName}" } ?: "Авто-выбор страны"
            pingMs = stat?.bestServer?.latencyMs?.takeIf { it > 0L }
            subtitle = when {
                stat?.bestServer != null -> "Лучший: ${stat.bestServer.name}"
                stat != null && stat.count > 0 -> "Доступно узлов: ${stat.count}"
                else -> "Нет серверов для этой страны"
            }
        }
        uiState.settings.selectionMode == SelectionMode.AUTO_CUSTOM -> {
            val stat = uiState.customAutoStats.firstOrNull {
                it.group.id == uiState.settings.selectedCustomAutoId
            }
            badgeEmoji = stat?.bestServer?.flagEmoji ?: "🎯"
            title = stat?.group?.name ?: "Свой автовыбор"
            pingMs = stat?.bestServer?.latencyMs?.takeIf { it > 0L }
            subtitle = when {
                stat?.bestServer != null -> "Топ: ${stat.bestServer.name}"
                stat != null && stat.matchedCount > 0 -> "Доступно узлов: ${stat.matchedCount}"
                else -> "Нет доступных серверов"
            }
        }
        uiState.settings.selectionMode == SelectionMode.AUTO_EXCEPT_MOSCOW ||
            uiState.settings.selectionMode == SelectionMode.AUTO_GLOBAL -> {
            badgeEmoji = uiState.bestFastestNonMoscow?.flagEmoji ?: "⚡"
            title = "Самый быстрый (кроме Москвы)"
            pingMs = uiState.bestFastestNonMoscow?.latencyMs?.takeIf { it > 0L }
            subtitle = when {
                uiState.bestFastestNonMoscow != null -> "Топ: ${uiState.bestFastestNonMoscow.name}"
                uiState.totalServers == 0 -> "Добавьте подписку на вкладке «Серверы»"
                else -> "Доступно узлов: ${uiState.fastestNonMoscowCount}"
            }
        }
        else -> {
            val manual = uiState.manualServerPreview
            badgeEmoji = manual?.flagEmoji ?: "\uD83C\uDF10"
            title = manual?.name ?: "Выберите сервер"
            pingMs = manual?.latencyMs?.takeIf { it > 0L }
            subtitle = manual?.protocolBadge ?: "Нажмите, чтобы открыть список"
        }
    }

    Surface(
        shape = WaveOrganicShapes.ExpressiveCard,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
        tonalElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clip(WaveOrganicShapes.ExpressiveCard)
            .testTag("home_server_selector_card")
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Animated country flag badge pops in smoothly whenever server/country changes
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(WaveOrganicShapes.Squircle)
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = badgeEmoji,
                    transitionSpec = {
                        (scaleIn(
                            animationSpec = spring(
                                dampingRatio = 0.84f,
                                stiffness = 380f
                            ),
                            initialScale = 0.82f
                        ) + fadeIn(tween(180, easing = FastOutSlowInEasing))) togetherWith
                            (scaleOut(targetScale = 0.84f, animationSpec = tween(120)) + fadeOut(tween(120)))
                    },
                    label = "selected_server_flag"
                ) { flag ->
                    Text(
                        text = flag,
                        style = MaterialTheme.typography.headlineSmall
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                com.wavevpn.app.ui.components.AutoFitServerNameText(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxFontSize = 15.5.sp,
                    minFontSize = 12.5.sp,
                    maxExpandedLines = 2
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (pingMs != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = WaveOrganicShapes.OrganicPill,
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)
                ) {
                    Text(
                        text = "$pingMs мс",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = WaveMonoFontFamily,
                            fontWeight = FontWeight.Bold
                        ),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                    )
                }
            } else {
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = "Открыть серверы",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun formatDuration(totalSeconds: Long): String {
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%02d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
