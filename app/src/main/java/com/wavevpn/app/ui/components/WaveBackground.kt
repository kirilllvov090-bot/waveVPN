package com.wavevpn.app.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import com.wavevpn.app.domain.model.ConnectionState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val HORIZON_SEGMENTS = 3
private const val TWO_PI_BG = (2.0 * PI).toFloat()

private class HorizonWaveLut(frequency: Float) {
    val sinK = FloatArray(HORIZON_SEGMENTS + 1)
    val cosK = FloatArray(HORIZON_SEGMENTS + 1)

    init {
        val twoPiFreq = TWO_PI_BG * frequency
        for (i in 0..HORIZON_SEGMENTS) {
            val angle = (i.toFloat() / HORIZON_SEGMENTS) * twoPiFreq
            sinK[i] = sin(angle)
            cosK[i] = cos(angle)
        }
    }
}

private val HORIZON_LUT_1 = HorizonWaveLut(frequency = 1.3f)
private val HORIZON_LUT_2 = HorizonWaveLut(frequency = 1.85f)

/**
 * Full-screen atmospheric organic wave backdrop optimized for low-end GPUs:
 *  1) Static full-screen gradient wash drawn once via drawWithCache (0 redraws per frame).
 *  2) Center aurora glow rasterized once via drawWithCache and animated purely on GPU graphicsLayer.
 *  3) Bottom silk waves isolated to the bottom 25% band only (~75% less GPU overdraw per frame)
 *     using precomputed angle-addition trig LUTs.
 */
@Composable
fun WaveBackground(
    connectionState: ConnectionState,
    modifier: Modifier = Modifier
) {
    WaveBackgroundContent(
        visualState = connectionState.toWaveVisualState(),
        modifier = modifier
    )
}

