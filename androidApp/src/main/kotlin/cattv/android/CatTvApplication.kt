package cattv.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import cattv.repo.android.AndroidCatTvRepository
import cattv.state.SubscriptionStoreAndroid
import cattv.ui.system.DeviceMediaCapabilities
import cattv.ui.system.isLowSpecAndroidDevice
import cattv.ui.system.sharedImageOkHttpClient
import cattv.util.AppLog
import cattv.util.CrashFileLogger
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import java.io.File

class CatTvApplication : Application(), ImageLoaderFactory {
  val subscriptionStore: SubscriptionStoreAndroid by lazy { SubscriptionStoreAndroid(this) }
  val repository: AndroidCatTvRepository by lazy { AndroidCatTvRepository(this) }

  override fun onCreate() {
    super.onCreate()
    AppLog.init(this)
    CrashFileLogger.install(this)
    DeviceMediaCapabilities.warmUpAsync()
  }

  override fun newImageLoader(): ImageLoader {
    val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
    val isTv = uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
      packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    val isLowSpec = isLowSpecAndroidDevice(this)
    val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val heapBytes = (am?.memoryClass ?: 128).toLong() * 1024L * 1024L
    val memCacheBytes = if (isLowSpec) {
      (heapBytes * 0.08).toLong().coerceIn(8L * 1024L * 1024L, 20L * 1024L * 1024L).toInt()
    } else {
      (heapBytes * 0.14).toLong().coerceIn(16L * 1024L * 1024L, 48L * 1024L * 1024L).toInt()
    }
    val diskCacheBytes = if (isLowSpec) 32L * 1024L * 1024L else 64L * 1024L * 1024L

    return ImageLoader.Builder(this)
      .okHttpClient(sharedImageOkHttpClient())
      .allowRgb565(true)
      // Android 8-9 (API 26-28) GPU drivers can black-screen or crash when mixing HARDWARE bitmaps with offscreen layers.
      .allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
      .crossfade(!isTv)
      .memoryCache {
        MemoryCache.Builder(this)
          .maxSizeBytes(memCacheBytes)
          .build()
      }
      .diskCache {
        DiskCache.Builder()
          .directory(File(cacheDir, "cattv_image_cache"))
          .maxSizeBytes(diskCacheBytes)
          .build()
      }
      .build()
  }
}

