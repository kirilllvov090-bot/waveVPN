package com.wavevpn.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wavevpn.app.ui.theme.WaveOrganicShapes

/**
 * Material 3 Expressive animated Squircle refresh button.
 * Only spawns infinite animations while [isRefreshing] is true (zero idle CPU/GPU overhead)
 * and applies scale/rotation via GPU graphicsLayer.
 */
@Composable
fun ExpressiveRefreshIconButton(
    isRefreshing: Boolean,
    onClick: () -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    testTag: String = "expressive_refresh_icon_button"
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val tertiary = MaterialTheme.colorScheme.tertiary

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    var tapCount by remember { mutableIntStateOf(0) }

    val pressScaleState = animateFloatAsState(
        targetValue = when {
            isPressed -> 0.86f
            isRefreshing -> 1.06f
            else -> 1f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "refresh_icon_scale"
    )

    val tapImpulseRotationState = animateFloatAsState(
        targetValue = tapCount * 360f,
        animationSpec = spring(
            dampingRatio = 0.65f,
            stiffness = Spring.StiffnessLow
        ),
        label = "refresh_tap_spin"
    )

    var continuousSpinState: State<Float>? = null
    var glowPulseState: State<Float>? = null
    if (isRefreshing) {
        val infinite = rememberInfiniteTransition(label = "refresh_icon_infinite")
        continuousSpinState = infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1050, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "refresh_spin"
        )
        glowPulseState = infinite.animateFloat(
            initialValue = 0.78f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "refresh_glow"
        )
    }

    val containerColor by animateColorAsState(
        targetValue = if (isRefreshing) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.75f)
        },
        animationSpec = tween(240),
        label = "refresh_container_bg"
    )

    val iconTint by animateColorAsState(
        targetValue = if (isRefreshing) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSecondaryContainer
        },
        animationSpec = tween(240),
        label = "refresh_icon_tint"
    )

    Box(
        modifier = modifier
            .size(48.dp)
            .graphicsLayer {
                val s = pressScaleState.value
                scaleX = s
                scaleY = s
            }
            .testTag(testTag)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = !isRefreshing,
                role = Role.Button,
                onClick = {
                    tapCount++
                    onClick()
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        // Organic glowing orbital sweep ring cached once and rotated purely on GPU graphicsLayer
        if (isRefreshing && continuousSpinState != null && glowPulseState != null) {
            val spin = continuousSpinState
            val pulse = glowPulseState
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        rotationZ = spin.value
                        alpha = pulse.value
                    }
                    .drawWithCache {
                        val strokeWidth = 2.6.dp.toPx()
                        val pad = strokeWidth / 2f + 1.dp.toPx()
                        val ringStroke = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                        val ringBrush = Brush.sweepGradient(
                            colors = listOf(
                                primary,
                                secondary,
                                tertiary,
                                primary.copy(alpha = 0.15f)
                            ),
                            center = Offset(size.width / 2f, size.height / 2f)
                        )
                        val arcTopLeft = Offset(pad, pad)
                        val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
                        onDrawBehind {
                            drawArc(
                                brush = ringBrush,
                                startAngle = 0f,
                                sweepAngle = 265f,
                                useCenter = false,
                                topLeft = arcTopLeft,
                                size = arcSize,
                                style = ringStroke
                            )
                        }
                    }
            )
        }

        Surface(
            shape = WaveOrganicShapes.Squircle,
            color = containerColor,
            tonalElevation = if (isRefreshing) 6.dp else 2.dp,
            modifier = Modifier.size(40.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Sync,
                    contentDescription = contentDescription,
                    tint = iconTint,
                    modifier = Modifier
                        .size(22.dp)
                        .graphicsLayer {
                            rotationZ = continuousSpinState?.value ?: tapImpulseRotationState.value
                        }
                )
            }
        }
    }
}

/**
 * Full-width or compact Material 3 Expressive animated pill button for refreshing subscriptions.
 * Only runs infinite spin while [isRefreshing] is true.
 */
@Composable
fun ExpressiveRefreshPillButton(
    isRefreshing: Boolean,
    label: String,
    refreshingLabel: String = "Обновление…",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String = "expressive_refresh_pill_button"
) {
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val tertiary = MaterialTheme.colorScheme.tertiary

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    var tapCount by remember { mutableIntStateOf(0) }

    val scaleState = animateFloatAsState(
        targetValue = when {
            isPressed -> 0.93f
            isRefreshing -> 1.02f
            else -> 1f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "pill_refresh_scale"
    )

    val tapSpinState = animateFloatAsState(
        targetValue = tapCount * 360f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessLow),
        label = "pill_tap_spin"
    )

    val spinAngleState: State<Float>? = if (isRefreshing) {
        val infinite = rememberInfiniteTransition(label = "pill_refresh_infinite")
        infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "pill_spin"
        )
    } else {
        null
    }

    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val secondaryContainer = MaterialTheme.colorScheme.secondaryContainer
    val bgBrush = remember(isRefreshing, primary, secondary, tertiary, primaryContainer, secondaryContainer) {
        if (isRefreshing) {
            Brush.horizontalGradient(
                colors = listOf(
                    primary.copy(alpha = 0.92f),
                    secondary.copy(alpha = 0.92f),
                    tertiary.copy(alpha = 0.85f)
                )
            )
        } else {
            Brush.horizontalGradient(
                colors = listOf(primaryContainer, secondaryContainer)
            )
        }
    }

    val contentTint by animateColorAsState(
        targetValue = if (isRefreshing) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        },
        animationSpec = tween(220),
        label = "pill_fg"
    )

    Surface(
        shape = WaveOrganicShapes.OrganicPill,
        tonalElevation = if (isRefreshing) 8.dp else 4.dp,
        shadowElevation = if (isRefreshing) 6.dp else 2.dp,
        modifier = modifier
            .height(48.dp)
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
                enabled = !isRefreshing,
                role = Role.Button,
                onClick = {
                    tapCount++
                    onClick()
                }
            )
    ) {
        Row(
            modifier = Modifier
                .background(bgBrush)
                .padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Sync,
                contentDescription = label,
                tint = contentTint,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer {
                        rotationZ = spinAngleState?.value ?: tapSpinState.value
                    }
            )
            Spacer(modifier = Modifier.width(8.dp))
            AnimatedContent(
                targetState = if (isRefreshing) refreshingLabel else label,
                label = "refresh_pill_label"
            ) { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = contentTint,
                    maxLines = 1
                )
            }
        }
    }
}
