package com.wavevpn.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.toPath
import com.example.R
import com.wavevpn.app.domain.model.ThemeMode

// Bioluminescent Ocean Palette (Light)
val OceanLightPrimary = Color(0xFF006877)
val OceanLightOnPrimary = Color(0xFFFFFFFF)
val OceanLightPrimaryContainer = Color(0xFF9EEFFF)
val OceanLightOnPrimaryContainer = Color(0xFF001F25)

val OceanLightSecondary = Color(0xFF006B5D)
val OceanLightOnSecondary = Color(0xFFFFFFFF)
val OceanLightSecondaryContainer = Color(0xFF7AF8DF)
val OceanLightOnSecondaryContainer = Color(0xFF00201B)

val OceanLightTertiary = Color(0xFFBA4A2E)
val OceanLightOnTertiary = Color(0xFFFFFFFF)
val OceanLightTertiaryContainer = Color(0xFFFFDBD1)
val OceanLightOnTertiaryContainer = Color(0xFF3E0B00)

val OceanLightBackground = Color(0xFFF3FAFB)
val OceanLightOnBackground = Color(0xFF0D1D21)
val OceanLightSurface = Color(0xFFF3FAFB)
val OceanLightOnSurface = Color(0xFF0D1D21)
val OceanLightSurfaceVariant = Color(0xFFD8E8EC)
val OceanLightOnSurfaceVariant = Color(0xFF3D4D52)
val OceanLightSurfaceContainerLowest = Color(0xFFFFFFFF)
val OceanLightSurfaceContainerLow = Color(0xFFECF6F8)
val OceanLightSurfaceContainer = Color(0xFFE4F1F4)
val OceanLightSurfaceContainerHigh = Color(0xFFDCEBEE)
val OceanLightSurfaceContainerHighest = Color(0xFFD2E4E8)
val OceanLightOutline = Color(0xFF6D7E83)
val OceanLightOutlineVariant = Color(0xFFBCCDD1)

// Bioluminescent Abyss Palette (Dark)
val OceanDarkPrimary = Color(0xFF53DCF0)
val OceanDarkOnPrimary = Color(0xFF00363F)
val OceanDarkPrimaryContainer = Color(0xFF004F5B)
val OceanDarkOnPrimaryContainer = Color(0xFFA7F1FF)

val OceanDarkSecondary = Color(0xFF5CE2C7)
val OceanDarkOnSecondary = Color(0xFF00382F)
val OceanDarkSecondaryContainer = Color(0xFF005145)
val OceanDarkOnSecondaryContainer = Color(0xFF83FFE4)

val OceanDarkTertiary = Color(0xFFFFB4A0)
val OceanDarkOnTertiary = Color(0xFF631C0A)
val OceanDarkTertiaryContainer = Color(0xFF88321C)
val OceanDarkOnTertiaryContainer = Color(0xFFFFDBD1)

val OceanDarkBackground = Color(0xFF061318)
val OceanDarkOnBackground = Color(0xFFDFEEF2)
val OceanDarkSurface = Color(0xFF061318)
val OceanDarkOnSurface = Color(0xFFDFEEF2)
val OceanDarkSurfaceVariant = Color(0xFF1A2F36)
val OceanDarkOnSurfaceVariant = Color(0xFFB5C9CE)
val OceanDarkSurfaceContainerLowest = Color(0xFF040D11)
val OceanDarkSurfaceContainerLow = Color(0xFF0C1B22)
val OceanDarkSurfaceContainer = Color(0xFF10222A)
val OceanDarkSurfaceContainerHigh = Color(0xFF172C36)
val OceanDarkSurfaceContainerHighest = Color(0xFF203742)
val OceanDarkOutline = Color(0xFF7D9298)
val OceanDarkOutlineVariant = Color(0xFF31474F)

