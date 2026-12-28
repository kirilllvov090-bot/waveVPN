package com.wavevpn.app.widget

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import androidx.core.content.ContextCompat
import com.wavevpn.app.domain.model.ThemeMode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

data class WaveWidgetPalette(
    val isDark: Boolean,
    val surface: Int,
    val surfaceConnected: Int,
    val surfaceContainer: Int,
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val secondary: Int,
    val tertiary: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val outlineVariant: Int,
    val error: Int,
    val errorContainer: Int
)

/**
 * Lightweight, Binder-safe (< 200 KB total per widget) Material 3 / Material You wave artwork renderer.
 *
 * Uses native XML shape drawables for all cards, pills, chips, and stat tiles so corners & typography
 * stay razor-sharp at any launcher aspect ratio with zero overlap, while rendering:
 *  1) A crisp sculpted Wave Toggle Orb (156x156 px, ~97 KB) with concentric organic waves wrapping the button.
 *  2) A delicate bottom-edge ocean wave ribbon (300x76 px, ~91 KB) that never collides with card content.
 */
object WaveWidgetArtwork {

    private const val TWO_PI = (2.0 * PI).toFloat()

    fun resolvePalette(context: Context, themeMode: ThemeMode): WaveWidgetPalette {
        val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = when (themeMode) {
            ThemeMode.LIGHT, ThemeMode.WARM_BEIGE -> false
            ThemeMode.DARK, ThemeMode.WARM_DARK -> true
            ThemeMode.SYSTEM, ThemeMode.DYNAMIC -> systemDark
        }

        if (themeMode == ThemeMode.WARM_BEIGE || themeMode == ThemeMode.WARM_DARK) {
            return resolveWarmPalette(isDark)
        }
        if (themeMode == ThemeMode.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return runCatching { resolveDynamicPalette(context, isDark) }
                .getOrElse { resolveOceanPalette(isDark) }
        }
        return resolveOceanPalette(isDark)
    }

    private fun resolveDynamicPalette(context: Context, isDark: Boolean): WaveWidgetPalette {
        fun sysColor(resId: Int): Int = ContextCompat.getColor(context, resId)
        return if (isDark) {
            WaveWidgetPalette(
                isDark = true,
                surface = sysColor(android.R.color.system_neutral1_900),
                surfaceConnected = blendColors(
                    sysColor(android.R.color.system_neutral1_900),
                    sysColor(android.R.color.system_accent1_800),
                    0.42f
                ),
                surfaceContainer = sysColor(android.R.color.system_neutral2_800),
                primary = sysColor(android.R.color.system_accent1_200),
                onPrimary = sysColor(android.R.color.system_accent1_800),
                primaryContainer = sysColor(android.R.color.system_accent1_700),
                onPrimaryContainer = sysColor(android.R.color.system_accent1_100),
                secondary = sysColor(android.R.color.system_accent2_200),
                tertiary = sysColor(android.R.color.system_accent3_200),
                onSurface = sysColor(android.R.color.system_neutral1_100),
                onSurfaceVariant = sysColor(android.R.color.system_neutral2_200),
                outlineVariant = sysColor(android.R.color.system_neutral2_600),
                error = 0xFFFFB4AB.toInt(),
                errorContainer = 0xFF5C1919.toInt()
            )
        } else {
            WaveWidgetPalette(
                isDark = false,
                surface = sysColor(android.R.color.system_neutral1_10),
                surfaceConnected = blendColors(
                    sysColor(android.R.color.system_neutral1_10),
                    sysColor(android.R.color.system_accent1_100),
                    0.46f
                ),
                surfaceContainer = sysColor(android.R.color.system_neutral2_50),
                primary = sysColor(android.R.color.system_accent1_600),
                onPrimary = Color.WHITE,
                primaryContainer = sysColor(android.R.color.system_accent1_100),
                onPrimaryContainer = sysColor(android.R.color.system_accent1_900),
                secondary = sysColor(android.R.color.system_accent2_600),
                tertiary = sysColor(android.R.color.system_accent3_600),
                onSurface = sysColor(android.R.color.system_neutral1_900),
                onSurfaceVariant = sysColor(android.R.color.system_neutral2_700),
                outlineVariant = sysColor(android.R.color.system_neutral2_200),
                error = 0xFFBA1A1A.toInt(),
                errorContainer = 0xFFFFDAD6.toInt()
            )
        }
    }

