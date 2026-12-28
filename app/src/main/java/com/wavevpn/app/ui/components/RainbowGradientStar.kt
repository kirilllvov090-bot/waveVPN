package com.wavevpn.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wavevpn.app.ui.theme.WaveMonoFontFamily
import com.wavevpn.app.ui.theme.WaveOrganicShapes
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// Exact 5-point rainbow palette matching the reference star:
// Top (-90°): Coral Red -> Top-Right (-18°): Hot Magenta/Pink ->
// Bottom-Right (+54°): Electric Royal Blue/Cyan -> Bottom-Left (+126°): Vivid Emerald Green ->
// Top-Left (+198°): Sunny Golden Yellow -> back to Coral Red.
private val StarRedTop = Color(0xFFFF4B5C)
private val StarRoseMid = Color(0xFFF6388C)
private val StarMagentaRight = Color(0xFFEA3AB8)
private val StarVioletMid = Color(0xFF8B5CF6)
private val StarBlueBottomRight = Color(0xFF2188FF)
private val StarCyanBottom = Color(0xFF00B8F5)
private val StarTealValley = Color(0xFF00CFA2)
private val StarGreenBottomLeft = Color(0xFF22D85A)
private val StarLimeMid = Color(0xFF8CE62E)
private val StarYellowLeft = Color(0xFFFFD60A)
private val StarOrangeMid = Color(0xFFFF8C2B)

private val StarSweepColorStops = arrayOf(
    0.00f to StarRedTop,
    0.09f to StarRoseMid,
    0.19f to StarMagentaRight,
    0.29f to StarVioletMid,
    0.39f to StarBlueBottomRight,
    0.46f to StarCyanBottom,
    0.52f to StarTealValley,
    0.61f to StarGreenBottomLeft,
    0.70f to StarLimeMid,
    0.80f to StarYellowLeft,
    0.90f to StarOrangeMid,
    1.00f to StarRedTop
)

private val StarOutlineSweepColorStops = StarSweepColorStops
    .map { (stop, c) -> stop to c.copy(alpha = 0.72f) }
    .toTypedArray()

private val StarArmSpecs = arrayOf(
    -90.0 to StarRedTop,
    -18.0 to StarMagentaRight,
    54.0 to StarBlueBottomRight,
    126.0 to StarGreenBottomLeft,
    198.0 to StarYellowLeft
)

private val StarVertexCos = FloatArray(10) { i -> cos(-PI / 2.0 + i * (PI / 5.0)).toFloat() }
private val StarVertexSin = FloatArray(10) { i -> sin(-PI / 2.0 + i * (PI / 5.0)).toFloat() }

/**
 * Plump, smoothly rounded 5-pointed rainbow gradient star matching the reference design.
 * Uses [drawWithCache] so all Paths and Skia gradient shaders are built ONCE per size/state,
 * making HomeScreen and LazyColumn server rows scroll smoothly even on low-end devices.
 */