private val WaveLightColorScheme = lightColorScheme(
    primary = OceanLightPrimary,
    onPrimary = OceanLightOnPrimary,
    primaryContainer = OceanLightPrimaryContainer,
    onPrimaryContainer = OceanLightOnPrimaryContainer,
    secondary = OceanLightSecondary,
    onSecondary = OceanLightOnSecondary,
    secondaryContainer = OceanLightSecondaryContainer,
    onSecondaryContainer = OceanLightOnSecondaryContainer,
    tertiary = OceanLightTertiary,
    onTertiary = OceanLightOnTertiary,
    tertiaryContainer = OceanLightTertiaryContainer,
    onTertiaryContainer = OceanLightOnTertiaryContainer,
    background = OceanLightBackground,
    onBackground = OceanLightOnBackground,
    surface = OceanLightSurface,
    onSurface = OceanLightOnSurface,
    surfaceVariant = OceanLightSurfaceVariant,
    onSurfaceVariant = OceanLightOnSurfaceVariant,
    surfaceContainerLowest = OceanLightSurfaceContainerLowest,
    surfaceContainerLow = OceanLightSurfaceContainerLow,
    surfaceContainer = OceanLightSurfaceContainer,
    surfaceContainerHigh = OceanLightSurfaceContainerHigh,
    surfaceContainerHighest = OceanLightSurfaceContainerHighest,
    outline = OceanLightOutline,
    outlineVariant = OceanLightOutlineVariant
)

private val WaveDarkColorScheme = darkColorScheme(
    primary = OceanDarkPrimary,
    onPrimary = OceanDarkOnPrimary,
    primaryContainer = OceanDarkPrimaryContainer,
    onPrimaryContainer = OceanDarkOnPrimaryContainer,
    secondary = OceanDarkSecondary,
    onSecondary = OceanDarkOnSecondary,
    secondaryContainer = OceanDarkSecondaryContainer,
    onSecondaryContainer = OceanDarkOnSecondaryContainer,
    tertiary = OceanDarkTertiary,
    onTertiary = OceanDarkOnTertiary,
    tertiaryContainer = OceanDarkTertiaryContainer,
    onTertiaryContainer = OceanDarkOnTertiaryContainer,
    background = OceanDarkBackground,
    onBackground = OceanDarkOnBackground,
    surface = OceanDarkSurface,
    onSurface = OceanDarkOnSurface,
    surfaceVariant = OceanDarkSurfaceVariant,
    onSurfaceVariant = OceanDarkOnSurfaceVariant,
    surfaceContainerLowest = OceanDarkSurfaceContainerLowest,
    surfaceContainerLow = OceanDarkSurfaceContainerLow,
    surfaceContainer = OceanDarkSurfaceContainer,
    surfaceContainerHigh = OceanDarkSurfaceContainerHigh,
    surfaceContainerHighest = OceanDarkSurfaceContainerHighest,
    outline = OceanDarkOutline,
    outlineVariant = OceanDarkOutlineVariant
)

// Soft Warm Apricot & Creamy Beige Palette (Light)
val WarmBeigePrimary = Color(0xFFC96A32)
val WarmBeigeOnPrimary = Color(0xFFFFFFFF)
val WarmBeigePrimaryContainer = Color(0xFFFADBC5)
val WarmBeigeOnPrimaryContainer = Color(0xFF3B1805)

val WarmBeigeSecondary = Color(0xFFA86A3D)
val WarmBeigeOnSecondary = Color(0xFFFFFFFF)
val WarmBeigeSecondaryContainer = Color(0xFFF4DEC9)
val WarmBeigeOnSecondaryContainer = Color(0xFF331B0A)

val WarmBeigeTertiary = Color(0xFFBA7D4C)
val WarmBeigeOnTertiary = Color(0xFFFFFFFF)
val WarmBeigeTertiaryContainer = Color(0xFFF6E3CE)
val WarmBeigeOnTertiaryContainer = Color(0xFF36200D)

