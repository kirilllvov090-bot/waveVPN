package com.wavevpn.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wavevpn.app.ui.theme.WaveOrganicShapes
import kotlin.math.PI
import kotlin.math.sin

enum class BottomNavTab {
    HOME,
    SERVERS,
    SETTINGS
}

private val WaveIconYFactors = floatArrayOf(0.32f, 0.56f, 0.78f)

/**
 * Floating Material 3 Expressive organic bottom navigation.
 * Uses GPU graphicsLayer for all scale/rotation transforms and only animates the wave icon
 * while the Servers tab is active (zero idle background loops).
 */
@Composable
fun OrganicBottomBar(
    currentTab: BottomNavTab,
    onServersClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onHomeClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left: Серверы (animated wavy icon)
        OrganicNavButton(
            label = "Серверы",
            selected = currentTab == BottomNavTab.SERVERS,
            onClick = {
                if (currentTab == BottomNavTab.SERVERS) onHomeClick() else onServersClick()
            },
            testTag = "nav_servers_button",
            modifier = Modifier.weight(1f)
        ) { tint, selected ->
            AnimatedWaveNavIcon(tint = tint, isActive = selected)
        }

        // Center quick-return Wave orb when viewing Servers or Settings
        AnimatedVisibility(
            visible = currentTab != BottomNavTab.HOME,
            enter = expandHorizontally(
                animationSpec = tween(durationMillis = 200)
            ) + scaleIn(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium
                )
            ) + fadeIn(tween(180)),
            exit = shrinkHorizontally(
                animationSpec = tween(180)
            ) + scaleOut(tween(150)) + fadeOut(tween(150))
        ) {
            val homeInteraction = remember { MutableInteractionSource() }
            val homePressed by homeInteraction.collectIsPressedAsState()
            val homeScaleState = animateFloatAsState(
                targetValue = if (homePressed) 0.90f else 1f,
                animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
                label = "home_orb_scale"
            )
            Surface(
                shape = WaveOrganicShapes.Squircle,
                color = MaterialTheme.colorScheme.primary,
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .size(50.dp)
                    .graphicsLayer {
                        val s = homeScaleState.value
                        scaleX = s
                        scaleY = s
                    }
                    .testTag("nav_home_orb")
                    .clickable(
                        interactionSource = homeInteraction,
                        indication = null,
                        role = Role.Button,
                        onClick = onHomeClick
                    )
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Waves,
                        contentDescription = "Главная",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }

        // Right: Настройки (smoothly rotating gear)
        OrganicNavButton(
            label = "Настройки",
            selected = currentTab == BottomNavTab.SETTINGS,
            onClick = {
                if (currentTab == BottomNavTab.SETTINGS) onHomeClick() else onSettingsClick()
            },
            testTag = "nav_settings_button",
            modifier = Modifier.weight(1f)
        ) { tint, selected ->
            val gearAngleState = animateFloatAsState(
                targetValue = if (selected) 90f else 0f,
                animationSpec = spring(
                    dampingRatio = 0.84f,
                    stiffness = 340f
                ),
                label = "gear_rotation"
            )
            Icon(
                imageVector = Icons.Rounded.Settings,
                contentDescription = "Настройки",
                tint = tint,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer { rotationZ = gearAngleState.value }
            )
        }
    }
}

@Composable
private fun OrganicNavButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    icon: @Composable (tint: Color, selected: Boolean) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val scaleState = animateFloatAsState(
        targetValue = when {
            isPressed -> 0.95f
            selected -> 1.015f
            else -> 1f
        },
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 400f),
        label = "nav_btn_scale"
    )

    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
        },
        animationSpec = tween(220),
        label = "nav_bg"
    )

    val contentColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = tween(220),
        label = "nav_fg"
    )

    Surface(
        shape = WaveOrganicShapes.OrganicPill,
        color = containerColor,
        tonalElevation = if (selected) 8.dp else 3.dp,
        shadowElevation = if (selected) 6.dp else 2.dp,
        modifier = modifier
            .height(56.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(WaveOrganicShapes.OrganicPill)
            .testTag(testTag)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Tab,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                        else Color.Transparent
                    ),
                contentAlignment = Alignment.Center
            ) {
                icon(contentColor, selected)
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold
                ),
                color = contentColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Custom wavy icon for the "Серверы" button drawn with Path.cubicTo.
 * Only runs an infinite animation when [isActive] is true, and reads phase inside DrawScope.
 */
@Composable
private fun AnimatedWaveNavIcon(
    tint: Color,
    isActive: Boolean,
    modifier: Modifier = Modifier
) {
    val reducedAnimations = com.wavevpn.app.ui.theme.LocalReducedAnimations.current
    val phaseAnim = remember { Animatable(0.5f) }
    LaunchedEffect(isActive, reducedAnimations) {
        if (isActive && !reducedAnimations) {
            val twoPi = (2.0 * PI).toFloat()
            phaseAnim.snapTo(0.5f)
            phaseAnim.animateTo(
                targetValue = 0.5f + twoPi,
                animationSpec = tween(durationMillis = 650, easing = LinearEasing)
            )
            phaseAnim.snapTo(0.5f)
        } else {
            phaseAnim.snapTo(0.5f)
        }
    }
    val path = remember { Path() }
    val density = LocalDensity.current
    val waveStroke = remember(density) {
        Stroke(width = with(density) { 2.2.dp.toPx() }, cap = StrokeCap.Round)
    }

    Canvas(modifier = modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val phase = phaseAnim.value
        val amp = if (isActive) h * 0.13f else h * 0.09f

        for (idx in WaveIconYFactors.indices) {
            val yFactor = WaveIconYFactors[idx]
            path.reset()
            val yBase = h * yFactor
            val pShift = phase + idx * 1.15f
            val x0 = w * 0.10f
            val x1 = w * 0.36f
            val x2 = w * 0.64f
            val x3 = w * 0.90f

            val y0 = yBase + sin(pShift) * amp
            val y1 = yBase + sin(pShift + 1.5f) * amp
            val y2 = yBase + sin(pShift + 3.0f) * amp
            val y3 = yBase + sin(pShift + 4.5f) * amp

            path.moveTo(x0, y0)
            path.cubicTo(x1, y1, x2, y2, x3, y3)

            drawPath(
                path = path,
                color = tint.copy(alpha = 1f - idx * 0.16f),
                style = waveStroke
            )
        }
    }
}
