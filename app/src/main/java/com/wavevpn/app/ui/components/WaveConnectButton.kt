package com.wavevpn.app.ui.components

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Waves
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
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wavevpn.app.domain.model.ConnectionState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val TWO_PI_F = (2.0 * PI).toFloat()
private const val CONNECTING_WAVE_DELAY_MS = 550L

/**
 * Precomputed trigonometric lookup tables for fast organic cubic-Bézier blobs.
 * Using angle-addition identities:
 *   sin(k*θ + φ) = sin(k*θ)*cos(φ) + cos(k*θ)*sin(φ)
 *   cos(m*θ - 1.3*φ) = cos(m*θ)*cos(1.3*φ) + sin(m*θ)*sin(1.3*φ)
 * reduces trig calls from 2*N (28–32) per ring down to just 4 per ring with identical geometry.
 */
private class BlobTrigLut(val pointCount: Int) {
    val baseCos = FloatArray(pointCount)
    val baseSin = FloatArray(pointCount)
    val lobeSin = Array(9) { FloatArray(pointCount) }
    val lobeCos = Array(9) { FloatArray(pointCount) }

    init {
        for (i in 0 until pointCount) {
            val theta = (TWO_PI_F * i) / pointCount
            baseCos[i] = cos(theta)
            baseSin[i] = sin(theta)
            for (k in 2..8) {
                lobeSin[k][i] = sin(theta * k)
                lobeCos[k][i] = cos(theta * k)
            }
        }
    }
}

private val HERO_BLOB_LUT = BlobTrigLut(pointCount = 12)
private val SIDE_BLOB_LUT = BlobTrigLut(pointCount = 12)

/**
 * Caches a diagonal [Brush.linearGradient] across frames so steady-state Canvas draws perform
 * ZERO shader or List allocations per frame on low-end devices.
 */
private class CachedDiagonalGradient {
    private var lastStartColor: Color = Color.Unspecified
    private var lastEndColor: Color = Color.Unspecified
    private var lastCx: Float = Float.NaN
    private var lastCy: Float = Float.NaN
    private var lastRadius: Float = Float.NaN
    private var cachedBrush: Brush? = null

    fun get(startColor: Color, endColor: Color, cx: Float, cy: Float, radius: Float): Brush {
        val current = cachedBrush
        if (
            current != null &&
            lastStartColor == startColor &&
            lastEndColor == endColor &&
            abs(lastCx - cx) < 0.5f &&
            abs(lastCy - cy) < 0.5f &&
            abs(lastRadius - radius) < 0.75f
        ) {
            return current
        }
        lastStartColor = startColor
        lastEndColor = endColor
        lastCx = cx
        lastCy = cy
        lastRadius = radius
        val created = Brush.linearGradient(
            colors = listOf(startColor, endColor),
            start = Offset(cx - radius, cy - radius),
            end = Offset(cx + radius, cy + radius)
        )
        cachedBrush = created
        return created
    }
}

@Composable
internal fun rememberIsLowPowerDevice(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val lowRam = am?.isLowRamDevice == true
        val smallHeap = (am?.memoryClass ?: 256) <= 128
        val powerSave = pm?.isPowerSaveMode == true
        lowRam || smallHeap || powerSave
    }
}

/**
 * Stable visual classification of [ConnectionState] so 1-second traffic telemetry ticks
 * inside [ConnectionState.Connected] never trigger recompositions of Canvas wave layers.
 */
internal enum class WaveVisualState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    ERROR
}

internal fun ConnectionState.toWaveVisualState(): WaveVisualState = when (this) {
    is ConnectionState.Disconnected -> WaveVisualState.DISCONNECTED
    is ConnectionState.Connecting -> WaveVisualState.CONNECTING
    is ConnectionState.Connected -> WaveVisualState.CONNECTED
    is ConnectionState.Disconnecting -> WaveVisualState.DISCONNECTING
    is ConnectionState.Error -> WaveVisualState.ERROR
}

/**
 * Hero Material 3 Expressive Wave Connect/Disconnect button with Canvas organic waves (Path + cubicTo).
 * Engineered for 60/120fps even on low-end devices: precomputed trig LUTs, zero per-frame shader
 * allocations, smooth state crossfades, and immediate tap/transition shockwave ripples.
 */
@Composable
fun WaveConnectButton(
    connectionState: ConnectionState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 240.dp,
    quietWaves: Boolean = false
) {
    WaveConnectButtonContent(
        visualState = connectionState.toWaveVisualState(),
        onClick = onClick,
        modifier = modifier,
        buttonSize = buttonSize,
        quietWaves = quietWaves
    )
}

