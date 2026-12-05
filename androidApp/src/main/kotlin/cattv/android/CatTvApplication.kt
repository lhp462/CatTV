package cattv.android

import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import cattv.repo.android.AndroidCatTvRepository
import cattv.state.SubscriptionStoreAndroid
import cattv.ui.system.DeviceMediaCapabilities
import cattv.ui.system.DeviceMemoryTier
import cattv.ui.system.deviceMemoryTier
import cattv.ui.system.isSystemAndroidTv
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
  private val repositoryLazy = lazy { AndroidCatTvRepository(this) }
  val repository: AndroidCatTvRepository by repositoryLazy
  @Volatile private var createdImageLoader: ImageLoader? = null

  override fun onCreate() {
    super.onCreate()
    AppLog.init(this)
    CrashFileLogger.install(this)
    DeviceMediaCapabilities.warmUpAsync()
  }

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    @Suppress("DEPRECATION")
    val highPressure = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
      level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
    if (highPressure) {
      if (repositoryLazy.isInitialized()) {
        runCatching { repository.trimMemory() }
      }
      createdImageLoader?.memoryCache?.let { cache ->
        runCatching {
          @Suppress("DEPRECATION")
          if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            cache.clear()
          } else {
            cache.trimMemory(level)
          }
        }
      }
    }
  }

  override fun newImageLoader(): ImageLoader {
    val isTv = isSystemAndroidTv(this)
    val memoryTier = deviceMemoryTier(this)
    val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val heapBytes = (am?.memoryClass ?: 128).toLong() * 1024L * 1024L
    val memCacheBytes = when (memoryTier) {
      DeviceMemoryTier.Low -> (heapBytes * 0.08).toLong().coerceIn(8L * 1024L * 1024L, 20L * 1024L * 1024L).toInt()
      DeviceMemoryTier.Standard -> (heapBytes * 0.12).toLong().coerceIn(14L * 1024L * 1024L, 36L * 1024L * 1024L).toInt()
      DeviceMemoryTier.High -> (heapBytes * 0.16).toLong().coerceIn(20L * 1024L * 1024L, 56L * 1024L * 1024L).toInt()
    }
    val diskCacheBytes = when (memoryTier) {
      DeviceMemoryTier.Low -> 32L * 1024L * 1024L
      DeviceMemoryTier.Standard -> 48L * 1024L * 1024L
      DeviceMemoryTier.High -> 64L * 1024L * 1024L
    }

    return ImageLoader.Builder(this)
      .okHttpClient(sharedImageOkHttpClient())
      // Live-platform cover/avatar CDNs frequently emit `Cache-Control: no-cache` or `max-age=0`;
      // ignoring restrictive cache headers prevents redownloading covers on every scroll.
      .respectCacheHeaders(false)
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
      .also { createdImageLoader = it }
  }
}