val WarmBeigeBackground = Color(0xFFFAF3EA)
val WarmBeigeOnBackground = Color(0xFF291C12)
val WarmBeigeSurface = Color(0xFFFAF3EA)
val WarmBeigeOnSurface = Color(0xFF291C12)
val WarmBeigeSurfaceVariant = Color(0xFFE7D6C4)
val WarmBeigeOnSurfaceVariant = Color(0xFF5D4A3B)
val WarmBeigeSurfaceContainerLowest = Color(0xFFFFFDF9)
val WarmBeigeSurfaceContainerLow = Color(0xFFF6ECE0)
val WarmBeigeSurfaceContainer = Color(0xFFEFE2D2)
val WarmBeigeSurfaceContainerHigh = Color(0xFFE8D8C5)
val WarmBeigeSurfaceContainerHighest = Color(0xFFE0CCB6)
val WarmBeigeOutline = Color(0xFF8C7563)
val WarmBeigeOutlineVariant = Color(0xFFD6C2AE)

// Cozy Espresso & Soft Peach-Amber Palette (Dark)
val WarmDarkPrimary = Color(0xFFF0A472)
val WarmDarkOnPrimary = Color(0xFF431C05)
val WarmDarkPrimaryContainer = Color(0xFF663213)
val WarmDarkOnPrimaryContainer = Color(0xFFFFDEC8)

val WarmDarkSecondary = Color(0xFFDDB898)
val WarmDarkOnSecondary = Color(0xFF3B2413)
val WarmDarkSecondaryContainer = Color(0xFF543925)
val WarmDarkOnSecondaryContainer = Color(0xFFF7DFC9)

val WarmDarkTertiary = Color(0xFFE4B68A)
val WarmDarkOnTertiary = Color(0xFF3E240B)
val WarmDarkTertiaryContainer = Color(0xFF593818)
val WarmDarkOnTertiaryContainer = Color(0xFFFCE3C9)

val WarmDarkBackground = Color(0xFF17110D)
val WarmDarkOnBackground = Color(0xFFF4E7DA)
val WarmDarkSurface = Color(0xFF17110D)
val WarmDarkOnSurface = Color(0xFFF4E7DA)
val WarmDarkSurfaceVariant = Color(0xFF352820)
val WarmDarkOnSurfaceVariant = Color(0xFFCBB8A6)
val WarmDarkSurfaceContainerLowest = Color(0xFF110C09)
val WarmDarkSurfaceContainerLow = Color(0xFF1F1712)
val WarmDarkSurfaceContainer = Color(0xFF261D17)
val WarmDarkSurfaceContainerHigh = Color(0xFF2F241D)
val WarmDarkSurfaceContainerHighest = Color(0xFF392C24)
val WarmDarkOutline = Color(0xFF968170)
val WarmDarkOutlineVariant = Color(0xFF4E3E33)

private val WaveWarmBeigeColorScheme = lightColorScheme(
    primary = WarmBeigePrimary,
    onPrimary = WarmBeigeOnPrimary,
    primaryContainer = WarmBeigePrimaryContainer,
    onPrimaryContainer = WarmBeigeOnPrimaryContainer,
    secondary = WarmBeigeSecondary,
    onSecondary = WarmBeigeOnSecondary,
    secondaryContainer = WarmBeigeSecondaryContainer,
    onSecondaryContainer = WarmBeigeOnSecondaryContainer,
    tertiary = WarmBeigeTertiary,
    onTertiary = WarmBeigeOnTertiary,
    tertiaryContainer = WarmBeigeTertiaryContainer,
    onTertiaryContainer = WarmBeigeOnTertiaryContainer,
    background = WarmBeigeBackground,
    onBackground = WarmBeigeOnBackground,
    surface = WarmBeigeSurface,
    onSurface = WarmBeigeOnSurface,
    surfaceVariant = WarmBeigeSurfaceVariant,
    onSurfaceVariant = WarmBeigeOnSurfaceVariant,
    surfaceContainerLowest = WarmBeigeSurfaceContainerLowest,
    surfaceContainerLow = WarmBeigeSurfaceContainerLow,
    surfaceContainer = WarmBeigeSurfaceContainer,
    surfaceContainerHigh = WarmBeigeSurfaceContainerHigh,
    surfaceContainerHighest = WarmBeigeSurfaceContainerHighest,
    outline = WarmBeigeOutline,
    outlineVariant = WarmBeigeOutlineVariant
)