@Composable
private fun WaveBackgroundContent(
    visualState: WaveVisualState,
    modifier: Modifier = Modifier
) {
    val reducedAnimations = com.wavevpn.app.ui.theme.LocalReducedAnimations.current
    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val surface = MaterialTheme.colorScheme.surface
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant

    if (reducedAnimations) {
        val haloAlpha = when (visualState) {
            WaveVisualState.CONNECTED -> 0.50f
            WaveVisualState.CONNECTING -> 0.62f
            WaveVisualState.DISCONNECTING -> 0.28f
            WaveVisualState.ERROR -> 0.34f
            WaveVisualState.DISCONNECTED -> 0.22f
        }
        Box(modifier = modifier.fillMaxSize()) {
            // Static gradient wash (cached once, zero redraws)
            Spacer(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithCache {
                        val washBrush = Brush.verticalGradient(
                            colors = listOf(
                                surface,
                                surfaceVariant.copy(alpha = 0.28f),
                                surface
                            )
                        )
                        onDrawBehind { drawRect(brush = washBrush) }
                    }
            )
            // Static centered soft aurora halo
            Spacer(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .graphicsLayer {
                        scaleX = 1.40f
                        scaleY = 1.40f
                        translationY = -size.height * 0.08f
                        alpha = haloAlpha
                    }
                    .drawWithCache {
                        val radius = (size.minDimension * 0.5f).coerceAtLeast(1f)
                        val center = Offset(size.width * 0.5f, size.height * 0.5f)
                        val auroraBrush = Brush.radialGradient(
                            colors = listOf(
                                primary.copy(alpha = 0.22f),
                                tertiary.copy(alpha = 0.10f),
                                surface.copy(alpha = 0f)
                            ),
                            center = center,
                            radius = radius
                        )
                        onDrawBehind {
                            drawCircle(brush = auroraBrush, radius = radius, center = center)
                        }
                    }
            )
            // Static graceful bottom silk horizon waves (cached once, zero per-frame redraws)
            Spacer(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(0.24f)
                    .drawWithCache {
                        val w = size.width
                        val h = size.height
                        val p1 = Path()
                        val p2 = Path()
                        if (w > 0f && h > 0f) {
                            buildOrganicHorizonWaveFast(p1, w, h, h * 0.32f, 22f, 0.8f, HORIZON_LUT_1)
                            buildOrganicHorizonWaveFast(p2, w, h, h * 0.56f, 16f, 2.2f, HORIZON_LUT_2)
                        }
                        val b1 = Brush.horizontalGradient(
                            listOf(
                                primary.copy(alpha = 0.14f),
                                secondary.copy(alpha = 0.16f),
                                tertiary.copy(alpha = 0.12f)
                            )
                        )
                        val b2 = Brush.horizontalGradient(
                            listOf(
                                tertiary.copy(alpha = 0.12f),
                                primary.copy(alpha = 0.15f),
                                secondary.copy(alpha = 0.10f)
                            )
                        )
                        onDrawBehind {
                            if (w > 0f && h > 0f) {
                                drawPath(path = p1, brush = b1)
                                drawPath(path = p2, brush = b2)
                            }
                        }
                    }
            )
        }
        return
    }

    var showConnectingEnergy by remember { mutableStateOf(false) }
    LaunchedEffect(visualState) {
        if (visualState == WaveVisualState.CONNECTING) {
            showConnectingEnergy = false
            delay(550L)
            showConnectingEnergy = true
        } else {
            showConnectingEnergy = false
        }
    }

    val energyTarget = when (visualState) {
        WaveVisualState.CONNECTED -> 1f
        WaveVisualState.CONNECTING -> if (showConnectingEnergy) 1.25f else 0.25f
        WaveVisualState.DISCONNECTING -> 0.45f
        WaveVisualState.ERROR -> 0.65f
        WaveVisualState.DISCONNECTED -> 0.25f
    }

    val energyState = animateFloatAsState(
        targetValue = energyTarget,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 155f),
        label = "bg_wave_energy"
    )

    val infinite = rememberInfiniteTransition(label = "bg_waves")
    // Single lightweight phase clock driving both the front horizon wave and gentle aurora breath
    val phaseState = infinite.animateFloat(
        initialValue = 0f,
        targetValue = TWO_PI_BG,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 14000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "bg_phase"
    )

    val frontWavePath = remember { Path() }

    val wave1BaseBrush = remember(primary, secondary, tertiary) {
        Brush.horizontalGradient(
            colors = listOf(
                primary.copy(alpha = 0.14f),
                secondary.copy(alpha = 0.16f),
                tertiary.copy(alpha = 0.12f)
            )
        )
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Layer 1: Static full-screen wash — never re-drawn during animation frames!
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val washBrush = Brush.verticalGradient(
                        colors = listOf(
                            surface,
                            surfaceVariant.copy(alpha = 0.30f),
                            surface
                        )
                    )
                    onDrawBehind {
                        drawRect(brush = washBrush)
                    }
                }
        )

        // Layer 2: Center aurora halo — cached once, subtly breathed purely on GPU graphicsLayer
        Spacer(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .aspectRatio(1f)
                .graphicsLayer {
                    val pulse = 0.96f + 0.04f * sin(phaseState.value)
                    val energy = energyState.value
                    scaleX = 1.42f * pulse
                    scaleY = 1.42f * pulse
                    translationY = -size.height * 0.08f
                    alpha = (0.45f * energy).coerceIn(0.12f, 1f)
                }
                .drawWithCache {
                    val radius = (size.minDimension * 0.5f).coerceAtLeast(1f)
                    val center = Offset(size.width * 0.5f, size.height * 0.5f)
                    val auroraBrush = Brush.radialGradient(
                        colors = listOf(
                            primary.copy(alpha = 0.22f),
                            tertiary.copy(alpha = 0.11f),
                            surface.copy(alpha = 0f)
                        ),
                        center = center,
                        radius = radius
                    )
                    onDrawBehind {
                        drawCircle(
                            brush = auroraBrush,
                            radius = radius,
                            center = center
                        )
                    }
                }
        )

        // Layer 3a: Soft back silk horizon wave cached ONCE (zero per-frame CPU/GPU redraws)
        Spacer(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.24f)
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val backPath = Path()
                    if (w > 0f && h > 0f) {
                        buildOrganicHorizonWaveFast(backPath, w, h, h * 0.48f, 18f, 1.8f, HORIZON_LUT_2)
                    }
                    val backBrush = Brush.horizontalGradient(
                        colors = listOf(
                            tertiary.copy(alpha = 0.11f),
                            primary.copy(alpha = 0.14f),
                            secondary.copy(alpha = 0.10f)
                        )
                    )
                    onDrawBehind {
                        if (w > 0f && h > 0f) {
                            drawPath(path = backPath, brush = backBrush)
                        }
                    }
                }
        )

        // Layer 3b: Single lightweight animated front silk wave in bottom 24% band
        Canvas(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.24f)
        ) {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val energy = energyState.value
            val clampedEnergy = energy.coerceAtMost(1f)
            val waveAlpha = 0.58f + 0.42f * clampedEnergy

            buildOrganicHorizonWaveFast(frontWavePath, w, h, h * 0.32f, 14f + 18f * energy, phaseState.value, HORIZON_LUT_1)
            drawPath(
                path = frontWavePath,
                brush = wave1BaseBrush,
                alpha = waveAlpha
            )
        }
    }
}

private fun buildOrganicHorizonWaveFast(
    path: Path,
    width: Float,
    height: Float,
    baseY: Float,
    amplitude: Float,
    phase: Float,
    lut: HorizonWaveLut
) {
    path.reset()
    val stepX = width / HORIZON_SEGMENTS
    val sinP = sin(phase)
    val cosP = cos(phase)
    val sinK = lut.sinK
    val cosK = lut.cosK

    val startY = baseY + (sinK[0] * cosP + cosK[0] * sinP) * amplitude
    path.moveTo(0f, startY)

    var prevX = 0f
    var prevY = startY
    for (i in 1..HORIZON_SEGMENTS) {
        val x = i * stepX
        val y = baseY + (sinK[i] * cosP + cosK[i] * sinP) * amplitude
        val ctrlX1 = prevX + stepX * 0.45f
        val ctrlX2 = x - stepX * 0.45f
        path.cubicTo(ctrlX1, prevY, ctrlX2, y, x, y)
        prevX = x
        prevY = y
    }
    path.lineTo(width, height)
    path.lineTo(0f, height)
    path.close()
}
