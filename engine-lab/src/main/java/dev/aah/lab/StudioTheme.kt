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

private val StudioLight = lightColorScheme(
    primary = Color(0xFF5647C6),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEAE7FA),
    onPrimaryContainer = Color(0xFF30236E),
    secondary = Color(0xFF5B5577),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFECE8F8),
    onSecondaryContainer = Color(0xFF29223E),
    tertiary = Color(0xFF226856),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDDF1E9),
    onTertiaryContainer = Color(0xFF153E33),
    error = Color(0xFFAB303A),
    onError = Color.White,
    errorContainer = Color(0xFFFDE6E8),
    onErrorContainer = Color(0xFF781E28),
    background = Color(0xFFF7F7FA),
    onBackground = Color(0xFF252534),
    surface = Color.White,
    onSurface = Color(0xFF252534),
    surfaceVariant = Color(0xFFEAE9F3),
    onSurfaceVariant = Color(0xFF5D5E71),
    surfaceDim = Color(0xFFE5E4ED),
    surfaceBright = Color.White,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF2F2F7),
    surfaceContainer = Color(0xFFEDEDF4),
    surfaceContainerHigh = Color(0xFFE8E7F0),
    surfaceContainerHighest = Color(0xFFE2E1EB),
    outline = Color(0xFF757588),
    outlineVariant = Color(0xFFDEDDE8),
    inverseSurface = Color(0xFF2E2D3C),
    inverseOnSurface = Color(0xFFF4F1FD),
    inversePrimary = Color(0xFFD2C9FF),
)

private val StudioDark = darkColorScheme(
    primary = Color(0xFFCAC0FF),
    onPrimary = Color(0xFF2C216F),
    primaryContainer = Color(0xFF433591),
    onPrimaryContainer = Color(0xFFEEE8FF),
    secondary = Color(0xFFCBC1ED),
    onSecondary = Color(0xFF2F2844),
    secondaryContainer = Color(0xFF403856),
    onSecondaryContainer = Color(0xFFE8DFFA),
    tertiary = Color(0xFF8DDBBE),
    onTertiary = Color(0xFF12392D),
    tertiaryContainer = Color(0xFF234D3F),
    onTertiaryContainer = Color(0xFFAEEDD3),
    error = Color(0xFFFFB1B6),
    onError = Color(0xFF5B1120),
    errorContainer = Color(0xFF7B2330),
    onErrorContainer = Color(0xFFFFE3E5),
    background = Color(0xFF14131A),
    onBackground = Color(0xFFF1EFF8),
    surface = Color(0xFF191820),
    onSurface = Color(0xFFF1EFF8),
    surfaceVariant = Color(0xFF353343),
    onSurfaceVariant = Color(0xFFC4C0D2),
    surfaceDim = Color(0xFF14131A),
    surfaceBright = Color(0xFF383645),
    surfaceContainerLowest = Color(0xFF100F16),
    surfaceContainerLow = Color(0xFF1D1C26),
    surfaceContainer = Color(0xFF242330),
    surfaceContainerHigh = Color(0xFF2A2937),
    surfaceContainerHighest = Color(0xFF323141),
    outline = Color(0xFF938EA6),
    outlineVariant = Color(0xFF3A3849),
    inverseSurface = Color(0xFFE7E3F2),
    inverseOnSurface = Color(0xFF2E2D3C),
    inversePrimary = Color(0xFF5647C6),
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