@Composable
fun RainbowGradientStarIcon(
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
    filled: Boolean = true,
    useRainbowOutline: Boolean = false,
    outlineColor: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
) {
    Spacer(
        modifier = modifier
            .size(size)
            .drawWithCache {
                val side = minOf(this.size.width, this.size.height)
                val cx = this.size.width / 2f
                // Slight downward optical shift so a 5-pointed star looks visually centered in a circle
                val cy = this.size.height / 2f + side * 0.042f
                val outerRadius = side * (if (filled) 0.475f else 0.435f)
                val innerRadius = outerRadius * 0.515f
                val starCenter = Offset(cx, cy)

                val starPath = Path()
                buildRoundedFivePointStarPath(
                    path = starPath,
                    cx = cx,
                    cy = cy,
                    outerRadius = outerRadius,
                    innerRadius = innerRadius
                )

                if (filled) {
                    val sweepBrush = Brush.sweepGradient(
                        colorStops = StarSweepColorStops,
                        center = starCenter
                    )
                    // Compact list icons (<= 26.dp): 1 cached GPU draw call instead of clipPath + 7 radial passes
                    if (size <= 26.dp) {
                        onDrawBehind {
                            rotate(degrees = -90f, pivot = starCenter) {
                                drawPath(
                                    path = starPath,
                                    brush = sweepBrush
                                )
                            }
                        }
                    } else {
                        val washRadius = outerRadius * 0.86f
                        val washOffset = outerRadius * 0.56f
                        val armWashes = StarArmSpecs.map { (angleDeg, armColor) ->
                            val rad = angleDeg * (PI / 180.0)
                            val tipCenter = Offset(
                                x = cx + (cos(rad) * washOffset).toFloat(),
                                y = cy + (sin(rad) * washOffset).toFloat()
                            )
                            tipCenter to Brush.radialGradient(
                                colorStops = arrayOf(
                                    0.00f to armColor.copy(alpha = 0.62f),
                                    0.55f to armColor.copy(alpha = 0.24f),
                                    1.00f to armColor.copy(alpha = 0.0f)
                                ),
                                center = tipCenter,
                                radius = washRadius
                            )
                        }
                        val centerVeilRadius = outerRadius * 0.42f
                        val centerVeilBrush = Brush.radialGradient(
                            colorStops = arrayOf(
                                0.00f to Color(0xFFFF88B8).copy(alpha = 0.24f),
                                0.45f to Color(0xFF9C7CF8).copy(alpha = 0.12f),
                                1.00f to Color.Transparent
                            ),
                            center = starCenter,
                            radius = centerVeilRadius
                        )

                        onDrawBehind {
                            clipPath(starPath) {
                                rotate(degrees = -90f, pivot = starCenter) {
                                    drawRect(brush = sweepBrush)
                                }
                                for (i in armWashes.indices) {
                                    val (tipCenter, brush) = armWashes[i]
                                    drawCircle(
                                        brush = brush,
                                        radius = washRadius,
                                        center = tipCenter
                                    )
                                }
                                drawCircle(
                                    brush = centerVeilBrush,
                                    radius = centerVeilRadius,
                                    center = starCenter
                                )
                            }
                        }
                    }
                } else {
                    val strokeWidth = (side * 0.09f).coerceAtLeast(1.8.dp.toPx())
                    val strokeStyle = Stroke(
                        width = strokeWidth,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                    if (useRainbowOutline) {
                        val outlineBrush = Brush.sweepGradient(
                            colorStops = StarOutlineSweepColorStops,
                            center = starCenter
                        )
                        onDrawBehind {
                            rotate(degrees = -90f, pivot = starCenter) {
                                drawPath(
                                    path = starPath,
                                    brush = outlineBrush,
                                    style = strokeStyle
                                )
                            }
                        }
                    } else {
                        onDrawBehind {
                            drawPath(
                                path = starPath,
                                color = outlineColor,
                                style = strokeStyle
                            )
                        }
                    }
                }
            }
    )
}

/**
 * Builds a plump, softly rounded 5-pointed star using quadratic Bézier corners at every outer tip
 * and inner valley.
 */
private fun buildRoundedFivePointStarPath(
    path: Path,
    cx: Float,
    cy: Float,
    outerRadius: Float,
    innerRadius: Float
) {
    path.reset()
    val pointCount = 10
    val vx = FloatArray(pointCount)
    val vy = FloatArray(pointCount)

    for (i in 0 until pointCount) {
        val radius = if (i % 2 == 0) outerRadius else innerRadius
        vx[i] = cx + StarVertexCos[i] * radius
        vy[i] = cy + StarVertexSin[i] * radius
    }

    val outerRound = 0.31f
    val innerRound = 0.24f

    fun startX(i: Int): Float {
        val prev = (i + pointCount - 1) % pointCount
        val t = if (i % 2 == 0) outerRound else innerRound
        return vx[i] + (vx[prev] - vx[i]) * t
    }

    fun startY(i: Int): Float {
        val prev = (i + pointCount - 1) % pointCount
        val t = if (i % 2 == 0) outerRound else innerRound
        return vy[i] + (vy[prev] - vy[i]) * t
    }

    fun endX(i: Int): Float {
        val next = (i + 1) % pointCount
        val t = if (i % 2 == 0) outerRound else innerRound
        return vx[i] + (vx[next] - vx[i]) * t
    }

    fun endY(i: Int): Float {
        val next = (i + 1) % pointCount
        val t = if (i % 2 == 0) outerRound else innerRound
        return vy[i] + (vy[next] - vy[i]) * t
    }

    path.moveTo(startX(0), startY(0))
    for (i in 0 until pointCount) {
        path.quadraticTo(vx[i], vy[i], endX(i), endY(i))
        val next = (i + 1) % pointCount
        path.lineTo(startX(next), startY(next))
    }
    path.close()
}

/**
 * Circular Material 3 button with the rainbow gradient star for the independent "Избранное 2"
 * folder in the lower center of the Home screen.
 */
@Composable
fun CircularRainbowFavoritesButton(
    badgeCount: Int,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (isPressed) 0.91f else 1f,
        animationSpec = spring(
            dampingRatio = 0.82f,
            stiffness = 400f
        ),
        label = "rainbow_favorites_scale"
    )
    val containerColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f)
        },
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "rainbow_favorites_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isActive) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        },
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "rainbow_favorites_border"
    )

    Box(
        modifier = modifier
            .size(72.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            onClick = onClick,
            interactionSource = interactionSource,
            shape = CircleShape,
            color = containerColor,
            tonalElevation = if (isActive) 6.dp else 4.dp,
            shadowElevation = 5.dp,
            border = BorderStroke(1.3.dp, borderColor),
            modifier = Modifier
                .size(64.dp)
                .testTag("home_favorites2_button")
                .semantics { contentDescription = "Избранное 2" }
        ) {
            Box(contentAlignment = Alignment.Center) {
                RainbowGradientStarIcon(
                    size = 36.dp,
                    filled = true
                )
            }
        }

        if (badgeCount > 0) {
            Surface(
                shape = WaveOrganicShapes.OrganicPill,
                color = MaterialTheme.colorScheme.tertiary,
                shadowElevation = 2.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 1.dp, end = 1.dp)
            ) {
                Text(
                    text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = WaveMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp
                    ),
                    color = MaterialTheme.colorScheme.onTertiary,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }
    }
}
