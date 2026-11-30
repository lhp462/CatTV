package cattv.ui.system

import android.app.Activity
import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import cattv.net.SharedOkHttp
import java.time.LocalTime
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findHostActivity()
  else -> null
}

fun isLowSpecAndroidDevice(context: Context): Boolean {
  val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
  if (am?.isLowRamDevice == true) return true
  val memInfo = ActivityManager.MemoryInfo()
  am?.getMemoryInfo(memInfo)
  val totalMb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024L * 1024L) else Long.MAX_VALUE
  val cores = Runtime.getRuntime().availableProcessors()
  return totalMb <= 2200L || (cores <= 4 && totalMb <= 2800L)
}

fun sharedImageOkHttpClient(): OkHttpClient = SharedOkHttp.imageClient

actual fun formatCurrentClockHm(): String {
  val now = LocalTime.now()
  val h = now.hour
  val m = now.minute
  return buildString(5) {
    if (h < 10) append('0')
    append(h)
    append(':')
    if (m < 10) append('0')
    append(m)
  }
}

@Composable
actual fun rememberPlayerSystemController(): PlayerSystemController {
  val context = LocalContext.current
  return remember(context) {
    val activity = context.findHostActivity()
    val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    val maxSystemBrightness: Float? = runCatching {
      val sysRes = Resources.getSystem()
      val resId = sysRes.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
      if (resId != 0) sysRes.getInteger(resId).takeIf { it > 0 }?.toFloat() else null
    }.getOrNull()

    object : PlayerSystemController {
      override fun getBrightness(): Float {
        val winAttr = activity?.window?.attributes?.screenBrightness
          ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (winAttr in 0.0f..1.0f) return winAttr
        val sys = runCatching {
          Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull() ?: return 0.5f
        val maxVal = when {
          maxSystemBrightness != null && maxSystemBrightness >= sys -> maxSystemBrightness
          sys <= 255 -> 255f
          else -> return 0.5f
        }
        return (sys / maxVal).coerceIn(0.05f, 1.0f)
      }

      override fun setBrightness(fraction: Float) {
        val win = activity?.window ?: return
        val clamped = fraction.coerceIn(0.02f, 1.0f)
        val lp = win.attributes
        lp.screenBrightness = clamped
        win.attributes = lp
      }

      override fun resetBrightness() {
        val win = activity?.window ?: return
        val lp = win.attributes
        if (lp.screenBrightness != WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) {
          lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
          win.attributes = lp
        }
      }

      override fun getVolume(): Float {
        val am = audioManager ?: return 0.5f
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
        return cur.toFloat() / max.toFloat()
      }

      override fun setVolume(fraction: Float) {
        val am = audioManager ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = (fraction.coerceIn(0f, 1f) * max).roundToInt().coerceIn(0, max)
        runCatching {
          am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
      }
    }
  }
}

@Composable
actual fun rememberHardwareDeviceCapabilities(): HardwareDeviceCapabilities {
  val context = LocalContext.current
  val configuration = LocalConfiguration.current
  return remember(context, configuration.uiMode, configuration.navigation) {
    val pm = context.packageManager
    val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    val isTelevisionMode =
      (configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION ||
        uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    val hasLeanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    val hasTouch = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    val hasCamera = pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    val hasDpadNav = configuration.navigation == Configuration.NAVIGATION_DPAD
    val isLowSpec = isLowSpecAndroidDevice(context)

    HardwareDeviceCapabilities(
      isSystemTv = isTelevisionMode || hasLeanback || (!hasTouch && hasDpadNav),
      hasTouchscreen = hasTouch,
      hasCamera = hasCamera,
      isLowSpecDevice = isLowSpec,
      // Android 8.0-8.1 (API 26-27) GPU drivers misbehave with Offscreen card layers, and 1-2 GB TV boxes cannot spare VRAM.
      supportsIdleCardLayerCache = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !isLowSpec,
    )
  }
}

@Composable
actual fun rememberDeviceMediaSummary(): DeviceMediaSummary {
  val context = LocalContext.current
  val appContext = remember(context) { context.applicationContext ?: context }
  val placeholder = remember {
    val model = buildString {
      val m = Build.MODEL.orEmpty().trim()
      val d = Build.DEVICE.orEmpty().trim()
      if (d.isNotEmpty() && !m.equals(d, ignoreCase = true)) {
        append(d).append(" / ").append(m)
      } else {
        append(m.ifEmpty { d.ifEmpty { "Unknown" } })
      }
    }
    DeviceMediaSummary(
      deviceModel = model,
      androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
      socFamilyLabel = "检测中…",
      displayHdrLabel = "检测中…",
      decodersLabel = "检测中…",
      autoRenderStrategyLabel = "检测中…",
    )
  }
  val summary by produceState(initialValue = placeholder, key1 = appContext) {
    value = withContext(Dispatchers.Default) {
      DeviceMediaCapabilities.buildMediaSummary(appContext)
    }
  }
  return summary
}
