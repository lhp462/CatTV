package cattv.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import cattv.model.Platform
import cattv.state.ThemeMode
import cattv.ui.system.LocalIsTv
import cattv.ui.system.SystemBarsEffect

/**
 * Semantic design tokens shared by every screen so surfaces, text tiers, focus and accents stay consistent.
 * All values are flat colors / cheap gradients (no blur), keeping the UI locked at 60fps on Mali-G31 class TV GPUs.
 */
@Immutable
data class CatTvPalette(
  val isDark: Boolean,
  /** App canvas. */
  val canvas: Color,
  /** Base card / panel surface. */
  val surface: Color,
  /** Raised surface (focused card, popovers). */
  val surfaceRaised: Color,
  /** Idle chips, inputs, placeholders. */
  val surfaceMuted: Color,
  /** Glass overlay used on top of video / imagery. */
  val glass: Color,
  val hairline: Color,
  val hairlineStrong: Color,
  val textPrimary: Color,
  val textSecondary: Color,
  val textTertiary: Color,
  val accent: Color,
  val accentSoft: Color,
  val onAccent: Color,
  /** TV focus: bright "lift" surface + its readable content color. */
  val focus: Color,
  val onFocus: Color,
  val live: Color,
  val placeholder: Color,
)

@Immutable
data class CatTvExtras(
  val accentGradient: Brush,
  val palette: CatTvPalette,
)

private val LocalExtras = staticCompositionLocalOf<CatTvExtras> {
  error("CatTvExtras not provided")
}

val MaterialTheme.catTvExtras: CatTvExtras
  @Composable get() = LocalExtras.current

/** Shortcut to the semantic palette: `MaterialTheme.catTv.surface` etc. */
val MaterialTheme.catTv: CatTvPalette
  @Composable get() = LocalExtras.current.palette

fun platformBrandColor(platform: Platform): Color = when (platform) {
  Platform.Douyu -> CatTvColors.BrandDouyu
  Platform.Huya -> CatTvColors.BrandHuya
  Platform.Douyin -> CatTvColors.BrandDouyin
  Platform.Bilibili -> CatTvColors.BrandBilibili
  Platform.Custom -> CatTvColors.BrandCustom
}

private val NightPalette = CatTvPalette(
  isDark = true,
  canvas = CatTvColors.NightBgPrimary,
  surface = CatTvColors.NightBgSecondary,
  surfaceRaised = Color(0xFF1C2230),
  surfaceMuted = Color(0xFF161B25),
  glass = Color(0xB80B0E15),
  hairline = Color.White.copy(alpha = 0.07f),
  hairlineStrong = Color.White.copy(alpha = 0.14f),
  textPrimary = CatTvColors.NightTextPrimary,
  textSecondary = CatTvColors.NightTextSecondary,
  textTertiary = Color(0xFF8993A6),
  accent = CatTvColors.NightAccent,
  accentSoft = CatTvColors.NightAccent.copy(alpha = 0.14f),
  onAccent = Color(0xFF0A0F05),
  focus = Color(0xFFF7F8FA),
  onFocus = Color(0xFF0B0E14),
  live = CatTvColors.StatusLive,
  placeholder = Color.White.copy(alpha = 0.05f),
)

private val DayPalette = CatTvPalette(
  isDark = false,
  canvas = CatTvColors.DayBgPrimary,
  surface = CatTvColors.DayBgSecondary,
  surfaceRaised = Color.White,
  surfaceMuted = CatTvColors.DayBgTertiary,
  glass = Color(0xE6FFFFFF),
  hairline = Color.Black.copy(alpha = 0.07f),
  hairlineStrong = Color.Black.copy(alpha = 0.14f),
  textPrimary = CatTvColors.DayTextPrimary,
  textSecondary = CatTvColors.DayTextSecondary,
  textTertiary = Color(0xFF667085),
  accent = CatTvColors.DayAccent,
  accentSoft = CatTvColors.DayAccent.copy(alpha = 0.12f),
  onAccent = Color.White,
  focus = Color(0xFF111723),
  onFocus = Color.White,
  live = Color(0xFFE5354A),
  placeholder = Color.Black.copy(alpha = 0.05f),
)