private val WaveWarmDarkColorScheme = darkColorScheme(
    primary = WarmDarkPrimary,
    onPrimary = WarmDarkOnPrimary,
    primaryContainer = WarmDarkPrimaryContainer,
    onPrimaryContainer = WarmDarkOnPrimaryContainer,
    secondary = WarmDarkSecondary,
    onSecondary = WarmDarkOnSecondary,
    secondaryContainer = WarmDarkSecondaryContainer,
    onSecondaryContainer = WarmDarkOnSecondaryContainer,
    tertiary = WarmDarkTertiary,
    onTertiary = WarmDarkOnTertiary,
    tertiaryContainer = WarmDarkTertiaryContainer,
    onTertiaryContainer = WarmDarkOnTertiaryContainer,
    background = WarmDarkBackground,
    onBackground = WarmDarkOnBackground,
    surface = WarmDarkSurface,
    onSurface = WarmDarkOnSurface,
    surfaceVariant = WarmDarkSurfaceVariant,
    onSurfaceVariant = WarmDarkOnSurfaceVariant,
    surfaceContainerLowest = WarmDarkSurfaceContainerLowest,
    surfaceContainerLow = WarmDarkSurfaceContainerLow,
    surfaceContainer = WarmDarkSurfaceContainer,
    surfaceContainerHigh = WarmDarkSurfaceContainerHigh,
    surfaceContainerHighest = WarmDarkSurfaceContainerHighest,
    outline = WarmDarkOutline,
    outlineVariant = WarmDarkOutlineVariant
)

// Bundled Google Fonts (Cyrillic + Latin)
val WaveDisplayFontFamily = FontFamily(Font(R.font.rubik, FontWeight.Normal))
val WaveBodyFontFamily = FontFamily(Font(R.font.manrope, FontWeight.Normal))
val WaveMonoFontFamily = FontFamily(Font(R.font.jetbrains_mono, FontWeight.Normal))

val WaveTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = WaveDisplayFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 44.sp,
        lineHeight = 50.sp,
        letterSpacing = (-0.5).sp
    ),
    displayMedium = TextStyle(
        fontFamily = WaveDisplayFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.3).sp
    ),
    headlineLarge = TextStyle(
        fontFamily = WaveDisplayFontFamily,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp
    ),
    headlineMedium = TextStyle(
        fontFamily = WaveDisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp
    ),
    headlineSmall = TextStyle(
        fontFamily = WaveDisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp
    ),
    titleLarge = TextStyle(
        fontFamily = WaveDisplayFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp
    ),
    titleMedium = TextStyle(
        fontFamily = WaveBodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    titleSmall = TextStyle(
        fontFamily = WaveBodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = WaveBodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = WaveBodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = WaveBodyFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = WaveBodyFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = WaveBodyFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = WaveMonoFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp
    )
)

// Expressive Shape Scale (extraSmall -> extraLarge, generous 28dp+ cards)
val WaveShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(18.dp),
    medium = RoundedCornerShape(24.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(36.dp)
)

/**
 * Thread-safe Compose Shape backed by Material 3 Expressive RoundedPolygon.
 */
class RoundedPolygonComposeShape(
    private val polygon: RoundedPolygon
) : Shape {
    private val bounds: FloatArray = polygon.calculateBounds()
    private val maxDim: Float = maxOf(bounds[2] - bounds[0], bounds[3] - bounds[1]).coerceAtLeast(0.001f)

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density
    ): Outline {
        val androidPath = polygon.toPath()
        val localMatrix = Matrix().apply {
            postTranslate(-bounds[0], -bounds[1])
            postScale(size.width / maxDim, size.height / maxDim)
        }
        androidPath.transform(localMatrix)
        return Outline.Generic(androidPath.asComposePath())
    }
}

object WaveOrganicShapes {
    // Hardware-accelerated continuous squircle-like shape for zero-allocation 120fps scrolling
    val Squircle: Shape = RoundedCornerShape(percent = 34)

