package cattv.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

object CrashFileLogger {
  private val FILE_TS_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
  private val HEADER_TS_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

  private val installed = AtomicBoolean(false)
  private val handlingCrash = AtomicBoolean(false)
  private val crashWriteFinished = CountDownLatch(1)

  fun install(context: Context) {
    if (!installed.compareAndSet(false, true)) return

    val appContext = context.applicationContext ?: context
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      if (!handlingCrash.compareAndSet(false, true)) {
        // Wait briefly for the first crashing thread to finish flushing the crash log before terminating.
        runCatching { crashWriteFinished.await(2_000L, TimeUnit.MILLISECONDS) }
        previous?.uncaughtException(thread, throwable) ?: run {
          Process.killProcess(Process.myPid())
          exitProcess(10)
        }
        return@setDefaultUncaughtExceptionHandler
      }

      try {
        runCatching { writeCrashFile(appContext, thread, throwable) }
      } finally {
        crashWriteFinished.countDown()
      }

      previous?.uncaughtException(thread, throwable) ?: run {
        Process.killProcess(Process.myPid())
        exitProcess(10)
      }
    }
  }

  private fun writeCrashFile(context: Context, thread: Thread, throwable: Throwable) {
    val dir = File(context.filesDir, "cattv-logs").apply { mkdirs() }
    val now = LocalDateTime.now()
    val ts = FILE_TS_FORMAT.format(now)
    val file = File(dir, "crash-$ts-pid${Process.myPid()}.log")

    val header = buildString {
      append("time=")
      append(HEADER_TS_FORMAT.format(now))
      append('\n')
      append("pid=")
      append(Process.myPid())
      append(" tid=")
      append(Process.myTid())
      append(" thread=")
      append(thread.name)
      append('\n')
      append("process=")
      append(processName(context))
      append('\n')
      append("appVersion=")
      append(appVersionName(context))
      append('\n')
      append("sdk=")
      append(Build.VERSION.SDK_INT)
      append(" device=")
      append(Build.MANUFACTURER)
      append(' ')
      append(Build.MODEL)
      append(" abi=")
      append(Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
      append('\n')
      append("currentLog=")
      append(AppLog.currentLogFilePath().orEmpty())
      append('\n')
      append('\n')
    }

    file.writer().use { out ->
      out.write(header)
      out.write(stackTraceToString(throwable))
      out.write("\n")
      appendTailOfCurrentLog(out, maxLines = 250)
    }
  }

  private fun appendTailOfCurrentLog(out: Appendable, maxLines: Int) {
    val tail = runCatching { AppLog.snapshotRecentLines(maxLines) }.getOrNull().orEmpty()
    if (tail.isEmpty()) return
    out.append("\n--- tail of cattv log (last ")
    out.append(tail.size.toString())
    out.append(" lines) ---\n")
    tail.forEach { line ->
      out.append(line)
      out.append('\n')
    }
  }

  private fun stackTraceToString(t: Throwable): String {
    val sw = StringWriter()
    PrintWriter(sw).use { pw -> t.printStackTrace(pw) }
    return sw.toString()
  }

  private fun processName(context: Context): String {
    if (Build.VERSION.SDK_INT >= 28) return android.app.Application.getProcessName()
    // Read /proc/self/cmdline directly instead of synchronous Binder IPC inside an uncaught crash handler.
    return runCatching {
      File("/proc/self/cmdline").readText(Charsets.UTF_8).trim('\u0000', ' ', '\n', '\r')
    }.getOrDefault(context.packageName.orEmpty())
  }

  private fun appVersionName(context: Context): String {
    val pm = context.packageManager ?: return ""
    val pkg = context.packageName ?: return ""
    return runCatching {
      val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
      } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(pkg, 0)
      }
      pi.versionName.orEmpty()
    }.getOrDefault("")
  }
}