    private fun resolveOceanPalette(isDark: Boolean): WaveWidgetPalette = if (isDark) {
        WaveWidgetPalette(
            isDark = true,
            surface = 0xFF0E212B.toInt(),
            surfaceConnected = 0xFF0D2E3B.toInt(),
            surfaceContainer = 0xFF18313E.toInt(),
            primary = 0xFF53DCF0.toInt(),
            onPrimary = 0xFF00363F.toInt(),
            primaryContainer = 0xFF004F5B.toInt(),
            onPrimaryContainer = 0xFFA7F1FF.toInt(),
            secondary = 0xFF5CE2C7.toInt(),
            tertiary = 0xFFFFB4A0.toInt(),
            onSurface = 0xFFE2F1F5.toInt(),
            onSurfaceVariant = 0xFFA8BFC6.toInt(),
            outlineVariant = 0xFF314C57.toInt(),
            error = 0xFFFFB4AB.toInt(),
            errorContainer = 0xFF5C1919.toInt()
        )
    } else {
        WaveWidgetPalette(
            isDark = false,
            surface = 0xFFF3FAFC.toInt(),
            surfaceConnected = 0xFFE2F6FA.toInt(),
            surfaceContainer = 0xFFE1EFF3.toInt(),
            primary = 0xFF006877.toInt(),
            onPrimary = Color.WHITE,
            primaryContainer = 0xFF9EEFFF.toInt(),
            onPrimaryContainer = 0xFF001F25.toInt(),
            secondary = 0xFF006B5D.toInt(),
            tertiary = 0xFFBA4A2E.toInt(),
            onSurface = 0xFF0D1D21.toInt(),
            onSurfaceVariant = 0xFF43585E.toInt(),
            outlineVariant = 0xFFBCCDD1.toInt(),
            error = 0xFFBA1A1A.toInt(),
            errorContainer = 0xFFFFDAD6.toInt()
        )
    }

    private fun resolveWarmPalette(isDark: Boolean): WaveWidgetPalette = if (isDark) {
        WaveWidgetPalette(
            isDark = true,
            surface = 0xFF1F1712.toInt(),
            surfaceConnected = 0xFF332217.toInt(),
            surfaceContainer = 0xFF2B201A.toInt(),
            primary = 0xFFF0A472.toInt(),
            onPrimary = 0xFF431C05.toInt(),
            primaryContainer = 0xFF663213.toInt(),
            onPrimaryContainer = 0xFFFFDEC8.toInt(),
            secondary = 0xFFDDB898.toInt(),
            tertiary = 0xFFE4B68A.toInt(),
            onSurface = 0xFFF4E7DA.toInt(),
            onSurfaceVariant = 0xFFCBB8A6.toInt(),
            outlineVariant = 0xFF4E3E33.toInt(),
            error = 0xFFFFB4AB.toInt(),
            errorContainer = 0xFF5C1919.toInt()
        )
    } else {
        WaveWidgetPalette(
            isDark = false,
            surface = 0xFFFAF3EA.toInt(),
            surfaceConnected = 0xFFF7E4D3.toInt(),
            surfaceContainer = 0xFFEFE2D2.toInt(),
            primary = 0xFFC96A32.toInt(),
            onPrimary = Color.WHITE,
            primaryContainer = 0xFFFADBC5.toInt(),
            onPrimaryContainer = 0xFF3B1805.toInt(),
            secondary = 0xFFA86A3D.toInt(),
            tertiary = 0xFFBA7D4C.toInt(),
            onSurface = 0xFF291C12.toInt(),
            onSurfaceVariant = 0xFF5D4A3B.toInt(),
            outlineVariant = 0xFFD6C2AE.toInt(),
            error = 0xFFBA1A1A.toInt(),
            errorContainer = 0xFFFFDAD6.toInt()
        )
    }