@Composable
private fun WaveConnectButtonContent(
    visualState: WaveVisualState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 240.dp,
    quietWaves: Boolean = false
) {
    if (com.wavevpn.app.ui.theme.LocalReducedAnimations.current) {
        ReducedMotionConnectButton(
            visualState = visualState,
            onClick = onClick,
            modifier = modifier,
            buttonSize = buttonSize,
            quietWaves = quietWaves
        )
        return
    }
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val secondary = MaterialTheme.colorScheme.secondary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    val errorColor = MaterialTheme.colorScheme.error

    val isLowPower = rememberIsLowPowerDevice()
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val isConnected = visualState == WaveVisualState.CONNECTED
    val isConnecting = visualState == WaveVisualState.CONNECTING
    val isDisconnecting = visualState == WaveVisualState.DISCONNECTING
    val isError = visualState == WaveVisualState.ERROR
    val isIdle = visualState == WaveVisualState.DISCONNECTED || isError

    // Skip the connecting-wait wave animation when a server connects quickly (< 550ms)
    // to eliminate CPU/GPU frame spikes during fast connects; show it smoothly if connecting takes longer.
    var showConnectingWave by remember { mutableStateOf(false) }
    LaunchedEffect(isConnecting) {
        if (isConnecting) {
            showConnectingWave = false
            delay(CONNECTING_WAVE_DELAY_MS)
            showConnectingWave = true
        } else {
            showConnectingWave = false
        }
    }

    // Gentle shockwave pulse ONLY when finishing a long connection or disconnecting (never during fast connects)
    var pulseGeneration by remember { mutableIntStateOf(0) }
    var initializedState by remember { mutableIntStateOf(0) }
    val transitionPulse = remember { Animatable(1f) }

    LaunchedEffect(visualState) {
        if (initializedState == 0) {
            initializedState = 1
        } else if (visualState == WaveVisualState.CONNECTED && showConnectingWave) {
            pulseGeneration++
        }
    }

    LaunchedEffect(pulseGeneration) {
        if (pulseGeneration > 0) {
            transitionPulse.snapTo(0f)
            transitionPulse.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 620, easing = FastOutSlowInEasing)
            )
        }
    }

    val pressScaleState = animateFloatAsState(
        targetValue = if (isPressed) 0.93f else 1f,
        animationSpec = spring(
            dampingRatio = 0.80f,
            stiffness = 430f
        ),
        label = "button_press_scale"
    )

    // Calms waves smoothly when a bottom sheet is open so list scrolling stays locked at 60fps
    val waveCalmState = animateFloatAsState(
        targetValue = if (quietWaves) 0.34f else 1f,
        animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
        label = "wave_calm_factor"
    )

    // Smooth crossfade weights for each wave personality (zero abrupt branch snapping!)
    val idleWeightState = animateFloatAsState(
        targetValue = if (isIdle || (isConnecting && !showConnectingWave)) 1f else 0f,
        animationSpec = tween(durationMillis = 380, easing = FastOutSlowInEasing),
        label = "idle_wave_weight"
    )
    val connectingWeightState = animateFloatAsState(
        targetValue = if (showConnectingWave) 1f else 0f,
        animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
        label = "connecting_wave_weight"
    )
    val connectedWeightState = animateFloatAsState(
        targetValue = if (isConnected) 1f else 0f,
        animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
        label = "connected_wave_weight"
    )
    val disconnectingWeightState = animateFloatAsState(
        targetValue = if (isDisconnecting) 1f else 0f,
        animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
        label = "disconnecting_wave_weight"
    )
    val activeGlowState = animateFloatAsState(
        targetValue = if (isConnected || showConnectingWave) 1f else 0f,
        animationSpec = tween(durationMillis = 360, easing = FastOutSlowInEasing),
        label = "active_glow_weight"
    )

    val waveExpansionState = animateFloatAsState(
        targetValue = when (visualState) {
            WaveVisualState.DISCONNECTED -> if (quietWaves) 0.22f else 0.38f
            WaveVisualState.CONNECTING -> if (showConnectingWave) {
                if (quietWaves) 0.62f else 0.98f
            } else {
                if (quietWaves) 0.22f else 0.38f
            }
            WaveVisualState.CONNECTED -> if (quietWaves) 0.52f else 0.88f
            WaveVisualState.DISCONNECTING -> 0.14f
            WaveVisualState.ERROR -> if (quietWaves) 0.24f else 0.48f
        },
        animationSpec = spring(
            dampingRatio = 0.82f,
            stiffness = if (isDisconnecting) 240f else 170f
        ),
        label = "wave_expansion"
    )

    val coreStartColorState = animateColorAsState(
        targetValue = when (visualState) {
            WaveVisualState.CONNECTED -> primary
            WaveVisualState.CONNECTING -> primary
            WaveVisualState.DISCONNECTING -> surfaceVariant
            WaveVisualState.ERROR -> errorColor
            WaveVisualState.DISCONNECTED -> surfaceVariant
        },
        animationSpec = tween(360, easing = FastOutSlowInEasing),
        label = "core_start"
    )
    val coreEndColorState = animateColorAsState(
        targetValue = when (visualState) {
            WaveVisualState.CONNECTED -> secondary
            WaveVisualState.CONNECTING -> tertiary
            WaveVisualState.DISCONNECTING -> primaryContainer
            WaveVisualState.ERROR -> tertiary
            WaveVisualState.DISCONNECTED -> primaryContainer.copy(alpha = 0.72f)
        },
        animationSpec = tween(360, easing = FastOutSlowInEasing),
        label = "core_end"
    )

    // Single unified phase float (derives breathing & connecting ripples seamlessly with 1 clock!)
    val infinite = rememberInfiniteTransition(label = "wave_button_infinite")
    val organicPhaseState = infinite.animateFloat(
        initialValue = 0f,
        targetValue = TWO_PI_F,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 6000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "organic_phase"
    )

    val wavePath = remember { Path() }
    val xsBuffer = remember { FloatArray(HERO_BLOB_LUT.pointCount) }
    val ysBuffer = remember { FloatArray(HERO_BLOB_LUT.pointCount) }
    val coreGradientCache = remember { CachedDiagonalGradient() }

    // Pre-computed connected layer tint blends (zero per-frame lerp calls in connected steady state)
    val connectedFillMid = remember(primary, secondary) { lerp(primary, secondary, 0.55f) }
    val connectedFillOuter = remember(secondary, tertiary) { lerp(secondary, tertiary, 0.45f) }

    // Pre-allocated Stroke buckets to guarantee ZERO per-frame Stroke allocations in Canvas
    val density = LocalDensity.current
    val strokeConnected = remember(density) { Stroke(width = with(density) { 1.6.dp.toPx() }) }
    val strokeDisconnecting = remember(density) { Stroke(width = with(density) { 2.0.dp.toPx() }) }
    val strokeIdle = remember(density) { Stroke(width = with(density) { 1.4.dp.toPx() }) }
    val strokeCoreRim = remember(density) { Stroke(width = with(density) { 1.6.dp.toPx() }) }
    val rippleStrokes = remember(density) {
        Array(6) { idx ->
            val widthDp = 4.4f - idx * 0.48f
            Stroke(width = with(density) { widthDp.dp.toPx() }, cap = StrokeCap.Round)
        }
    }

    val actionLabel = when (visualState) {
        WaveVisualState.CONNECTED -> "Отключить"
        WaveVisualState.CONNECTING -> "Отмена"
        WaveVisualState.DISCONNECTING -> "Отключение"
        WaveVisualState.DISCONNECTED, WaveVisualState.ERROR -> "Подключить"
    }

    val isCompact = buttonSize < 178.dp
    val isMedium = buttonSize in 178.dp..216.dp
    val hitTargetSize = (buttonSize * 0.62f).coerceAtLeast(94.dp)
    val iconSize = when {
        isCompact -> 28.dp
        isMedium -> 38.dp
        else -> 44.dp
    }
    val labelFontSize = when {
        isCompact -> 11.sp
        isMedium -> 13.5.sp
        else -> 15.sp
    }

    Box(
        modifier = modifier
            .size(buttonSize)
            .semantics {
                contentDescription = "Кнопка WaveVPN: $actionLabel"
            },
        contentAlignment = Alignment.Center
    ) {
        // Multi-layered Canvas organic waves around the Connect button (0 allocations/frame)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val pressScale = pressScaleState.value
            val waveCalm = waveCalmState.value
            val waveExpansion = waveExpansionState.value
            val organicPhase = organicPhaseState.value
            val breathing = 0.5f + 0.5f * sin(organicPhase)
            val connectingRipple = ((organicPhase / TWO_PI_F) * 3f) % 1f
            val pulse = transitionPulse.value
            val coreStartColor = coreStartColorState.value
            val coreEndColor = coreEndColorState.value

            val idleW = idleWeightState.value
            val connectingW = connectingWeightState.value
            val connectedW = connectedWeightState.value
            val disconnectingW = disconnectingWeightState.value
            val activeGlow = activeGlowState.value

            val cx = size.width / 2f
            val cy = size.height / 2f
            val maxR = size.minDimension / 2f
            val scaleFactor = (size.minDimension / 300.dp.toPx()).coerceIn(0.45f, 1.15f)
            val baseCoreR = (maxR * 0.62f * pressScale).coerceAtLeast(22f)

            // 1) Idle / Error organic gentle waves (crossfaded via idleW)
            if (idleW > 0.01f) {
                val accent = if (isError) errorColor else primary
                val idleLayerCount = if (quietWaves || isLowPower) 1 else 2
                for (layer in 0 until idleLayerCount) {
                    val idleRadius = baseCoreR +
                        (16f + layer * 19f) * scaleFactor * waveExpansion +
                        breathing * 4.5f * scaleFactor * waveCalm
                    buildOrganicBlobPathFast(
                        path = wavePath,
                        lut = HERO_BLOB_LUT,
                        xs = xsBuffer,
                        ys = ysBuffer,
                        cx = cx,
                        cy = cy,
                        baseRadius = idleRadius,
                        wobbleAmp = (3.8f + layer * 1.6f) * scaleFactor * waveCalm,
                        lobes = 5 + layer,
                        phase = if (layer == 0) organicPhase else -organicPhase
                    )
                    val fillAlpha = ((if (isError) 0.16f else 0.30f - layer * 0.11f) *
                        (0.55f + 0.45f * waveCalm) * idleW).coerceIn(0f, 1f)
                    val strokeAlpha = ((0.24f - layer * 0.08f) *
                        (0.75f + 0.25f * breathing) * waveCalm * idleW).coerceIn(0f, 1f)
                    drawPath(path = wavePath, color = surfaceVariant.copy(alpha = fillAlpha))
                    drawPath(path = wavePath, color = accent.copy(alpha = strokeAlpha), style = strokeIdle)
                }
            }

            // 2) Connected lush aurora breathing waves (2 crisp layers for high FPS on all devices)
            if (connectedW > 0.01f) {
                val maxConnectedLayer = if (quietWaves) 0 else 1
                for (layer in maxConnectedLayer downTo 0) {
                    val breathOffset = breathing * (11f + layer * 6f) * scaleFactor * waveCalm
                    val radius = (baseCoreR + (18f + layer * 23f) * scaleFactor * waveExpansion + breathOffset)
                        .coerceAtLeast(1f)
                    val layerAlpha = ((0.25f - layer * 0.08f) *
                        (0.84f + 0.16f * breathing) * waveCalm * connectedW).coerceIn(0f, 1f)
                    buildOrganicBlobPathFast(
                        path = wavePath,
                        lut = HERO_BLOB_LUT,
                        xs = xsBuffer,
                        ys = ysBuffer,
                        cx = cx,
                        cy = cy,
                        baseRadius = radius,
                        wobbleAmp = (6.4f + layer * 2.6f) * scaleFactor * waveCalm,
                        lobes = 5 + layer,
                        phase = if (layer == 0) organicPhase else -organicPhase
                    )
                    val fillTint = if (layer == 0) primary else connectedFillMid
                    val rimTint = if (layer == 0) primary else secondary
                    drawPath(
                        path = wavePath,
                        color = fillTint.copy(alpha = layerAlpha)
                    )
                    drawPath(
                        path = wavePath,
                        color = rimTint.copy(alpha = (layerAlpha * 1.8f).coerceAtMost(0.62f)),
                        style = strokeConnected
                    )
                }
            }

            // 3) Connecting continuous radiating organic ripples (3 smooth rings)
            if (connectingW > 0.01f) {
                val ringCount = if (isLowPower || quietWaves) 2 else 3
                val ringStep = 1f / ringCount
                for (ring in 0 until ringCount) {
                    val progress = (connectingRipple + ring * ringStep) % 1f
                    val radius = baseCoreR + (maxR - baseCoreR) * progress * waveExpansion.coerceAtLeast(0.75f)
                    val fade = (1f - progress) * (1f - progress * 0.35f)
                    val alpha = (fade * 0.74f * waveCalm * connectingW).coerceIn(0f, 1f)
                    if (alpha > 0.01f) {
                        buildOrganicBlobPathFast(
                            path = wavePath,
                            lut = HERO_BLOB_LUT,
                            xs = xsBuffer,
                            ys = ysBuffer,
                            cx = cx,
                            cy = cy,
                            baseRadius = radius,
                            wobbleAmp = (7.5f + 8.5f * progress) * scaleFactor * waveCalm,
                            lobes = 6 + (ring % 2),
                            phase = organicPhase * (1.8f + ring * 0.35f) * if (ring % 2 == 0) 1f else -1f
                        )
                        val ringColor = when (ring % 3) {
                            0 -> lerp(primary, tertiary, progress)
                            1 -> lerp(tertiary, secondary, progress)
                            else -> lerp(secondary, primary, progress)
                        }
                        val strokeIdx = (progress * (rippleStrokes.size - 1)).toInt()
                            .coerceIn(0, rippleStrokes.lastIndex)
                        drawPath(
                            path = wavePath,
                            color = ringColor.copy(alpha = alpha),
                            style = rippleStrokes[strokeIdx]
                        )
                    }
                }
            }

            // 4) Disconnecting collapsing ripples (crossfaded via disconnectingW)
            if (disconnectingW > 0.01f) {
                for (layer in 0 until 2) {
                    val radius = baseCoreR + (28f + layer * 22f) * scaleFactor * waveExpansion.coerceAtLeast(0.12f)
                    buildOrganicBlobPathFast(
                        path = wavePath,
                        lut = HERO_BLOB_LUT,
                        xs = xsBuffer,
                        ys = ysBuffer,
                        cx = cx,
                        cy = cy,
                        baseRadius = radius,
                        wobbleAmp = 4.5f * scaleFactor * disconnectingW,
                        lobes = 5,
                        phase = -organicPhase * 2f + layer * 1.1f
                    )
                    drawPath(
                        path = wavePath,
                        color = primary.copy(alpha = (0.34f * disconnectingW).coerceIn(0f, 1f)),
                        style = strokeDisconnecting
                    )
                }
            }

            // 5) Immediate Tap / State-Transition Shockwave Waves (always plays smoothly over 740ms)
            if (pulse < 0.995f) {
                val burstAccentA = if (isError) errorColor else primary
                val burstAccentB = if (isConnected) secondary else tertiary
                for (waveIdx in 0 until 2) {
                    val localProgress = ((pulse - waveIdx * 0.16f) / (1f - waveIdx * 0.16f))
                        .coerceIn(0f, 1f)
                    if (localProgress > 0.001f && localProgress < 0.999f) {
                        val radius = baseCoreR + (maxR * 1.03f - baseCoreR) * localProgress
                        val alpha = ((1f - localProgress) * (1f - localProgress) * 0.68f * waveCalm)
                            .coerceIn(0f, 1f)
                        buildOrganicBlobPathFast(
                            path = wavePath,
                            lut = HERO_BLOB_LUT,
                            xs = xsBuffer,
                            ys = ysBuffer,
                            cx = cx,
                            cy = cy,
                            baseRadius = radius,
                            wobbleAmp = (6.5f + 7.5f * localProgress) * scaleFactor * waveCalm,
                            lobes = 6 + waveIdx,
                            phase = organicPhase * (if (waveIdx == 0) 1.6f else -1.4f) + localProgress * 2.2f
                        )
                        val waveColor = lerp(burstAccentA, burstAccentB, localProgress)
                        val strokeIdx = (localProgress * (rippleStrokes.size - 1)).toInt()
                            .coerceIn(0, rippleStrokes.lastIndex)
                        drawPath(
                            path = wavePath,
                            color = waveColor.copy(alpha = alpha),
                            style = rippleStrokes[strokeIdx]
                        )
                    }
                }
            }

            // Soft luminous halo behind core button (single lightweight circle)
            val haloAlpha = ((0.12f + 0.15f * activeGlow) * (0.55f + 0.45f * waveCalm)).coerceIn(0f, 1f)
            drawCircle(
                color = coreStartColor.copy(alpha = haloAlpha),
                radius = (baseCoreR * (1.10f + 0.04f * waveCalm)).coerceAtLeast(1f),
                center = Offset(cx, cy)
            )

            // Crisp circular gradient core button (hardware-fast circle + cached Brush -> 0 allocations/frame)
            drawCircle(
                brush = coreGradientCache.get(coreStartColor, coreEndColor, cx, cy, baseCoreR),
                radius = baseCoreR,
                center = Offset(cx, cy)
            )

            // Crisp translucent inner rim highlight
            drawCircle(
                color = Color.White.copy(alpha = 0.16f + 0.14f * activeGlow),
                radius = baseCoreR,
                center = Offset(cx, cy),
                style = strokeCoreRim
            )
        }

        // Tactile interactive hit target + animated icon/label using GPU graphicsLayer scaling
        val contentTint by animateColorAsState(
            targetValue = if (isConnected || isConnecting || isError) onPrimary else onSurface,
            animationSpec = tween(260, easing = FastOutSlowInEasing),
            label = "core_content_tint"
        )
        Box(
            modifier = Modifier
                .size(hitTargetSize)
                .graphicsLayer {
                    val s = pressScaleState.value
                    scaleX = s
                    scaleY = s
                }
                .testTag("connect_wave_button")
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = {
                        pulseGeneration++
                        onClick()
                    }
                )
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            AnimatedContent(
                targetState = visualState,
                transitionSpec = {
                    (fadeIn(tween(220, easing = FastOutSlowInEasing)) +
                        scaleIn(initialScale = 0.88f, animationSpec = tween(240, easing = FastOutSlowInEasing))) togetherWith
                        (fadeOut(tween(140, easing = FastOutSlowInEasing)) +
                            scaleOut(targetScale = 0.90f, animationSpec = tween(140)))
                },
                label = "connect_core_content"
            ) { state ->
                val stateLabel = when (state) {
                    WaveVisualState.CONNECTED -> "Отключить"
                    WaveVisualState.CONNECTING -> "Отмена"
                    WaveVisualState.DISCONNECTING -> "Отключение"
                    WaveVisualState.DISCONNECTED, WaveVisualState.ERROR -> "Подключить"
                }
                val stateIcon = when (state) {
                    WaveVisualState.CONNECTED -> Icons.Rounded.Shield
                    WaveVisualState.CONNECTING -> Icons.Rounded.Waves
                    else -> Icons.Rounded.PowerSettingsNew
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = stateIcon,
                        contentDescription = stateLabel,
                        tint = contentTint,
                        modifier = Modifier.size(iconSize)
                    )
                    Spacer(modifier = Modifier.height(if (isCompact) 2.dp else 5.dp))
                    Text(
                        text = stateLabel,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = labelFontSize,
                            lineHeight = (labelFontSize.value + 3f).sp,
                            fontWeight = FontWeight.Bold
                        ),
                        color = contentTint,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun ReducedMotionConnectButton(
    visualState: WaveVisualState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 240.dp,
    quietWaves: Boolean = false
) {
    val primary = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val primaryContainer = MaterialTheme.colorScheme.primaryContainer
    val secondary = MaterialTheme.colorScheme.secondary
    val tertiary = MaterialTheme.colorScheme.tertiary
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    val onSurface = MaterialTheme.colorScheme.onSurface
    val errorColor = MaterialTheme.colorScheme.error

    val isConnected = visualState == WaveVisualState.CONNECTED
    val isConnecting = visualState == WaveVisualState.CONNECTING
    val isError = visualState == WaveVisualState.ERROR

    val coreStartColorState = animateColorAsState(
        targetValue = when (visualState) {
            WaveVisualState.CONNECTED -> primary
            WaveVisualState.CONNECTING -> primary
            WaveVisualState.DISCONNECTING -> surfaceVariant
            WaveVisualState.ERROR -> errorColor
            WaveVisualState.DISCONNECTED -> surfaceVariant
        },
        animationSpec = tween(220),
        label = "reduced_core_start"
    )
    val coreEndColorState = animateColorAsState(
        targetValue = when (visualState) {
            WaveVisualState.CONNECTED -> secondary
            WaveVisualState.CONNECTING -> tertiary
            WaveVisualState.DISCONNECTING -> primaryContainer
            WaveVisualState.ERROR -> tertiary
            WaveVisualState.DISCONNECTED -> primaryContainer.copy(alpha = 0.72f)
        },
        animationSpec = tween(220),
        label = "reduced_core_end"
    )
    val contentTint by animateColorAsState(
        targetValue = if (isConnected || isConnecting || isError) onPrimary else onSurface,
        animationSpec = tween(180),
        label = "reduced_content_tint"
    )

    // Single lightweight phase float — the ONLY continuous animation in reduced-animations mode.
    // Read exclusively inside Canvas DrawScope so Compose performs ZERO recompositions per frame.
    val infinite = rememberInfiniteTransition(label = "reduced_connect_wave")
    val wavePhaseState = infinite.animateFloat(
        initialValue = 0f,
        targetValue = TWO_PI_F,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 6000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "reduced_wave_phase"
    )

    // Zero per-frame allocations: pre-allocated 12-point LUT buffers, Path, Strokes, and cached Brush
    val wavePath = remember { Path() }
    val xsBuffer = remember { FloatArray(SIDE_BLOB_LUT.pointCount) }
    val ysBuffer = remember { FloatArray(SIDE_BLOB_LUT.pointCount) }
    val coreGradientCache = remember { CachedDiagonalGradient() }
    val density = LocalDensity.current
    val strokeWave = remember(density) { Stroke(width = with(density) { 1.6.dp.toPx() }) }
    val strokeRipple = remember(density) { Stroke(width = with(density) { 2.4.dp.toPx() }, cap = StrokeCap.Round) }
    val strokeCoreRim = remember(density) { Stroke(width = with(density) { 1.5.dp.toPx() }) }

    val actionLabel = when (visualState) {
        WaveVisualState.CONNECTED -> "Отключить"
        WaveVisualState.CONNECTING -> "Отмена"
        WaveVisualState.DISCONNECTING -> "Отключение"
        WaveVisualState.DISCONNECTED, WaveVisualState.ERROR -> "Подключить"
    }
    val stateIcon = when (visualState) {
        WaveVisualState.CONNECTED -> Icons.Rounded.Shield
        WaveVisualState.CONNECTING -> Icons.Rounded.Waves
        else -> Icons.Rounded.PowerSettingsNew
    }

    val isCompact = buttonSize < 178.dp
    val isMedium = buttonSize in 178.dp..216.dp
    val hitTargetSize = (buttonSize * 0.64f).coerceAtLeast(94.dp)
    val iconSize = when {
        isCompact -> 28.dp
        isMedium -> 38.dp
        else -> 44.dp
    }
    val labelFontSize = when {
        isCompact -> 11.sp
        isMedium -> 13.5.sp
        else -> 15.sp
    }

    // Skip the connecting-wait wave ripples on fast connects (< 550ms); show them only if waiting
    var showConnectingWave by remember { mutableStateOf(false) }
    LaunchedEffect(isConnecting) {
        if (isConnecting) {
            showConnectingWave = false
            delay(CONNECTING_WAVE_DELAY_MS)
            showConnectingWave = true
        } else {
            showConnectingWave = false
        }
    }

    Box(
        modifier = modifier
            .size(buttonSize)
            .semantics { contentDescription = "Кнопка WaveVPN: $actionLabel" },
        contentAlignment = Alignment.Center
    ) {
        // Ultra-lightweight waves around the Connect button (12-point LUT, 0 allocations/frame)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val phase = wavePhaseState.value
            val coreStartColor = coreStartColorState.value
            val coreEndColor = coreEndColorState.value
            val calm = if (quietWaves) 0.45f else 1f

            val cx = size.width / 2f
            val cy = size.height / 2f
            val maxR = size.minDimension / 2f
            val scaleFactor = (size.minDimension / 300.dp.toPx()).coerceIn(0.45f, 1.1f)
            val coreR = (maxR * 0.62f).coerceAtLeast(22f)
            val ringAccent = if (isError) errorColor else primary
            val breath = 0.5f + 0.5f * sin(phase)

            if (showConnectingWave) {
                // 2 smooth expanding wavy ripples around the button while connecting
                val rippleBase = ((phase / TWO_PI_F) * 3f) % 1f
                for (ring in 0 until 2) {
                    val progress = (rippleBase + ring * 0.5f) % 1f
                    val radius = coreR + (maxR - coreR) * progress * 0.94f
                    val alpha = ((1f - progress) * (1f - progress * 0.3f) * 0.68f * calm).coerceIn(0f, 1f)
                    if (alpha > 0.01f) {
                        buildOrganicBlobPathFast(
                            path = wavePath,
                            lut = SIDE_BLOB_LUT,
                            xs = xsBuffer,
                            ys = ysBuffer,
                            cx = cx,
                            cy = cy,
                            baseRadius = radius,
                            wobbleAmp = (5.0f + 4.5f * progress) * scaleFactor * calm,
                            lobes = 5 + ring,
                            phase = phase * (if (ring == 0) 2f else -2f)
                        )
                        drawPath(
                            path = wavePath,
                            color = (if (ring == 0) primary else tertiary).copy(alpha = alpha),
                            style = strokeRipple
                        )
                    }
                }
            } else {
                // 2 gentle, optimized organic waves softly flowing around the Connect button
                val outerSpan = if (isConnected) 0.72f else 0.48f
                val innerSpan = if (isConnected) 0.36f else 0.24f
                for (layer in 1 downTo 0) {
                    val span = if (layer == 1) outerSpan else innerSpan
                    val radius = (coreR + (maxR - coreR) * span + breath * (4.5f + layer * 2.5f) * scaleFactor * calm)
                        .coerceAtLeast(1f)
                    val wobble = (if (isConnected) 5.2f else 3.2f) + layer * 1.4f
                    buildOrganicBlobPathFast(
                        path = wavePath,
                        lut = SIDE_BLOB_LUT,
                        xs = xsBuffer,
                        ys = ysBuffer,
                        cx = cx,
                        cy = cy,
                        baseRadius = radius,
                        wobbleAmp = wobble * scaleFactor * calm,
                        lobes = 5 + layer,
                        phase = if (layer == 0) phase else -phase
                    )
                    val layerTint = if (layer == 0) ringAccent else secondary
                    val fillAlpha = when {
                        isConnected && layer == 0 -> 0.20f * calm
                        isConnected -> 0.10f * calm
                        layer == 0 -> 0.11f * calm
                        else -> 0.05f * calm
                    }
                    val strokeAlpha = when {
                        isConnected && layer == 0 -> 0.46f * calm
                        isConnected -> 0.28f * calm
                        layer == 0 -> 0.24f * calm
                        else -> 0.14f * calm
                    }
                    drawPath(path = wavePath, color = layerTint.copy(alpha = fillAlpha))
                    drawPath(path = wavePath, color = layerTint.copy(alpha = strokeAlpha), style = strokeWave)
                }
            }

            // Clean circular gradient core button (cached Brush -> 0 allocations per frame)
            drawCircle(
                brush = coreGradientCache.get(coreStartColor, coreEndColor, cx, cy, coreR),
                radius = coreR,
                center = Offset(cx, cy)
            )
            drawCircle(
                color = Color.White.copy(alpha = if (isConnected || isConnecting) 0.28f else 0.16f),
                radius = coreR,
                center = Offset(cx, cy),
                style = strokeCoreRim
            )
        }

        val interactionSource = remember { MutableInteractionSource() }
        val isPressed by interactionSource.collectIsPressedAsState()
        val pressScaleState = animateFloatAsState(
            targetValue = if (isPressed) 0.94f else 1f,
            animationSpec = tween(durationMillis = 120),
            label = "reduced_press_scale"
        )

        // Strictly circular Surface(onClick = ...) so touch feedback NEVER draws a gray square
        Surface(
            onClick = onClick,
            interactionSource = interactionSource,
            shape = CircleShape,
            color = Color.Transparent,
            modifier = Modifier
                .size(hitTargetSize)
                .graphicsLayer {
                    val s = pressScaleState.value
                    scaleX = s
                    scaleY = s
                }
                .testTag("connect_wave_button")
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = stateIcon,
                    contentDescription = actionLabel,
                    tint = contentTint,
                    modifier = Modifier.size(iconSize)
                )
                Spacer(modifier = Modifier.height(if (isCompact) 2.dp else 5.dp))
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = labelFontSize,
                        lineHeight = (labelFontSize.value + 3f).sp,
                        fontWeight = FontWeight.Bold
                    ),
                    color = contentTint,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Clip,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * Expressive Material 3 circular side action button flanking the center WaveConnectButton.
 * Uses strictly circular Surface(onClick = ...) so taps never draw a gray square overlay,
 * with a soft outer halo ring and zero idle infinite Canvas loops for buttery 60fps smoothness.
 */
@Composable
fun WaveSideActionButton(
    icon: ImageVector,
    contentDescription: String,
    isActive: Boolean,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 66.dp,
    useTertiaryAccent: Boolean = false,
    badgeCount: Int = 0,
    phaseOffset: Float = 0f
) {
    val reducedAnimations = com.wavevpn.app.ui.theme.LocalReducedAnimations.current
    val accentPrimary = if (useTertiaryAccent) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
    val onAccent = if (useTertiaryAccent) MaterialTheme.colorScheme.onTertiary else MaterialTheme.colorScheme.onPrimary
    val idleContainer = MaterialTheme.colorScheme.surfaceContainerHigh
    val idleTint = accentPrimary

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val scaleState = animateFloatAsState(
        targetValue = when {
            isPressed -> 0.92f
            isActive && !reducedAnimations -> 1.04f
            else -> 1f
        },
        animationSpec = if (reducedAnimations) {
            tween(durationMillis = 80, easing = FastOutSlowInEasing)
        } else {
            spring(
                dampingRatio = 0.84f,
                stiffness = 420f
            )
        },
        label = "side_btn_scale"
    )

    val containerColor by animateColorAsState(
        targetValue = if (isActive) accentPrimary else idleContainer.copy(alpha = 0.96f),
        animationSpec = tween(if (reducedAnimations) 100 else 200, easing = FastOutSlowInEasing),
        label = "side_btn_fill"
    )
    val iconColor by animateColorAsState(
        targetValue = if (isActive) onAccent else idleTint,
        animationSpec = tween(if (reducedAnimations) 100 else 200, easing = FastOutSlowInEasing),
        label = "side_btn_icon"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isActive) accentPrimary else accentPrimary.copy(alpha = 0.28f),
        animationSpec = tween(if (reducedAnimations) 100 else 200, easing = FastOutSlowInEasing),
        label = "side_btn_border"
    )

    val coreSize = (buttonSize * 0.84f).coerceAtLeast(48.dp)

    Box(
        modifier = modifier
            .size(buttonSize.coerceAtLeast(52.dp))
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            },
        contentAlignment = Alignment.Center
    ) {
        // Subtle circular halo ring (static, zero per-frame Canvas redraws)
        if (!reducedAnimations) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(
                        accentPrimary.copy(alpha = if (isActive) 0.16f else 0.07f)
                    )
            )
        }

        // Strictly circular Surface(onClick = ...) so touch feedback is always cleanly circular
        Surface(
            onClick = onClick,
            interactionSource = interactionSource,
            shape = CircleShape,
            color = containerColor,
            tonalElevation = if (isActive) 6.dp else 3.dp,
            shadowElevation = if (isActive) 4.dp else 2.dp,
            border = androidx.compose.foundation.BorderStroke(
                width = if (isActive) 1.6.dp else 1.1.dp,
                color = borderColor
            ),
            modifier = Modifier
                .size(coreSize)
                .semantics { this.contentDescription = contentDescription }
                .testTag(testTag)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(if (buttonSize < 60.dp) 24.dp else 27.dp)
                )
            }
        }

        if (badgeCount > 0) {
            Surface(
                shape = CircleShape,
                color = if (isActive) onAccent else accentPrimary,
                shadowElevation = 2.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(3.dp)
            ) {
                Text(
                    text = if (badgeCount > 99) "99+" else "$badgeCount",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    color = if (isActive) accentPrimary else onAccent,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }
    }
}

