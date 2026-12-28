package com.wavevpn.app.ui.screens.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wavevpn.app.domain.model.SelectionMode
import com.wavevpn.app.domain.model.ServerNode
import com.wavevpn.app.ui.components.RainbowGradientStarIcon
import com.wavevpn.app.ui.theme.WaveMonoFontFamily
import com.wavevpn.app.ui.theme.WaveOrganicShapes
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

enum class HomeSheetType {
    AUTO_SELECT,
    FAVORITES,
    FAVORITES_2
}

/**
 * Compact Material 3 Expressive bottom sheet (~half screen) for Home Auto-Select & Favorites.
 * - Slides smoothly from bottom with spring motion.
 * - Features a signature wavy Canvas drag handle at top.
 * - Vertical drag-to-close is bound EXCLUSIVELY to the top handle/header strip so scrolling
 *   the internal LazyColumn NEVER accidentally dismisses the sheet.
 */
@Composable
fun HomeCompactBottomSheet(
    activeSheet: HomeSheetType?,
    sheetHeight: Dp,
    uiState: HomeUiState,
    onDismiss: () -> Unit,
    onSelectFastestNonMoscow: () -> Unit,
    onSelectAutoCountry: (countryCode: String) -> Unit,
    onSelectCustomAutoGroup: (groupId: String) -> Unit,
    onSelectFavoriteServer: (ServerNode) -> Unit,
    onToggleFavorite: (ServerNode) -> Unit,
    onToggleFavorite2: (ServerNode) -> Unit,
    modifier: Modifier = Modifier
) {
    // Keep last non-null sheet type during exit transition so content doesn't blink blank
    var renderedSheet by remember { mutableStateOf(activeSheet ?: HomeSheetType.AUTO_SELECT) }
    LaunchedEffect(activeSheet) {
        if (activeSheet != null) renderedSheet = activeSheet
    }

    val dragOffsetPx = remember { Animatable(0f) }
    val coroutineScope = rememberCoroutineScope()
    val dismissThresholdPx = with(LocalDensity.current) { 72.dp.toPx() }

    LaunchedEffect(activeSheet) {
        if (activeSheet != null) {
            dragOffsetPx.snapTo(0f)
        }
    }

    AnimatedVisibility(
        visible = activeSheet != null,
        enter = slideInVertically(
            animationSpec = spring(
                dampingRatio = 0.86f,
                stiffness = 360f
            ),
            initialOffsetY = { it }
        ) + fadeIn(tween(190, easing = FastOutSlowInEasing)),
        exit = slideOutVertically(
            animationSpec = tween(durationMillis = 210, easing = FastOutSlowInEasing),
            targetOffsetY = { it }
        ) + fadeOut(tween(150, easing = FastOutSlowInEasing)),
        modifier = modifier
    ) {
        val sheetShape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    translationY = dragOffsetPx.value.coerceAtLeast(0f)
                },
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                shape = sheetShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
                tonalElevation = 10.dp,
                shadowElevation = 14.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .height(sheetHeight)
                    .border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.30f),
                                Color.Transparent
                            )
                        ),
                        shape = sheetShape
                    )
                    .testTag("home_compact_bottom_sheet")
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Drag-to-close zone: ONLY this top wavy handle + title strip closes on drag down!
                    // Scrolling the LazyColumn below will NEVER dismiss the sheet.
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(onDismiss) {
                                detectVerticalDragGestures(
                                    onDragEnd = {
                                        coroutineScope.launch {
                                            if (dragOffsetPx.value >= dismissThresholdPx) {
                                                onDismiss()
                                                dragOffsetPx.snapTo(0f)
                                            } else {
                                                dragOffsetPx.animateTo(
                                                    targetValue = 0f,
                                                    animationSpec = spring(
                                                        dampingRatio = 0.86f,
                                                        stiffness = 380f
                                                    )
                                                )
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        coroutineScope.launch {
                                            dragOffsetPx.animateTo(
                                                targetValue = 0f,
                                                animationSpec = spring(
                                                    dampingRatio = 0.86f,
                                                    stiffness = 380f
                                                )
                                            )
                                        }
                                    },
                                    onVerticalDrag = { _, dragAmount ->
                                        coroutineScope.launch {
                                            val next = (dragOffsetPx.value + dragAmount).coerceAtLeast(0f)
                                            dragOffsetPx.snapTo(next)
                                        }
                                    }
                                )
                            }
                            .padding(top = 10.dp, bottom = 10.dp)
                            .testTag("home_sheet_drag_handle_zone"),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        WavyDragHandle(
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                            dragProgressProvider = { (dragOffsetPx.value / dismissThresholdPx).coerceIn(0f, 1f) }
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            AnimatedContent(
                                targetState = renderedSheet,
                                transitionSpec = {
                                    fadeIn(tween(180)) togetherWith fadeOut(tween(120))
                                },
                                label = "sheet_header_title"
                            ) { sheet ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (sheet) {
                                        HomeSheetType.FAVORITES -> Icon(
                                            imageVector = Icons.Rounded.Star,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.tertiary,
                                            modifier = Modifier.size(22.dp)
                                        )
                                        HomeSheetType.FAVORITES_2 -> RainbowGradientStarIcon(
                                            size = 22.dp,
                                            filled = true
                                        )
                                        HomeSheetType.AUTO_SELECT -> Icon(
                                            imageVector = Icons.Rounded.Bolt,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Text(
                                        text = when (sheet) {
                                            HomeSheetType.AUTO_SELECT -> "Авто-выбор сервера"
                                            HomeSheetType.FAVORITES -> "Избранное"
                                            HomeSheetType.FAVORITES_2 -> "Избранное 2"
                                        },
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }

                            val headerBadgeCount = when (renderedSheet) {
                                HomeSheetType.FAVORITES -> uiState.favoriteServers.size
                                HomeSheetType.FAVORITES_2 -> uiState.favorite2Servers.size
                                HomeSheetType.AUTO_SELECT -> 0
                            }
                            if (headerBadgeCount > 0) {
                                Surface(
                                    shape = WaveOrganicShapes.OrganicPill,
                                    color = MaterialTheme.colorScheme.tertiaryContainer
                                ) {
                                    Text(
                                        text = "$headerBadgeCount",
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontFamily = WaveMonoFontFamily,
                                            fontWeight = FontWeight.Bold
                                        ),
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }

                    // Smooth switching between Auto-Select, Favorites, and Favorites 2 menus
                    AnimatedContent(
                        targetState = renderedSheet,
                        transitionSpec = {
                            fadeIn(tween(200)) togetherWith fadeOut(tween(140))
                        },
                        modifier = Modifier.weight(1f),
                        label = "sheet_body_switch"
                    ) { sheet ->
                        when (sheet) {
                            HomeSheetType.AUTO_SELECT -> AutoSelectSheetContent(
                                uiState = uiState,
                                onSelectFastestNonMoscow = onSelectFastestNonMoscow,
                                onSelectAutoCountry = onSelectAutoCountry,
                                onSelectCustomAutoGroup = onSelectCustomAutoGroup
                            )
                            HomeSheetType.FAVORITES -> FavoritesSheetContent(
                                favoriteServers = uiState.favoriteServers,
                                highlightedServerId = uiState.highlightedServerId,
                                isSecondFolder = false,
                                onSelectServer = onSelectFavoriteServer,
                                onToggleFavorite = onToggleFavorite
                            )
                            HomeSheetType.FAVORITES_2 -> FavoritesSheetContent(
                                favoriteServers = uiState.favorite2Servers,
                                highlightedServerId = uiState.highlightedServerId,
                                isSecondFolder = true,
                                onSelectServer = onSelectFavoriteServer,
                                onToggleFavorite = onToggleFavorite2
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Expressive wavy drag handle drawn with a lightweight sculpted cubic-Bézier wave stroke.
 * Avoids idle infinite animation loops so scrolling inside the bottom sheet stays silky-smooth.
 */
@Composable
private fun WavyDragHandle(
    tint: Color,
    dragProgressProvider: () -> Float,
    modifier: Modifier = Modifier
) {
    if (com.wavevpn.app.ui.theme.LocalReducedAnimations.current) {
        Box(
            modifier = modifier
                .size(width = 48.dp, height = 5.dp)
                .clip(WaveOrganicShapes.OrganicPill)
                .background(tint)
                .semantics { contentDescription = "Потяните вниз, чтобы закрыть меню" }
        )
        return
    }
    val path = remember { Path() }
    val density = LocalDensity.current
    val handleStroke = remember(density) {
        Stroke(width = with(density) { 3.2.dp.toPx() }, cap = StrokeCap.Round)
    }

    Canvas(
        modifier = modifier
            .size(width = 64.dp, height = 12.dp)
            .semantics { contentDescription = "Потяните вниз, чтобы закрыть меню" }
    ) {
        path.reset()
        val dragProgress = dragProgressProvider()
        val w = size.width
        val cy = size.height / 2f
        val amp = (size.height * 0.24f) * (1f - dragProgress * 0.5f)
        val segments = 4
        val startX = 4f
        val span = (w - 8f)
        val stepX = span / segments

        var prevX = startX
        var prevY = cy
        path.moveTo(prevX, prevY)

        for (i in 1..segments) {
            val x = startX + stepX * i
            val peak = if (i % 2 == 1) -amp else amp
            val ctrlX1 = prevX + stepX * 0.38f
            val ctrlX2 = x - stepX * 0.38f
            path.cubicTo(ctrlX1, cy + peak, ctrlX2, cy + peak, x, cy)
            prevX = x
            prevY = cy
        }

        drawPath(
            path = path,
            color = tint,
            style = handleStroke
        )
    }
}

@Composable
private fun AutoSelectSheetContent(
    uiState: HomeUiState,
    onSelectFastestNonMoscow: () -> Unit,
    onSelectAutoCountry: (String) -> Unit,
    onSelectCustomAutoGroup: (String) -> Unit
) {
    val isFastestSelected = uiState.settings.selectionMode == SelectionMode.AUTO_GLOBAL ||
        uiState.settings.selectionMode == SelectionMode.AUTO_EXCEPT_MOSCOW

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("home_auto_select_list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. Fastest of all servers (always excluding Moscow!)
        item(key = "auto_fastest_all") {
            val hasAny = uiState.fastestNonMoscowCount > 0
            val pingHint = uiState.bestFastestNonMoscow?.latencyMs?.takeIf { it > 0 }?.let { " • ~${it} мс" } ?: ""
            AutoSelectOptionCard(
                leadingEmoji = "⚡",
                title = "Самый быстрый",
                subtitle = if (hasAny) {
                    "Все серверы (кроме Москвы) • ${uiState.fastestNonMoscowCount}$pingHint"
                } else {
                    "Нет серверов"
                },
                rightFlag = "⚡",
                isSelected = isFastestSelected && hasAny,
                enabled = hasAny,
                testTag = "sheet_auto_fastest_card",
                onClick = onSelectFastestNonMoscow
            )
        }

        // 2. Extensible country list (FR, NL, DE, + any future 1-line country in AutoSelectCountries.supported)
        items(
            items = uiState.countryAutoStats,
            key = { "auto_country_${it.spec.countryCode}" }
        ) { stat ->
            val hasServers = stat.count > 0
            val isSelected = when (uiState.settings.selectionMode) {
                SelectionMode.AUTO_FRANCE -> stat.spec.countryCode.equals("FR", ignoreCase = true)
                SelectionMode.AUTO_COUNTRY -> uiState.settings.autoCountryCode.equals(stat.spec.countryCode, ignoreCase = true)
                else -> false
            }
            val pingHint = stat.bestServer?.latencyMs?.takeIf { it > 0 }?.let { " • ~${it} мс" } ?: ""
            AutoSelectOptionCard(
                leadingEmoji = stat.spec.flagEmoji,
                title = stat.spec.displayName,
                subtitle = if (hasServers) {
                    "Серверов: ${stat.count}$pingHint"
                } else {
                    "Нет серверов"
                },
                rightFlag = stat.spec.flagEmoji,
                isSelected = isSelected && hasServers,
                enabled = hasServers,
                testTag = "sheet_auto_country_${stat.spec.countryCode.lowercase()}",
                onClick = { onSelectAutoCountry(stat.spec.countryCode) }
            )
        }

        // 3. User-created custom auto-select presets from Settings
        if (uiState.customAutoStats.isNotEmpty()) {
            item(key = "custom_auto_header") {
                Text(
                    text = "Мои автовыборы",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, start = 4.dp)
                )
            }
            items(
                items = uiState.customAutoStats,
                key = { "auto_custom_${it.group.id}" }
            ) { stat ->
                val hasServers = stat.matchedCount > 0
                val isSelected = uiState.settings.selectionMode == SelectionMode.AUTO_CUSTOM &&
                    uiState.settings.selectedCustomAutoId == stat.group.id
                val pingHint = stat.bestServer?.latencyMs?.takeIf { it > 0 }?.let { " • ~${it} мс" } ?: ""
                AutoSelectOptionCard(
                    leadingEmoji = stat.bestServer?.flagEmoji ?: "🎯",
                    title = stat.group.name,
                    subtitle = if (hasServers) {
                        "Серверов: ${stat.matchedCount}$pingHint"
                    } else {
                        "Нет доступных серверов"
                    },
                    rightFlag = "⚡",
                    isSelected = isSelected && hasServers,
                    enabled = hasServers,
                    testTag = "sheet_auto_custom_${stat.group.id}",
                    onClick = { onSelectCustomAutoGroup(stat.group.id) }
                )
            }
        }

        // Extra bottom spacer for system navigation bar clearance
        item(key = "auto_nav_spacer") {
            Spacer(modifier = Modifier.navigationBarsPadding())
        }
    }
}

@Composable
private fun AutoSelectOptionCard(
    leadingEmoji: String,
    title: String,
    subtitle: String,
    rightFlag: String,
    isSelected: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    val containerColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f)
        isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
        else -> MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f)
    }
    val borderColor = when {
        !enabled -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
        isSelected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
    }

    Surface(
        shape = WaveOrganicShapes.ExpressiveCard,
        color = containerColor,
        tonalElevation = if (isSelected) 5.dp else 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.62f)
            .border(
                width = if (isSelected) 1.8.dp else 1.dp,
                color = borderColor,
                shape = WaveOrganicShapes.ExpressiveCard
            )
            .clip(WaveOrganicShapes.ExpressiveCard)
            .testTag(testTag)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(WaveOrganicShapes.Squircle)
                    .background(
                        if (isSelected) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.75f)
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(text = leadingEmoji, style = MaterialTheme.typography.titleLarge)
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    com.wavevpn.app.ui.components.AutoFitServerNameText(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxFontSize = 14.5.sp,
                        minFontSize = 12.2.sp,
                        maxExpandedLines = 2,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isSelected) {
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = "Выбрано",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Right pill showing country flag + "автовыбор" (or "нет" if unavailable)
            Surface(
                shape = WaveOrganicShapes.OrganicPill,
                color = if (enabled) {
                    if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                }
            ) {
                Text(
                    text = if (enabled) "$rightFlag автовыбор" else "Нет серверов",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (enabled) {
                        if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
private fun FavoritesSheetContent(
    favoriteServers: List<ServerNode>,
    highlightedServerId: String?,
    isSecondFolder: Boolean,
    onSelectServer: (ServerNode) -> Unit,
    onToggleFavorite: (ServerNode) -> Unit
) {
    if (favoriteServers.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp)
                .padding(bottom = 90.dp)
                .testTag(if (isSecondFolder) "home_favorites2_empty_state" else "home_favorites_empty_state"),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(WaveOrganicShapes.Squircle)
                        .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)),
                    contentAlignment = Alignment.Center
                ) {
                    if (isSecondFolder) {
                        RainbowGradientStarIcon(
                            size = 32.dp,
                            filled = true
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.StarOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }
                Text(
                    text = if (isSecondFolder) {
                        "Здесь пока нет серверов"
                    } else {
                        "Пока нет избранных серверов"
                    },
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = if (isSecondFolder) {
                        "Здесь пока нет серверов. Добавьте самые нужные серверы из списка"
                    } else {
                        "Отметьте нужные серверы звёздочкой ★ на вкладке «Серверы» — они появятся здесь"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag(if (isSecondFolder) "home_favorites2_list" else "home_favorites_list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(
            items = favoriteServers,
            key = { (if (isSecondFolder) "home_fav2_" else "home_fav_") + it.id },
            contentType = { "fav_server_row" }
        ) { server ->
            val isActive = server.id == highlightedServerId
            FavoriteServerSheetCard(
                server = server,
                isActive = isActive,
                isSecondFolder = isSecondFolder,
                onClick = { onSelectServer(server) },
                onUnstar = { onToggleFavorite(server) }
            )
        }

        item(key = if (isSecondFolder) "fav2_nav_spacer" else "fav_nav_spacer") {
            Spacer(modifier = Modifier.navigationBarsPadding())
        }
    }
}

@Composable
private fun FavoriteServerSheetCard(
    server: ServerNode,
    isActive: Boolean,
    isSecondFolder: Boolean,
    onClick: () -> Unit,
    onUnstar: () -> Unit
) {
    Surface(
        shape = WaveOrganicShapes.ExpressiveCard,
        color = if (isActive) {
            MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.62f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f)
        },
        tonalElevation = if (isActive) 5.dp else 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (isActive) 1.8.dp else 1.dp,
                color = if (isActive) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                shape = WaveOrganicShapes.ExpressiveCard
            )
            .clip(WaveOrganicShapes.ExpressiveCard)
            .testTag("sheet_favorite_server_${server.id}")
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(WaveOrganicShapes.Squircle)
                    .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Text(text = server.flagEmoji, style = MaterialTheme.typography.titleLarge)
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                com.wavevpn.app.ui.components.AutoFitServerNameText(
                    text = server.name,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxFontSize = 14.5.sp,
                    minFontSize = 12.2.sp,
                    maxExpandedLines = 3
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = server.protocolBadge,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            server.latencyMs?.takeIf { it > 0L }?.let { ms ->
                Surface(
                    shape = WaveOrganicShapes.OrganicPill,
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f)
                ) {
                    Text(
                        text = "$ms мс",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = WaveMonoFontFamily,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            IconButton(
                onClick = onUnstar,
                modifier = Modifier.testTag(
                    if (isSecondFolder) "sheet_unstar2_${server.id}" else "sheet_unstar_${server.id}"
                )
            ) {
                if (isSecondFolder) {
                    RainbowGradientStarIcon(
                        size = 22.dp,
                        filled = true,
                        modifier = Modifier.semantics { contentDescription = "Убрать из второго избранного" }
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Star,
                        contentDescription = "Убрать из избранного",
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }
}
