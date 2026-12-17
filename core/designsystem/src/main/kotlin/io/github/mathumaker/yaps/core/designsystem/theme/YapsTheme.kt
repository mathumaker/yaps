package io.github.mathumaker.yaps.core.designsystem.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mathumaker.yaps.core.model.CandidateColorToken

/**
 * YAPS Design System tokens (initially prototyped with StitchAI).
 * Porcelain White light theme + Deep Graphite dark mode + dedicated Deep Graphite Studio canvas.
 */
object YapsColors {
    val Primary = Color(0xFF8FA8FF)
    val OnPrimary = Color(0xFF0E1629)
    val PrimaryContainer = Color(0xFFE8EEFF)
    val OnPrimaryContainer = Color(0xFF1B2E6B)

    val Success = Color(0xFF6EE7B7)
    val OnSuccess = Color(0xFF064E3B)
    val SuccessContainer = Color(0xFFD1FAE5)
    val OnSuccessContainer = Color(0xFF065F46)

    val Warning = Color(0xFFFCD34D)
    val OnWarning = Color(0xFF451A03)

    val Danger = Color(0xFFFDA4AF)
    val OnDanger = Color(0xFF4C0519)
    val DangerStrong = Color(0xFFF43F5E)
    val FingerMaskFill = Color(0x61F43F5E) // rgba(244, 63, 94, 0.38)
    val FingerMaskStroke = Color(0xFFF43F5E)

    // Candidate Box Palette
    val CandidateCyan = Color(0xFF67E8F9)
    val CandidateAmber = Color(0xFFFCD34D)
    val CandidateRose = Color(0xFFFDA4AF)
    val CandidateEmerald = Color(0xFF6EE7B7)

    // Signature Iridescent Text-Unskew Gradient Stops
    val IridescentViolet = Color(0xFFA78BFA)
    val IridescentCyan = Color(0xFF67E8F9)
    val IridescentAmber = Color(0xFFFDE68A)

    val IridescentBrush: Brush = Brush.linearGradient(
        colors = listOf(IridescentViolet, IridescentCyan, IridescentAmber),
    )

    // Deep Graphite Studio Surfaces (Always dark for Camera & Editor)
    val StudioCanvas = Color(0xFF111315)
    val StudioSurface = Color(0xFF141619)
    val StudioElevated = Color(0xFF1E2126)
    val StudioBorder = Color(0xFF2A2E35)
    val OnStudio = Color(0xFFF8FAFC)
    val StudioMuted = Color(0xFF94A3B8)

    // Light Surfaces (Porcelain White)
    val LightSurface = Color(0xFFFAFAFA)
    val LightSurfaceLowest = Color(0xFFFFFFFF)
    val LightSurfaceLow = Color(0xFFF4F5F7)
    val LightSurfaceContainer = Color(0xFFECEEF1)
    val LightSurfaceHigh = Color(0xFFE2E5E9)
    val LightOnSurface = Color(0xFF111315)
    val LightOnSurfaceVariant = Color(0xFF687076)
    val LightOutline = Color(0xFF889096)
    val LightOutlineVariant = Color(0xFFE4E6EA)

    // Dark Surfaces (Deep Graphite)
    val DarkSurface = Color(0xFF111315)
    val DarkSurfaceLowest = Color(0xFF181B20)
    val DarkSurfaceLow = Color(0xFF141619)
    val DarkSurfaceContainer = Color(0xFF1E2126)
    val DarkSurfaceHigh = Color(0xFF282C33)
    val DarkOnSurface = Color(0xFFF8FAFC)
    val DarkOnSurfaceVariant = Color(0xFF94A3B8)
    val DarkOutline = Color(0xFF64748B)
    val DarkOutlineVariant = Color(0xFF2A2E35)

    fun colorForCandidate(token: CandidateColorToken): Color = when (token) {
        CandidateColorToken.CANDIDATE_CYAN -> CandidateCyan
        CandidateColorToken.CANDIDATE_AMBER -> CandidateAmber
        CandidateColorToken.CANDIDATE_ROSE -> CandidateRose
        CandidateColorToken.CANDIDATE_EMERALD -> CandidateEmerald
        CandidateColorToken.TEXT_UNSKEW_GRADIENT -> IridescentViolet
    }
}