/**
 * Generates a closed, silky-smooth organic wave contour using cubic Bézier splines (Path.cubicTo)
 * with precomputed trigonometric LUTs (only 4 trig calls per ring instead of 2*N) and zero allocations.
 */
private fun buildOrganicBlobPathFast(
    path: Path,
    lut: BlobTrigLut,
    xs: FloatArray,
    ys: FloatArray,
    cx: Float,
    cy: Float,
    baseRadius: Float,
    wobbleAmp: Float,
    lobes: Int,
    phase: Float
) {
    path.reset()
    val pointCount = lut.pointCount
    val clampedLobes = lobes.coerceIn(2, 8)
    val secondaryLobes = (clampedLobes - 2).coerceIn(2, 8)

    val sinP1 = sin(phase)
    val cosP1 = cos(phase)
    val p2 = phase * 1.3f
    val sinP2 = sin(p2)
    val cosP2 = cos(p2)

    val l1Sin = lut.lobeSin[clampedLobes]
    val l1Cos = lut.lobeCos[clampedLobes]
    val l2Sin = lut.lobeSin[secondaryLobes]
    val l2Cos = lut.lobeCos[secondaryLobes]
    val bCos = lut.baseCos
    val bSin = lut.baseSin

    for (i in 0 until pointCount) {
        val harmonic1 = l1Sin[i] * cosP1 + l1Cos[i] * sinP1
        val harmonic2 = (l2Cos[i] * cosP2 + l2Sin[i] * sinP2) * 0.45f
        val r = (baseRadius + wobbleAmp * (harmonic1 + harmonic2)).coerceAtLeast(8f)
        xs[i] = cx + r * bCos[i]
        ys[i] = cy + r * bSin[i]
    }

    path.moveTo(xs[0], ys[0])
    val tension = 1f / 6f
    for (i in 0 until pointCount) {
        val p0 = if (i == 0) pointCount - 1 else i - 1
        val p1 = i
        val p2Idx = if (i + 1 == pointCount) 0 else i + 1
        val p3 = (i + 2) % pointCount

        val cp1x = xs[p1] + (xs[p2Idx] - xs[p0]) * tension
        val cp1y = ys[p1] + (ys[p2Idx] - ys[p0]) * tension
        val cp2x = xs[p2Idx] - (xs[p3] - xs[p1]) * tension
        val cp2y = ys[p2Idx] - (ys[p3] - ys[p1]) * tension

        path.cubicTo(cp1x, cp1y, cp2x, cp2y, xs[p2Idx], ys[p2Idx])
    }
    path.close()
}
