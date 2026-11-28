package cattv.theme

import androidx.compose.ui.graphics.Color

internal object CatTvColors {
  // Refined citrus-lime brand accent: slightly softer than pure electric lime so it reads premium on large TV panels.
  val HubAccent = Color(0xFFB6EE52)
  val HubAccentHover = Color(0xFFCDF77E)

  // Day palette
  val DayBgPrimary = Color(0xFFF3F5F8)
  val DayBgSecondary = Color(0xFFFFFFFF)
  val DayBgTertiary = Color(0xFFE8EBF0)
  val DayTextPrimary = Color(0xFF0E1420)
  val DayTextSecondary = Color(0xFF5B6576)
  val DayAccent = Color(0xFF5E9E10)
  val DayAccentHover = Color(0xFF79BA1F)
  val DayBorder = Color(0xFFE1E6ED)

  // Cinema Night palette (deep graphite-navy, tuned for OLED / LCD living-room viewing)
  val NightBgPrimary = Color(0xFF07090E)
  val NightBgSecondary = Color(0xFF0F131B)
  val NightBgTertiary = Color(0xFF181D28)
  val NightTextPrimary = Color(0xFFF4F6FA)
  val NightTextSecondary = Color(0xFF9AA3B4)
  val NightAccent = HubAccent
  val NightAccentHover = HubAccentHover
  val NightBorder = Color(0xFF232A38)

  val StatusLive = Color(0xFFFF4D5E)

  // Platform brand marks
  val BrandDouyu = Color(0xFFFF7A1A)
  val BrandHuya = Color(0xFFFFB020)
  val BrandDouyin = Color(0xFFFE2C55)
  val BrandBilibili = Color(0xFFFB7299)
  val BrandCustom = Color(0xFF38BDF8)
}