private val YapsLightColorScheme = lightColorScheme(
    primary = YapsColors.Primary,
    onPrimary = YapsColors.OnPrimary,
    primaryContainer = YapsColors.PrimaryContainer,
    onPrimaryContainer = YapsColors.OnPrimaryContainer,
    secondary = YapsColors.CandidateCyan,
    onSecondary = YapsColors.OnPrimary,
    tertiary = YapsColors.IridescentViolet,
    onTertiary = Color.White,
    background = YapsColors.LightSurface,
    onBackground = YapsColors.LightOnSurface,
    surface = YapsColors.LightSurface,
    onSurface = YapsColors.LightOnSurface,
    surfaceVariant = YapsColors.LightSurfaceLow,
    onSurfaceVariant = YapsColors.LightOnSurfaceVariant,
    surfaceContainerLowest = YapsColors.LightSurfaceLowest,
    surfaceContainerLow = YapsColors.LightSurfaceLow,
    surfaceContainer = YapsColors.LightSurfaceContainer,
    surfaceContainerHigh = YapsColors.LightSurfaceHigh,
    outline = YapsColors.LightOutline,
    outlineVariant = YapsColors.LightOutlineVariant,
    error = YapsColors.DangerStrong,
    onError = Color.White,
    errorContainer = Color(0xFFFFE4E6),
    onErrorContainer = YapsColors.OnDanger,
)

private val YapsDarkColorScheme = darkColorScheme(
    primary = YapsColors.Primary,
    onPrimary = YapsColors.OnPrimary,
    primaryContainer = Color(0xFF1E2A4A),
    onPrimaryContainer = YapsColors.PrimaryContainer,
    secondary = YapsColors.CandidateCyan,
    onSecondary = YapsColors.OnPrimary,
    tertiary = YapsColors.IridescentViolet,
    onTertiary = YapsColors.OnPrimary,
    background = YapsColors.DarkSurface,
    onBackground = YapsColors.DarkOnSurface,
    surface = YapsColors.DarkSurface,
    onSurface = YapsColors.DarkOnSurface,
    surfaceVariant = YapsColors.DarkSurfaceContainer,
    onSurfaceVariant = YapsColors.DarkOnSurfaceVariant,
    surfaceContainerLowest = YapsColors.DarkSurfaceLowest,
    surfaceContainerLow = YapsColors.DarkSurfaceLow,
    surfaceContainer = YapsColors.DarkSurfaceContainer,
    surfaceContainerHigh = YapsColors.DarkSurfaceHigh,
    outline = YapsColors.DarkOutline,
    outlineVariant = YapsColors.DarkOutlineVariant,
    error = YapsColors.Danger,
    onError = YapsColors.OnDanger,
    errorContainer = Color(0xFF3F121D),
    onErrorContainer = YapsColors.Danger,
)

@Immutable
data class YapsMonoTypography(
    val monoLg: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 24.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 28.sp,
        letterSpacing = (-0.5).sp,
        fontFeatureSettings = "tnum",
    ),
    val monoMd: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum",
    ),
    val monoSm: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 14.sp,
        fontFeatureSettings = "tnum",
    ),
)

val LocalYapsMono = staticCompositionLocalOf { YapsMonoTypography() }

val YapsTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 28.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 34.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 22.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 28.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 18.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 24.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 15.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 20.sp,
        letterSpacing = (-0.1).sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 14.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 12.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 16.sp,
        letterSpacing = 0.1.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp,
    ),
)

// Architectural radii from YAPS: 4dp sm, 6dp md/default, 8dp lg/xl
val YapsShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(4.dp),
    medium = RoundedCornerShape(6.dp),
    large = RoundedCornerShape(8.dp),
    extraLarge = RoundedCornerShape(8.dp),
)

@Composable
fun YapsTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val scheme = if (darkTheme) YapsDarkColorScheme else YapsLightColorScheme
    CompositionLocalProvider(LocalYapsMono provides YapsMonoTypography()) {
        MaterialTheme(
            colorScheme = scheme,
            typography = YapsTypography,
            shapes = YapsShapes,
            content = content,
        )
    }
}
