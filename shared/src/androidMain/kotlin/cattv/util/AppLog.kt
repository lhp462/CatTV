package cattv.util

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.util.Log
import coil.Coil
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import cattv.net.SharedOkHttp
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object AppLog {
  private val lock = Any()
  @Volatile private var file: File? = null
  private val logScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val logChannel = Channel<String>(
    capacity = 512,
    onBufferOverflow = BufferOverflow.DROP_OLDEST,
  )
  @Volatile private var writerStarted = false
  @Volatile private var imageLoaderInitialized = false

  fun init(context: Context) {
    val appCtx = context.applicationContext ?: context
    initImageLoaderIfNeeded(appCtx)

    if (file != null) return
    synchronized(lock) {
      if (file != null) return
      val dir = File(appCtx.filesDir, "cattv-logs").apply { mkdirs() }
      val name = "cattv-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.log"
      val logFile = File(dir, name)
      file = logFile
      cleanupOldLogs(dir, keep = 8)
      startAsyncWriter(logFile)
      Log.i("CatTV-LOG", "log file: ${logFile.absolutePath}")
      appendRaw("I", "CatTV-LOG", "log file: ${logFile.absolutePath}", null)
    }
  }

  private fun initImageLoaderIfNeeded(appCtx: Context) {
    if (imageLoaderInitialized) return
    synchronized(lock) {
      if (imageLoaderInitialized) return
      imageLoaderInitialized = true
      runCatching {
        val uiMode = appCtx.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        val isTv = uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
          appCtx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        val memPercent = when {
          isLowRam -> 0.12
          isTv -> 0.16
          else -> 0.22
        }
        Coil.setImageLoader(
          object : ImageLoaderFactory {
            override fun newImageLoader(): ImageLoader {
              return ImageLoader.Builder(appCtx)
                .okHttpClient(SharedOkHttp.imageClient)
                .allowRgb565(true)
                // Android 8-9 (API 26-28) GPU drivers can black-screen or crash when mixing HARDWARE bitmaps with offscreen layers.
                .allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                .crossfade(!isTv)
                .memoryCache {
                  MemoryCache.Builder(appCtx)
                    .maxSizePercent(memPercent)
                    .build()
                }
                .diskCache {
                  DiskCache.Builder()
                    .directory(File(appCtx.cacheDir, "cattv_image_cache"))
                    .maxSizeBytes(64L * 1024L * 1024L)
                    .build()
                }
                .build()
            }
          },
        )
      }
    }
  }

  private fun startAsyncWriter(targetFile: File) {
    if (writerStarted) return
    writerStarted = true
    logScope.launch {
      val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
      var writer: BufferedWriter? = null
      try {
        writer = BufferedWriter(FileWriter(targetFile, true), 16 * 1024)
        for (rawLine in logChannel) {
          val ts = dateFormat.format(Date())
          writer.write(ts)
          writer.write(" ")
          writer.write(rawLine)
          // Drain immediately queued entries before flushing to minimize flash I/O syscalls on TV boxes.
          var drained = 0
          while (drained < 32) {
            val next = logChannel.tryReceive().getOrNull() ?: break
            writer.write(ts)
            writer.write(" ")
            writer.write(next)
            drained += 1
          }
          withTimeoutOrNull(500L) { writer.flush() }
        }
      } catch (_: Throwable) {
        // Never crash app due to log writer failure.
      } finally {
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
      }
    }
  }

  fun currentLogFilePath(): String? = file?.absolutePath

  fun d(tag: String, message: String) {
    Log.d(tag, message)
    appendRaw("D", tag, message, null)
  }

  fun i(tag: String, message: String) {
    Log.i(tag, message)
    appendRaw("I", tag, message, null)
  }

  fun w(tag: String, message: String, t: Throwable? = null) {
    if (t != null) Log.w(tag, message, t) else Log.w(tag, message)
    appendRaw("W", tag, message, t)
  }

  fun e(tag: String, message: String, t: Throwable? = null) {
    if (t != null) Log.e(tag, message, t) else Log.e(tag, message)
    appendRaw("E", tag, message, t)
  }

  private fun cleanupOldLogs(dir: File, keep: Int) {
    val logs = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".log") }.orEmpty()
      .sortedByDescending { it.lastModified() }
    logs.drop(keep).forEach { runCatching { it.delete() } }
  }

  private fun appendRaw(level: String, tag: String, message: String, t: Throwable?) {
    if (file == null) return
    val line = buildString(message.length + 32) {
      append('[')
      append(level)
      append("] ")
      append(tag)
      append(": ")
      append(message)
      if (t != null) {
        append('\n')
        append(t.stackTraceStringCompat())
      }
      append('\n')
    }
    logChannel.trySend(line)
  }
}

private fun Throwable.stackTraceStringCompat(): String {
  val sw = StringWriter()
  PrintWriter(sw).use { pw -> this.printStackTrace(pw) }
  return sw.toString()
}