    val SoftHexagon: Shape = RoundedPolygonComposeShape(
        RoundedPolygon(
            numVertices = 6,
            rounding = CornerRounding(radius = 0.38f, smoothing = 0.75f)
        )
    )

    val OrganicPill = RoundedCornerShape(percent = 50)
    val ExpressiveCard = RoundedCornerShape(28.dp)
    val ExpressiveHeroCard = RoundedCornerShape(34.dp)
}

/**
 * Expressive Material 3 spring motion tokens for WaveVPN transitions and interactions.
 */
@Immutable
data class WaveMotionScheme(
    val fastSpatial: SpringSpec<Float> = spring(dampingRatio = 0.6f, stiffness = 800f),
    val defaultSpatial: SpringSpec<Float> = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = 380f),
    val slowSpatial: SpringSpec<Float> = spring(dampingRatio = 0.75f, stiffness = 180f),
    val defaultEffects: SpringSpec<Float> = spring(dampingRatio = 1.0f, stiffness = 1600f)
)

val LocalWaveMotionScheme = staticCompositionLocalOf { WaveMotionScheme() }
val LocalReducedAnimations = staticCompositionLocalOf { false }

fun isThemeModeDark(context: Context, themeMode: ThemeMode): Boolean {
    val systemDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES
    return when (themeMode) {
        ThemeMode.LIGHT, ThemeMode.WARM_BEIGE -> false
        ThemeMode.DARK, ThemeMode.WARM_DARK -> true
        ThemeMode.SYSTEM, ThemeMode.DYNAMIC -> systemDark
    }
}

fun resolveWindowSurfaceColorArgb(
    context: Context,
    themeMode: ThemeMode
): Int {
    val useDark = isThemeModeDark(context, themeMode)
    val surfaceColor = when {
        themeMode == ThemeMode.WARM_BEIGE -> WarmBeigeSurface
        themeMode == ThemeMode.WARM_DARK -> WarmDarkSurface
        themeMode == ThemeMode.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            runCatching {
                if (useDark) dynamicDarkColorScheme(context).surface else dynamicLightColorScheme(context).surface
            }.getOrElse {
                if (useDark) OceanDarkSurface else OceanLightSurface
            }
        }
        useDark -> OceanDarkSurface
        else -> OceanLightSurface
    }
    return surfaceColor.toArgb()
}

private val SoftRippleAlpha = RippleAlpha(
    draggedAlpha = 0.08f,
    focusedAlpha = 0.06f,
    hoveredAlpha = 0.05f,
    pressedAlpha = 0.08f
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WaveVpnTheme(
    themeMode: ThemeMode = ThemeMode.DYNAMIC,
    reducedAnimations: Boolean = false,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode) {
        ThemeMode.LIGHT, ThemeMode.WARM_BEIGE -> false
        ThemeMode.DARK, ThemeMode.WARM_DARK -> true
        ThemeMode.SYSTEM, ThemeMode.DYNAMIC -> systemDark
    }

    val context = LocalContext.current
    val view = LocalView.current
    val colorScheme = remember(themeMode, useDark, context) {
        when {
            themeMode == ThemeMode.WARM_BEIGE -> WaveWarmBeigeColorScheme
            themeMode == ThemeMode.WARM_DARK -> WaveWarmDarkColorScheme
            themeMode == ThemeMode.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            }
            useDark -> WaveDarkColorScheme
            else -> WaveLightColorScheme
        }
    }

    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            window.setBackgroundDrawable(ColorDrawable(colorScheme.surface.toArgb()))
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !useDark
            insetsController.isAppearanceLightNavigationBars = !useDark
        }
    }

    val rippleConfiguration = remember(colorScheme.primary) {
        RippleConfiguration(
            color = colorScheme.primary,
            rippleAlpha = SoftRippleAlpha
        )
    }

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = WaveShapes,
        typography = WaveTypography
    ) {
        CompositionLocalProvider(
            LocalWaveMotionScheme provides WaveMotionScheme(),
            LocalReducedAnimations provides reducedAnimations,
            LocalRippleConfiguration provides rippleConfiguration,
            content = content
        )
    }
}