private fun dayScheme(): ColorScheme = lightColorScheme(
  primary = CatTvColors.DayAccent,
  onPrimary = Color.White,
  secondary = CatTvColors.DayBgTertiary,
  onSecondary = CatTvColors.DayTextPrimary,
  background = CatTvColors.DayBgPrimary,
  onBackground = CatTvColors.DayTextPrimary,
  surface = CatTvColors.DayBgSecondary,
  onSurface = CatTvColors.DayTextPrimary,
  surfaceVariant = CatTvColors.DayBgTertiary,
  onSurfaceVariant = CatTvColors.DayTextSecondary,
  outline = CatTvColors.DayBorder,
)

private fun nightScheme(): ColorScheme = darkColorScheme(
  primary = CatTvColors.NightAccent,
  onPrimary = Color(0xFF0A0F05),
  secondary = CatTvColors.NightBgTertiary,
  onSecondary = CatTvColors.NightTextPrimary,
  background = CatTvColors.NightBgPrimary,
  onBackground = CatTvColors.NightTextPrimary,
  surface = CatTvColors.NightBgSecondary,
  onSurface = CatTvColors.NightTextPrimary,
  surfaceVariant = CatTvColors.NightBgTertiary,
  onSurfaceVariant = CatTvColors.NightTextSecondary,
  outline = CatTvColors.NightBorder,
)

/**
 * Refined type ramp: lighter weights + slight negative tracking on display sizes reads more premium than
 * all-Black headings, while TV gets a +8% size bump for 3m viewing distance.
 */
private fun catTvTypography(isTv: Boolean, large: Boolean): Typography {
  val k = (if (isTv) 1.08f else 1.0f) * (if (large) 1.12f else 1f)
  fun s(v: Float) = (v * k).sp
  val base = Typography()
  return base.copy(
    displaySmall = TextStyle(fontSize = s(34f), lineHeight = s(42f), fontWeight = FontWeight.Bold, letterSpacing = (-0.02).em),
    headlineMedium = TextStyle(fontSize = s(28f), lineHeight = s(36f), fontWeight = FontWeight.Bold, letterSpacing = (-0.015).em),
    headlineSmall = TextStyle(fontSize = s(24f), lineHeight = s(32f), fontWeight = FontWeight.Bold, letterSpacing = (-0.01).em),
    titleLarge = TextStyle(fontSize = s(20f), lineHeight = s(28f), fontWeight = FontWeight.SemiBold, letterSpacing = (-0.005).em),
    titleMedium = TextStyle(fontSize = s(16f), lineHeight = s(22f), fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = s(if (isTv) 15f else 14f), lineHeight = s(20f), fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = s(16f), lineHeight = s(24f), fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = s(14f), lineHeight = s(20f), fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = s(if (isTv) 13f else 12f), lineHeight = s(16f), fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = s(14f), lineHeight = s(20f), fontWeight = FontWeight.Medium, letterSpacing = 0.01.em),
    labelMedium = TextStyle(fontSize = s(if (isTv) 13f else 12f), lineHeight = s(16f), fontWeight = FontWeight.Medium, letterSpacing = 0.02.em),
    labelSmall = TextStyle(fontSize = s(if (isTv) 12f else 11f), lineHeight = s(14f), fontWeight = FontWeight.Medium, letterSpacing = 0.03.em),
  )
}

@Composable
fun CatTvTheme(
  themeMode: ThemeMode,
  content: @Composable () -> Unit,
) {
  val isTv = LocalIsTv
  // Living-room TV UX defaults to Cinema Dark unless the user explicitly forced Light mode.
  val dark = when (themeMode) {
    ThemeMode.System -> if (isTv) true else isSystemInDarkTheme()
    ThemeMode.Dark -> true
    ThemeMode.Light -> false
  }
  val scheme = remember(dark) { if (dark) nightScheme() else dayScheme() }
  val large = cattv.ui.system.LocalDeviceProfile.current.preferences.largeText
  val typography = remember(isTv, large) { catTvTypography(isTv, large) }

  SystemBarsEffect(darkTheme = dark)

  val extras = remember(dark) {
    CatTvExtras(
      accentGradient = Brush.linearGradient(
        colors = listOf(
          if (dark) CatTvColors.NightAccent else CatTvColors.DayAccent,
          if (dark) CatTvColors.NightAccentHover else CatTvColors.DayAccentHover,
        ),
      ),
      palette = if (dark) NightPalette else DayPalette,
    )
  }

  CompositionLocalProvider(
    LocalExtras provides extras,
  ) {
    MaterialTheme(
      colorScheme = scheme,
      typography = typography,
      content = content,
    )
  }
}
