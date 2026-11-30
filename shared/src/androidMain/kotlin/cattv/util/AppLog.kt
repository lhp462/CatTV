package cattv.util

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

object AppLog {
  private const val RING_BUFFER_CAPACITY = 250
  private const val MAX_LOG_FILE_BYTES = 2L * 1024L * 1024L
  private const val SIZE_CHECK_INTERVAL_BYTES = 64 * 1024
  private const val MAX_APP_LOG_FILES = 6
  private const val MAX_CRASH_LOG_FILES = 8

  private val LINE_TS_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
  private val FILE_TS_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

  private val lock = Any()
  private val ringLock = Any()
  private val recentLines = ArrayDeque<String>(RING_BUFFER_CAPACITY)

  @Volatile private var file: File? = null
  @Volatile private var isDebuggable = false
  @Volatile private var writerStarted = false

  private val logScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val logChannel = Channel<String>(
    capacity = 512,
    onBufferOverflow = BufferOverflow.DROP_OLDEST,
  )

  fun init(context: Context) {
    val appCtx = context.applicationContext ?: context
    isDebuggable = (appCtx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    if (file != null) return
    synchronized(lock) {
      if (file != null) return
      val dir = File(appCtx.filesDir, "cattv-logs")
      val name = "cattv-${FILE_TS_FORMAT.format(LocalDateTime.now())}.log"
      val logFile = File(dir, name)
      file = logFile
      startAsyncWriter(dir, logFile)
      Log.i("CatTV-LOG", "log file: ${logFile.absolutePath}")
      appendRaw("I", "CatTV-LOG", "log file: ${logFile.absolutePath}", null)
    }
  }

  private fun startAsyncWriter(dir: File, initialFile: File) {
    if (writerStarted) return
    writerStarted = true
    logScope.launch {
      var writer: BufferedWriter? = null
      var currentFile = initialFile
      var bytesSinceSizeCheck = 0
      var rotationSeq = 0
      try {
        dir.mkdirs()
        cleanupOldLogs(dir)
        var activeWriter = BufferedWriter(FileWriter(currentFile, true), 16 * 1024)
        writer = activeWriter

        for (entry in logChannel) {
          activeWriter.write(entry)
          bytesSinceSizeCheck += entry.length

          // Drain immediately queued entries before flushing to minimize flash I/O syscalls on TV boxes.
          var drained = 0
          while (drained < 32) {
            val next = logChannel.tryReceive().getOrNull() ?: break
            activeWriter.write(next)
            bytesSinceSizeCheck += next.length
            drained += 1
          }
          activeWriter.flush()

          if (bytesSinceSizeCheck >= SIZE_CHECK_INTERVAL_BYTES) {
            bytesSinceSizeCheck = 0
            if (currentFile.length() >= MAX_LOG_FILE_BYTES) {
              runCatching { activeWriter.close() }
              writer = null
              rotationSeq += 1
              val rotatedName = "cattv-${FILE_TS_FORMAT.format(LocalDateTime.now())}-$rotationSeq.log"
              currentFile = File(dir, rotatedName)
              file = currentFile
              cleanupOldLogs(dir)
              activeWriter = BufferedWriter(FileWriter(currentFile, true), 16 * 1024)
              writer = activeWriter
            }
          }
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

  fun snapshotRecentLines(maxLines: Int = RING_BUFFER_CAPACITY): List<String> {
    val limit = maxLines.coerceAtLeast(0)
    if (limit == 0) return emptyList()
    return synchronized(ringLock) {
      val count = minOf(recentLines.size, limit)
      val start = recentLines.size - count
      List(count) { idx -> recentLines[start + idx] }
    }
  }

  fun redactUrl(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return ""
    val parsed = runCatching { Uri.parse(trimmed) }.getOrNull()
    val scheme = parsed?.scheme?.takeIf { it.isNotBlank() }
    val host = parsed?.host?.takeIf { it.isNotBlank() }
    if (scheme != null && host != null) {
      val port = parsed.port.takeIf { it > 0 }?.let { ":$it" }.orEmpty()
      val path = parsed.encodedPath.orEmpty()
      return "$scheme://$host$port$path"
    }
    return trimmed.substringBefore('?').substringBefore('#')
  }

  fun d(tag: String, message: String) {
    if (!isDebuggable) return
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

  private fun cleanupOldLogs(dir: File) {
    val allLogs = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".log") }.orEmpty()
    // Maintain separate retention pools so routine launches never evict crash logs.
    allLogs
      .filter { it.name.startsWith("cattv-") }
      .sortedByDescending { it.lastModified() }
      .drop(MAX_APP_LOG_FILES)
      .forEach { runCatching { it.delete() } }

    allLogs
      .filter { it.name.startsWith("crash-") }
      .sortedByDescending { it.lastModified() }
      .drop(MAX_CRASH_LOG_FILES)
      .forEach { runCatching { it.delete() } }
  }

  private fun appendRaw(level: String, tag: String, message: String, t: Throwable?) {
    val ts = LINE_TS_FORMAT.format(LocalDateTime.now())
    val entry = buildString(message.length + 64) {
      append(ts)
      append(" [")
      append(level)
      append("] ")
      append(tag)
      append(": ")
      append(message)
      if (t != null) {
        append('\n')
        append(t.stackTraceStringCompat())
      }
      if (!endsWith('\n')) append('\n')
    }

    synchronized(ringLock) {
      entry.lineSequence().forEach { line ->
        if (line.isNotEmpty()) {
          if (recentLines.size >= RING_BUFFER_CAPACITY) {
            recentLines.removeFirst()
          }
          recentLines.addLast(line)
        }
      }
    }

    if (file != null) {
      logChannel.trySend(entry)
    }
  }
}

private fun Throwable.stackTraceStringCompat(): String {
  val sw = StringWriter()
  PrintWriter(sw).use { pw -> this.printStackTrace(pw) }
  return sw.toString()
}
