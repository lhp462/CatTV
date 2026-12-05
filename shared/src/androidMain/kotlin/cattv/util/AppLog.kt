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
  private const val WRITER_RETRY_COOLDOWN_MS = 30_000L

  private val LINE_TS_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
  private val FILE_TS_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

  private val lock = Any()
  private val ringLock = Any()
  private val recentLines = ArrayDeque<String>(RING_BUFFER_CAPACITY)

  @Volatile private var logDir: File? = null
  @Volatile private var file: File? = null
  @Volatile private var isDebuggable = false
  @Volatile private var writerStarted = false
  @Volatile private var lastWriterFailureMs = 0L
  private var rotationSeq = 0

  fun isDebugBuild(): Boolean = isDebuggable

  private val logScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val logChannel = Channel<String>(
    capacity = 512,
    onBufferOverflow = BufferOverflow.DROP_OLDEST,
  )

  fun init(context: Context) {
    val appCtx = context.applicationContext ?: context
    isDebuggable = (appCtx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    if (file != null && writerStarted) return
    synchronized(lock) {
      val dir = File(appCtx.filesDir, "cattv-logs")
      logDir = dir
      val existingFile = file
      if (existingFile != null) {
        if (!writerStarted) {
          startAsyncWriterLocked(dir, existingFile)
        }
        return
      }
      val name = "cattv-${FILE_TS_FORMAT.format(LocalDateTime.now())}.log"
      val logFile = File(dir, name)
      file = logFile
      startAsyncWriterLocked(dir, logFile)
      val initMsg = sanitizeLogText("log file: ${logFile.absolutePath}")
      Log.i("CatTV-LOG", initMsg)
      appendRaw("I", "CatTV-LOG", initMsg, null)
    }
  }

  private fun startAsyncWriterLocked(dir: File, initialFile: File) {
    if (writerStarted) return
    writerStarted = true
    logScope.launch {
      var writer: BufferedWriter? = null
      var currentFile = initialFile
      var bytesSinceSizeCheck = 0
      try {
        dir.mkdirs()
        cleanupOldLogs(dir, activeFile = currentFile)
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
              activeWriter = BufferedWriter(FileWriter(currentFile, true), 16 * 1024)
              writer = activeWriter
              // Run cleanup after opening the rotated file, always excluding activeFile so it can never be unlinked.
              cleanupOldLogs(dir, activeFile = currentFile)
            }
          }
        }
      } catch (_: Throwable) {
        // Never crash app due to log writer failure; allow future init/log calls to recover after cooldown.
        synchronized(lock) {
          writerStarted = false
          lastWriterFailureMs = System.currentTimeMillis()
        }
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
    val safeMessage = sanitizeLogText(message)
    Log.d(tag, safeMessage)
    appendRaw("D", tag, safeMessage, null)
  }

  fun i(tag: String, message: String) {
    val safeMessage = sanitizeLogText(message)
    Log.i(tag, safeMessage)
    appendRaw("I", tag, safeMessage, null)
  }

  fun w(tag: String, message: String, t: Throwable? = null) {
    val safeMessage = sanitizeLogText(message)
    if (t != null) Log.w(tag, safeMessage, t) else Log.w(tag, safeMessage)
    appendRaw("W", tag, safeMessage, t)
  }

  fun e(tag: String, message: String, t: Throwable? = null) {
    val safeMessage = sanitizeLogText(message)
    if (t != null) Log.e(tag, safeMessage, t) else Log.e(tag, safeMessage)
    appendRaw("E", tag, safeMessage, t)
  }

  private fun cleanupOldLogs(dir: File, activeFile: File?) {
    val allLogs = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".log") }.orEmpty()
    val activeName = activeFile?.name
    val retainOlderAppLogs = if (activeName != null) (MAX_APP_LOG_FILES - 1).coerceAtLeast(0) else MAX_APP_LOG_FILES
    // Maintain separate retention pools so routine launches never evict crash logs,
    // and never unlink the active log file even if wall-clock jumps make its mtime appear older.
    allLogs
      .filter { it.name.startsWith("cattv-") && it.name != activeName }
      .sortedByDescending { it.lastModified() }
      .drop(retainOlderAppLogs)
      .forEach { runCatching { it.delete() } }

    allLogs
      .filter { it.name.startsWith("crash-") }
      .sortedByDescending { it.lastModified() }
      .drop(MAX_CRASH_LOG_FILES)
      .forEach { runCatching { it.delete() } }
  }

  private val INLINE_URL_QUERY_REGEX = Regex("((?:https?|wss?)://[^\\s?#\"'\\)]+)\\?[^\\s#\"'\\)]*")

  private fun sanitizeLogText(text: String): String {
    if (!text.contains('?')) return text
    return text.replace(INLINE_URL_QUERY_REGEX, "$1?<redacted>")
  }

  private fun appendRaw(level: String, tag: String, safeMessage: String, t: Throwable?) {
    val ts = LINE_TS_FORMAT.format(LocalDateTime.now())
    val entry = buildString(safeMessage.length + 64) {
      append(ts)
      append(" [")
      append(level)
      append("] ")
      append(tag)
      append(": ")
      append(safeMessage)
      if (t != null) {
        append('\n')
        append(sanitizeLogText(t.stackTraceStringCompat()))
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

    val currentFile = file
    if (currentFile != null) {
      if (!writerStarted) {
        val dir = logDir
        val now = System.currentTimeMillis()
        if (dir != null && now - lastWriterFailureMs >= WRITER_RETRY_COOLDOWN_MS) {
          synchronized(lock) {
            val retryFile = file
            if (!writerStarted && retryFile != null && System.currentTimeMillis() - lastWriterFailureMs >= WRITER_RETRY_COOLDOWN_MS) {
              startAsyncWriterLocked(dir, retryFile)
            }
          }
        }
      }
      if (writerStarted) {
        logChannel.trySend(entry)
      }
    }
  }
}

private fun Throwable.stackTraceStringCompat(): String {
  val sw = StringWriter()
  PrintWriter(sw).use { pw -> this.printStackTrace(pw) }
  return sw.toString()
}
