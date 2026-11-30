package cattv.ui.system

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private tailrec fun Context.findActivity(): Activity? {
  return when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
  }
}

@Composable
actual fun SystemBarsEffect(
  darkTheme: Boolean,
) {
  val view = LocalView.current
  val context = LocalContext.current

  DisposableEffect(view, context, darkTheme) {
    val activity = context.findActivity()
    val window = activity?.window
    if (window == null) {
      onDispose {}
    } else {
      val controller = WindowCompat.getInsetsController(window, view)
      val prevLightStatus = controller.isAppearanceLightStatusBars
      val prevLightNav = controller.isAppearanceLightNavigationBars

      val useLegacyBarColors = Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM
      @Suppress("DEPRECATION")
      val prevStatusBarColor = if (useLegacyBarColors) window.statusBarColor else Color.TRANSPARENT
      @Suppress("DEPRECATION")
      val prevNavBarColor = if (useLegacyBarColors) window.navigationBarColor else Color.TRANSPARENT

      val prevStatusContrast = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        window.isStatusBarContrastEnforced
      } else {
        false
      }
      val prevNavContrast = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        window.isNavigationBarContrastEnforced
      } else {
        false
      }

      // Android 15 (API 35+) enforces edge-to-edge transparent bars and deprecates bar color setters.
      if (useLegacyBarColors) {
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
      }

      controller.isAppearanceLightStatusBars = !darkTheme
      controller.isAppearanceLightNavigationBars = !darkTheme

      onDispose {
        if (useLegacyBarColors) {
          @Suppress("DEPRECATION")
          window.statusBarColor = prevStatusBarColor
          @Suppress("DEPRECATION")
          window.navigationBarColor = prevNavBarColor
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          window.isStatusBarContrastEnforced = prevStatusContrast
          window.isNavigationBarContrastEnforced = prevNavContrast
        }
        controller.isAppearanceLightStatusBars = prevLightStatus
        controller.isAppearanceLightNavigationBars = prevLightNav
      }
    }
  }
}
