package dev.aah.lab

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val LightAccent = Color(0xFF604CE3)

private val StudioLight = lightColorScheme(
    primary = LightAccent,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEFECFF),
    onPrimaryContainer = Color(0xFF4935B3),
    secondary = Color(0xFF526070),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF1F1F7),
    onSecondaryContainer = Color(0xFF29313C),
    tertiary = Color(0xFF666673),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE5E8EC),
    onTertiaryContainer = Color(0xFF29313C),
    error = Color(0xFFAB303A),
    onError = Color.White,
    errorContainer = Color(0xFFFDE6E8),
    onErrorContainer = Color(0xFF781E28),
    background = Color(0xFFFAFAFC),
    onBackground = Color(0xFF202027),
    surface = Color.White,
    onSurface = Color(0xFF202027),
    surfaceVariant = Color(0xFFE7EAEE),
    onSurfaceVariant = Color(0xFF666673),
    surfaceTint = Color.Transparent,
    surfaceDim = Color(0xFFE4E7E9),
    surfaceBright = Color.White,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8F8FB),
    surfaceContainer = Color(0xFFF1F1F7),
    surfaceContainerHigh = Color(0xFFE5E8EC),
    surfaceContainerHighest = Color(0xFFDDE1E6),
    outline = Color(0xFF71717F),
    outlineVariant = Color(0xFFEAEAF0),
    inverseSurface = Color(0xFF292E36),
    inverseOnSurface = Color(0xFFF8F8FB),
    inversePrimary = Color(0xFFD2C9FF),
)

private val StudioDark = darkColorScheme(
    primary = Color(0xFFCAC0FF),
    onPrimary = Color(0xFF2C216F),
    primaryContainer = Color(0xFF433591),
    onPrimaryContainer = Color(0xFFEEE8FF),
    secondary = Color(0xFFBEC8D7),
    onSecondary = Color(0xFF29313C),
    secondaryContainer = Color(0xFF2D3239),
    onSecondaryContainer = Color(0xFFE3E8EE),
    tertiary = Color(0xFFBFC5CE),
    onTertiary = Color(0xFF29313C),
    tertiaryContainer = Color(0xFF2E3238),
    onTertiaryContainer = Color(0xFFE3E8EE),
    error = Color(0xFFFFB1B6),
    onError = Color(0xFF5B1120),
    errorContainer = Color(0xFF7B2330),
    onErrorContainer = Color(0xFFFFE3E5),
    background = Color(0xFF17191B),
    onBackground = Color(0xFFEDEFF2),
    surface = Color(0xFF1D1F22),
    onSurface = Color(0xFFEDEFF2),
    surfaceVariant = Color(0xFF2F3339),
    onSurfaceVariant = Color(0xFFBFC5CE),
    surfaceTint = Color.Transparent,
    surfaceDim = Color(0xFF17191B),
    surfaceBright = Color(0xFF393D43),
    surfaceContainerLowest = Color(0xFF131517),
    surfaceContainerLow = Color(0xFF222428),
    surfaceContainer = Color(0xFF282B30),
    surfaceContainerHigh = Color(0xFF2E3238),
    surfaceContainerHighest = Color(0xFF363B43),
    outline = Color(0xFF9099A6),
    outlineVariant = Color(0xFF3A3F47),
    inverseSurface = Color(0xFFE5E8EC),
    inverseOnSurface = Color(0xFF292E36),
    inversePrimary = LightAccent,
)

@OptIn(ExperimentalTextApi::class)
private val StudioFont = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { weight ->
        Font(
            R.font.studio_oppo_sans,
            weight = weight,
            variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
        )
    }
)

private fun studioText(
    size: Int,
    lineHeight: Int,
    weight: FontWeight = FontWeight.Normal,
    letterSpacing: Double = 0.0,
) = TextStyle(
    fontFamily = StudioFont,
    fontWeight = weight,
    fontSynthesis = FontSynthesis.None,
    fontSize = size.sp,
    lineHeight = lineHeight.sp,
    letterSpacing = letterSpacing.sp,
)

private val StudioTypography = Typography(
    displayLarge = studioText(50, 58, FontWeight.Bold, -1.5),
    displayMedium = studioText(42, 50, FontWeight.Bold, -1.1),
    displaySmall = studioText(36, 44, FontWeight.Bold, -0.8),
    headlineLarge = studioText(32, 40, FontWeight.Bold, -0.5),
    headlineMedium = studioText(28, 36, FontWeight.SemiBold, -0.4),
    headlineSmall = studioText(24, 32, FontWeight.SemiBold, -0.25),
    titleLarge = studioText(21, 29, FontWeight.SemiBold),
    titleMedium = studioText(16, 24, FontWeight.SemiBold),
    titleSmall = studioText(14, 22, FontWeight.SemiBold),
    bodyLarge = studioText(16, 25),
    bodyMedium = studioText(14, 22),
    bodySmall = studioText(12, 19),
    labelLarge = studioText(14, 20, FontWeight.Medium),
    labelMedium = studioText(12, 18, FontWeight.Medium),
    labelSmall = studioText(11, 16, FontWeight.Medium, 0.15),
)

private val StudioShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(26.dp),
)

@Composable
internal fun StudioTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) StudioDark else StudioLight,
        typography = StudioTypography,
        shapes = StudioShapes,
        content = content,
    )
}

@Composable
internal fun StudioFontLicense(onDismiss: () -> Unit) {
    val resources = LocalContext.current.resources
    val license = remember(resources) {
        resources.openRawResource(R.raw.studio_oppo_sans_license).bufferedReader().use { it.readText() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("OPPO Sans 4.0 字体授权") },
        text = {
            SelectionContainer {
                Text(
                    text = license,
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
