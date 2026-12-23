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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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

enum class DeviceMemoryTier {
  Low,
  Standard,
  High,
}

@Volatile private var cachedMemoryTier: DeviceMemoryTier? = null

fun deviceMemoryTier(context: Context): DeviceMemoryTier {
  cachedMemoryTier?.let { return it }
  val appCtx = context.applicationContext ?: context
  val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
  val tier = if (am?.isLowRamDevice == true) {
    DeviceMemoryTier.Low
  } else {
    val memInfo = ActivityManager.MemoryInfo()
    am?.getMemoryInfo(memInfo)
    val totalMb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024L * 1024L) else Long.MAX_VALUE
    when {
      // 2 GB RAM devices typically report 1500-1950 MB Linux MemTotal after CMA/VPU carveouts;
      // 3 GB smart TVs (e.g. quad-core MT9653/MT9652) report ~2350-2850 MB and belong to Standard tier.
      totalMb <= 2_050L -> DeviceMemoryTier.Low
      totalMb <= 3_600L -> DeviceMemoryTier.Standard
      else -> DeviceMemoryTier.High
    }
  }
  cachedMemoryTier = tier
  return tier
}

fun isLowSpecAndroidDevice(context: Context): Boolean = deviceMemoryTier(context) == DeviceMemoryTier.Low

fun isSystemAndroidTv(context: Context): Boolean {
  val appCtx = context.applicationContext ?: context
  val config = appCtx.resources.configuration
  val pm = appCtx.packageManager
  val uiModeManager = appCtx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
  val isTelevisionMode =
    (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION ||
      uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
  val hasLeanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
  val hasTouch = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
  val hasDpadNav = config.navigation == Configuration.NAVIGATION_DPAD
  return isTelevisionMode || hasLeanback || (!hasTouch && hasDpadNav)
}

fun sharedImageOkHttpClient(): OkHttpClient = SharedOkHttp.imageClient

@Composable
actual fun currentScreenHeightDp(): Dp = LocalConfiguration.current.screenHeightDp.dp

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
        // Android 10+ AOSP standard normalized float brightness (works across Xiaomi/OPPO/vivo/Samsung/Pixel
        // without vendor-specific integer max-range tables).
        val floatSys = runCatching {
          Settings.System.getFloat(context.contentResolver, "screen_brightness_float")
        }.getOrNull()
        if (floatSys != null && floatSys.isFinite() && floatSys in 0.0f..1.0f) {
          return floatSys.coerceIn(0.05f, 1.0f)
        }
        val sys = runCatching {
          Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrNull() ?: return 0.5f
        val maxVal = when {
          maxSystemBrightness != null && maxSystemBrightness >= sys -> maxSystemBrightness
          sys <= 255 -> 255f
          sys <= 1023 -> 1023f
          sys <= 4095 -> 4095f
          sys <= 16383 -> 16383f
          else -> 65535f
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
  val refreshHz = androidx.compose.ui.platform.LocalView.current.display?.refreshRate ?: 60f
  return remember(context, configuration.uiMode, configuration.navigation, refreshHz) {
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
      refreshHz = refreshHz,
      is32BitProcess = !android.os.Process.is64Bit(),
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