    /**
     * Renders a delicate, low-memory (~91 KB) 2-layer ocean wave ribbon anchored strictly to the bottom
     * edge of a Material 3 widget card so it adds organic wave character without clashing with text.
     */
    fun renderBottomWaveRibbon(
        widthPx: Int = 300,
        heightPx: Int = 76,
        bottomCornerRadiusPx: Float = 36f,
        palette: WaveWidgetPalette,
        statusKind: WaveWidgetStatusKind,
        waveSeed: Float = 0.8f
    ): Bitmap {
        val w = widthPx.coerceIn(120, 360)
        val h = heightPx.coerceIn(48, 96)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val clipPath = Path().apply {
            val radii = floatArrayOf(
                0f, 0f,
                0f, 0f,
                bottomCornerRadiusPx, bottomCornerRadiusPx,
                bottomCornerRadiusPx, bottomCornerRadiusPx
            )
            addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radii, Path.Direction.CW)
        }

        val isConnected = statusKind == WaveWidgetStatusKind.CONNECTED
        val isConnecting = statusKind == WaveWidgetStatusKind.CONNECTING
        val isError = statusKind == WaveWidgetStatusKind.ERROR

        val accentA = when {
            isError -> palette.error
            isConnecting -> palette.tertiary
            else -> palette.primary
        }
        val accentB = when {
            isError -> palette.tertiary
            isConnected -> palette.secondary
            else -> palette.primaryContainer
        }

        val alphaScale = if (isConnected || isConnecting) 1.0f else 0.55f

        canvas.save()
        canvas.clipPath(clipPath)

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        // Back silk wave
        val backWave = buildHorizonWavePath(
            w = w.toFloat(),
            h = h.toFloat(),
            baseY = h * 0.44f,
            amp = h * 0.22f,
            phase = waveSeed,
            frequency = 1.25f
        )
        fillPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            withAlpha(accentA, 0.16f * alphaScale),
            withAlpha(accentB, 0.20f * alphaScale),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(backWave, fillPaint)

        // Front deeper wave
        val frontWave = buildHorizonWavePath(
            w = w.toFloat(),
            h = h.toFloat(),
            baseY = h * 0.64f,
            amp = h * 0.18f,
            phase = waveSeed + 2.1f,
            frequency = 1.65f
        )
        fillPaint.shader = LinearGradient(
            0f, h * 0.4f, w.toFloat(), h.toFloat(),
            withAlpha(accentB, 0.22f * alphaScale),
            withAlpha(accentA, 0.26f * alphaScale),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(frontWave, fillPaint)

        // Subtle luminous top crest stroke
        val crestPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f
            color = withAlpha(accentA, if (isConnected) 0.36f else 0.16f)
        }
        val crestPath = buildHorizonCrestPath(
            w = w.toFloat(),
            baseY = h * 0.44f,
            amp = h * 0.22f,
            phase = waveSeed,
            frequency = 1.25f
        )
        canvas.drawPath(crestPath, crestPaint)

        canvas.restore()
        return bmp
    }

    /**
     * Renders the signature Material 3 Expressive Wave Toggle Orb (~97 KB at 156x156) with
     * symmetrically centered concentric organic waves wrapping around the circular toggle button.
     */
    fun renderWaveToggleOrb(
        sizePx: Int = 156,
        palette: WaveWidgetPalette,
        statusKind: WaveWidgetStatusKind,
        phaseOffset: Float = 0.5f
    ): Bitmap {
        val s = sizePx.coerceIn(96, 176)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = s / 2f
        val cy = s / 2f
        val maxR = s / 2f - 2f

        val isConnected = statusKind == WaveWidgetStatusKind.CONNECTED
        val isConnecting = statusKind == WaveWidgetStatusKind.CONNECTING
        val isError = statusKind == WaveWidgetStatusKind.ERROR

        val coreStart = when {
            isConnected -> palette.primary
            isConnecting -> palette.primary
            isError -> palette.error
            else -> palette.surfaceContainer
        }
        val coreEnd = when {
            isConnected -> palette.secondary
            isConnecting -> palette.tertiary
            isError -> palette.tertiary
            else -> blendColors(palette.surfaceContainer, palette.primaryContainer, 0.45f)
        }
        val iconTint = if (isConnected || isConnecting || isError) palette.onPrimary else palette.primary
        val wavePrimary = when {
            isError -> palette.error
            isConnecting -> palette.tertiary
            else -> palette.primary
        }

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        // Clean concentric sculpted wave ripples around the button (staying neatly inside bounds!)
        val outerLayers = if (isConnected || isConnecting) 3 else 2
        for (layer in outerLayers - 1 downTo 0) {
            val r = maxR * (0.72f + layer * 0.095f)
            val wobble = maxR * (0.036f + layer * 0.008f)
            val path = buildOrganicBlobPath(
                cx = cx,
                cy = cy,
                baseRadius = r,
                wobbleAmp = wobble,
                lobes = 6,
                phase = phaseOffset + layer * 1.15f
            )
            val fillAlpha = when {
                isConnected -> 0.22f - layer * 0.055f
                isConnecting -> 0.20f - layer * 0.05f
                else -> 0.11f - layer * 0.03f
            }.coerceAtLeast(0.03f)
            fillPaint.shader = null
            fillPaint.color = withAlpha(if (layer % 2 == 0) wavePrimary else palette.secondary, fillAlpha)
            canvas.drawPath(path, fillPaint)

            strokePaint.strokeWidth = (s * 0.012f).coerceIn(1.4f, 2.4f)
            strokePaint.color = withAlpha(
                if (layer % 2 == 0) wavePrimary else palette.secondary,
                (fillAlpha * 2.2f).coerceAtMost(0.55f)
            )
            canvas.drawPath(path, strokePaint)
        }

        // Core Material 3 circular toggle button
        val coreR = maxR * 0.59f
        fillPaint.shader = LinearGradient(
            cx - coreR, cy - coreR, cx + coreR, cy + coreR,
            coreStart, coreEnd,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR, fillPaint)

        // Subtle luminous rim
        strokePaint.strokeWidth = (s * 0.016f).coerceIn(1.6f, 2.8f)
        strokePaint.color = withAlpha(
            if (isConnected || isConnecting) Color.WHITE else palette.primary,
            if (isConnected || isConnecting) 0.35f else 0.32f
        )
        canvas.drawCircle(cx, cy, coreR - strokePaint.strokeWidth / 2f, strokePaint)

        // Crisp center icon
        val iconRadius = coreR * 0.45f
        when {
            isConnected -> drawShieldCheckIcon(canvas, cx, cy, iconRadius, iconTint, coreStart)
            isConnecting -> drawWavesIcon(canvas, cx, cy, iconRadius, iconTint)
            else -> drawPowerIcon(canvas, cx, cy, iconRadius, iconTint)
        }

        return bmp
    }

    private fun drawPowerIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (r * 0.24f).coerceAtLeast(3f)
            strokeCap = Paint.Cap.ROUND
        }
        val oval = RectF(cx - r * 0.80f, cy - r * 0.72f, cx + r * 0.80f, cy + r * 0.88f)
        canvas.drawArc(oval, -52f, 284f, false, paint)
        canvas.drawLine(cx, cy - r * 0.94f, cx, cy - r * 0.06f, paint)
    }

    private fun drawShieldCheckIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        shieldColor: Int,
        checkColor: Int
    ) {
        val shield = Path().apply {
            moveTo(cx, cy - r * 0.96f)
            lineTo(cx + r * 0.82f, cy - r * 0.58f)
            lineTo(cx + r * 0.82f, cy + r * 0.06f)
            cubicTo(
                cx + r * 0.82f, cy + r * 0.58f,
                cx + r * 0.42f, cy + r * 0.88f,
                cx, cy + r * 1.02f
            )
            cubicTo(
                cx - r * 0.42f, cy + r * 0.88f,
                cx - r * 0.82f, cy + r * 0.58f,
                cx - r * 0.82f, cy + r * 0.06f
            )
            lineTo(cx - r * 0.82f, cy - r * 0.58f)
            close()
        }
        val shieldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = shieldColor
            style = Paint.Style.FILL
        }
        canvas.drawPath(shield, shieldPaint)

        // Crisp checkmark inside shield so ON state is unmistakable at a glance
        val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = checkColor
            style = Paint.Style.STROKE
            strokeWidth = (r * 0.22f).coerceAtLeast(2.6f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val checkPath = Path().apply {
            moveTo(cx - r * 0.34f, cy + r * 0.04f)
            lineTo(cx - r * 0.08f, cy + r * 0.30f)
            lineTo(cx + r * 0.38f, cy - r * 0.22f)
        }
        canvas.drawPath(checkPath, checkPaint)
    }

    private fun drawWavesIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (r * 0.22f).coerceAtLeast(2.6f)
            strokeCap = Paint.Cap.ROUND
        }
        val offsets = floatArrayOf(-0.46f, 0f, 0.46f)
        val path = Path()
        for (offset in offsets) {
            path.reset()
            val y = cy + r * offset
            val amp = r * 0.22f
            path.moveTo(cx - r * 0.82f, y)
            path.cubicTo(cx - r * 0.28f, y - amp, cx + r * 0.28f, y + amp, cx + r * 0.82f, y)
            canvas.drawPath(path, paint)
        }
    }

    private fun buildOrganicBlobPath(
        cx: Float,
        cy: Float,
        baseRadius: Float,
        wobbleAmp: Float,
        lobes: Int,
        phase: Float
    ): Path {
        val count = 18
        val xs = FloatArray(count)
        val ys = FloatArray(count)
        val secondary = (lobes - 2).coerceAtLeast(2)

        for (i in 0 until count) {
            val theta = (TWO_PI * i) / count
            val h1 = sin(theta * lobes + phase)
            val h2 = cos(theta * secondary - phase * 1.2f) * 0.35f
            val r = (baseRadius + wobbleAmp * (h1 + h2)).coerceAtLeast(8f)
            xs[i] = cx + r * cos(theta)
            ys[i] = cy + r * sin(theta)
        }

        val path = Path()
        path.moveTo(xs[0], ys[0])
        val tension = 1f / 6f
        for (i in 0 until count) {
            val p0 = (i - 1 + count) % count
            val p1 = i
            val p2 = (i + 1) % count
            val p3 = (i + 2) % count
            path.cubicTo(
                xs[p1] + (xs[p2] - xs[p0]) * tension,
                ys[p1] + (ys[p2] - ys[p0]) * tension,
                xs[p2] - (xs[p3] - xs[p1]) * tension,
                ys[p2] - (ys[p3] - ys[p1]) * tension,
                xs[p2],
                ys[p2]
            )
        }
        path.close()
        return path
    }

    private fun buildHorizonWavePath(
        w: Float,
        h: Float,
        baseY: Float,
        amp: Float,
        phase: Float,
        frequency: Float
    ): Path {
        val path = buildHorizonCrestPath(w, baseY, amp, phase, frequency)
        path.lineTo(w, h)
        path.lineTo(0f, h)
        path.close()
        return path
    }

    private fun buildHorizonCrestPath(
        w: Float,
        baseY: Float,
        amp: Float,
        phase: Float,
        frequency: Float
    ): Path {
        val path = Path()
        val segments = 6
        val stepX = w / segments
        val startY = baseY + sin(phase) * amp
        path.moveTo(0f, startY)
        var prevX = 0f
        var prevY = startY
        val twoPiFreq = TWO_PI * frequency
        for (i in 1..segments) {
            val x = i * stepX
            val angle = (i.toFloat() / segments) * twoPiFreq + phase
            val y = baseY + sin(angle) * amp
            path.cubicTo(prevX + stepX * 0.45f, prevY, x - stepX * 0.45f, y, x, y)
            prevX = x
            prevY = y
        }
        return path
    }

    fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    fun blendColors(from: Int, to: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val inv = 1f - t
        return Color.argb(
            (Color.alpha(from) * inv + Color.alpha(to) * t).toInt(),
            (Color.red(from) * inv + Color.red(to) * t).toInt(),
            (Color.green(from) * inv + Color.green(to) * t).toInt(),
            (Color.blue(from) * inv + Color.blue(to) * t).toInt()
        )
    }
}
