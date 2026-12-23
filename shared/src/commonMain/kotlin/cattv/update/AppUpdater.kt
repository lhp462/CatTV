package cattv.update

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cattv.util.suspendRunCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

const val GITHUB_REPO = "lhp462/CatTV"
const val GITHUB_RELEASES_API_URL = "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
const val GITHUB_REPO_WEB_URL = "https://github.com/$GITHUB_REPO"

@Immutable
data class AppReleaseInfo(
  val tagName: String,
  val versionName: String,
  val title: String,
  val notes: String,
  val publishedAt: String,
  val htmlUrl: String,
  val apkName: String,
  val apkDownloadUrl: String,
  val apkSizeBytes: Long,
  val expectedSha256: String?,
)

enum class InstallLaunchResult {
  Launched,
  PermissionRequested,
  Failed,
}

sealed interface AppUpdateState {
  data object Idle : AppUpdateState
  data object Checking : AppUpdateState
  data class UpToDate(
    val currentVersion: String,
    val latestTag: String?,
  ) : AppUpdateState

  data class UpdateAvailable(
    val release: AppReleaseInfo,
  ) : AppUpdateState

  data class Downloading(
    val release: AppReleaseInfo,
    val downloadedBytes: Long,
    val totalBytes: Long,
  ) : AppUpdateState {
    val fraction: Float
      get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else -1f
  }

  data class ReadyToInstall(
    val release: AppReleaseInfo,
    val apkPath: String,
    val needsInstallPermission: Boolean = false,
    val message: String? = null,
  ) : AppUpdateState

  data class Error(
    val message: String,
    val release: AppReleaseInfo? = null,
  ) : AppUpdateState
}

interface AppUpdateController {
  val currentVersionName: String
  val packageId: String
  val lastCheckLabel: String? get() = null
  suspend fun fetchLatestRelease(forceRefresh: Boolean = false): AppReleaseInfo?
  suspend fun downloadApk(
    release: AppReleaseInfo,
    onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
  ): String

  suspend fun findCachedApk(release: AppReleaseInfo): String?
  suspend fun installApk(apkPath: String): InstallLaunchResult
  suspend fun cleanupStaleApks()
}

@Composable
expect fun rememberAppUpdateController(): AppUpdateController

/**
 * Process-scoped update state holder owned by RootScaffold so startup checks and in-progress APK downloads
 * survive screen switches between Home / Catalog / Settings.
 */
@Stable
class AppUpdateSession(
  private val controller: AppUpdateController,
  private val scope: CoroutineScope,
) {
  val currentVersionName: String get() = controller.currentVersionName
  val packageId: String get() = controller.packageId

  var lastCheckLabel by mutableStateOf<String?>(null)
    private set

  var state: AppUpdateState by mutableStateOf(AppUpdateState.Idle)
    private set

  /** Non-null briefly after startup when a newer release is discovered. */
  var startupBannerRelease: AppReleaseInfo? by mutableStateOf(null)
    private set

  private var startupChecked = false
  private var cleanupDeferred: Deferred<Unit>? = null
  private var checkJob: Job? = null
  private var downloadJob: Job? = null
  private var installJob: Job? = null
  private var checkAttemptId = 0L
  private var downloadAttemptId = 0L

  val hasAvailableUpdate: Boolean by derivedStateOf {
    when (val s = state) {
      is AppUpdateState.UpdateAvailable,
      is AppUpdateState.Downloading,
      is AppUpdateState.ReadyToInstall,
      -> true
      is AppUpdateState.Error -> s.release != null
      else -> false
    }
  }

  val availableRelease: AppReleaseInfo? by derivedStateOf {
    when (val s = state) {
      is AppUpdateState.UpdateAvailable -> s.release
      is AppUpdateState.Downloading -> s.release
      is AppUpdateState.ReadyToInstall -> s.release
      is AppUpdateState.Error -> s.release
      else -> null
    }
  }

  fun dismissStartupBanner() {
    startupBannerRelease = null
  }

  private fun ensureStartupCleanupStarted(): Deferred<Unit> {
    cleanupDeferred?.let { return it }
    return scope.async {
      suspendRunCatching { controller.cleanupStaleApks() }
      Unit
    }.also { cleanupDeferred = it }
  }

  fun checkOnStartup() {
    if (startupChecked) return
    startupChecked = true
    val cleanup = ensureStartupCleanupStarted()
    checkJob?.cancel()
    val attemptId = ++checkAttemptId
    checkJob = scope.launch {
      // Wait for decoupled startup cleanup without letting manual recheck cancel the cleanup task.
      suspendRunCatching { cleanup.await() }
      if (checkAttemptId != attemptId) return@launch
      performCheck(manual = false, attemptId = attemptId)
    }
  }

  fun checkForUpdate(manual: Boolean) {
    if (state is AppUpdateState.Checking || state is AppUpdateState.Downloading) return
    val cleanup = cleanupDeferred
    checkJob?.cancel()
    installJob?.cancel()
    installJob = null
    val attemptId = ++checkAttemptId
    if (manual) {
      state = AppUpdateState.Checking
    }
    checkJob = scope.launch {
      if (cleanup != null && cleanup.isActive) {
        suspendRunCatching { cleanup.await() }
      }
      if (checkAttemptId != attemptId) return@launch
      performCheck(manual = manual, attemptId = attemptId)
    }
  }

  private suspend fun performCheck(manual: Boolean, attemptId: Long) {
    val result = suspendRunCatching { controller.fetchLatestRelease(forceRefresh = manual) }
    if (checkAttemptId != attemptId || state is AppUpdateState.Downloading) return
    lastCheckLabel = controller.lastCheckLabel
    result.onSuccess { release ->
      if (manual || release == null) startupBannerRelease = null
      if (release == null) {
        state = if (manual) AppUpdateState.Error("暂未找到公开发布的版本，请稍后再试") else AppUpdateState.Idle
        return@onSuccess
      }
      if (isRemoteVersionNewer(currentVersionName, release.versionName)) {
        val cached = suspendRunCatching { controller.findCachedApk(release) }.getOrNull()
        if (checkAttemptId != attemptId || state is AppUpdateState.Downloading) return
        state = if (cached != null) {
          AppUpdateState.ReadyToInstall(release = release, apkPath = cached)
        } else {
          AppUpdateState.UpdateAvailable(release = release)
        }
        if (!manual) {
          startupBannerRelease = release
        }
      } else {
        state = AppUpdateState.UpToDate(
          currentVersion = currentVersionName,
          latestTag = release.tagName,
        )
      }
    }.onFailure { err ->
      // Startup auto-check stays quiet if GitHub is unreachable so browsing is never interrupted.
      if (manual && checkAttemptId == attemptId && state !is AppUpdateState.Downloading) {
        state = AppUpdateState.Error(
          message = err.message?.takeIf { it.isNotBlank() } ?: "无法连接 GitHub，请检查网络后重试",
        )
      }
    }
  }

  fun startDownload(release: AppReleaseInfo) {
    if (state is AppUpdateState.Downloading) return
    startupBannerRelease = null
    val attemptId = ++downloadAttemptId
    downloadJob?.cancel()
    installJob?.cancel()
    installJob = null
    // Transition synchronously BEFORE awaiting findCachedApk() so rapid double-clicks cannot spawn duplicates.
    state = AppUpdateState.Downloading(
      release = release,
      downloadedBytes = 0L,
      totalBytes = release.apkSizeBytes,
    )
    downloadJob = scope.launch {
      try {
        val cached = suspendRunCatching { controller.findCachedApk(release) }.getOrNull()
        if (downloadAttemptId != attemptId) return@launch
        if (cached != null) {
          state = AppUpdateState.ReadyToInstall(release, cached, message = "下载完成，可稍后安装")
          return@launch
        }

        val apkPath = controller.downloadApk(release) { downloaded, total ->
          if (downloadAttemptId == attemptId) {
            state = AppUpdateState.Downloading(
              release = release,
              downloadedBytes = downloaded,
              totalBytes = if (total > 0L) total else release.apkSizeBytes,
            )
          }
        }
        if (downloadAttemptId != attemptId) return@launch
        state = AppUpdateState.ReadyToInstall(release, apkPath, message = "下载完成，可稍后安装")
      } catch (ce: CancellationException) {
        if (downloadAttemptId == attemptId && state is AppUpdateState.Downloading) {
          state = AppUpdateState.UpdateAvailable(release = release)
        }
        throw ce
      } catch (err: Throwable) {
        if (downloadAttemptId == attemptId) {
          state = AppUpdateState.Error(
            message = err.message?.takeIf { it.isNotBlank() } ?: "下载安装包失败，请重试",
            release = release,
          )
        }
      }
    }
  }

  fun cancelDownload() {
    val current = state as? AppUpdateState.Downloading ?: return
    // Increment attempt ID before cancelling so the dying job can never overwrite a subsequent retry's state.
    downloadAttemptId++
    downloadJob?.cancel()
    downloadJob = null
    state = AppUpdateState.UpdateAvailable(release = current.release)
  }

  // Downloads survive navigation, but only a visible update card may launch system UI.
  fun cancelPendingInstall() {
    installJob?.cancel()
    installJob = null
  }

  fun installReady() {
    if (installJob?.isActive == true) return
    val ready = state as? AppUpdateState.ReadyToInstall ?: return
    installJob = scope.launch {
      try {
        val path = suspendRunCatching { controller.findCachedApk(ready.release) }.getOrNull()
        if (state != ready) return@launch
        if (path != ready.apkPath) {
          state = AppUpdateState.Error("安装包已失效，请重新下载", ready.release)
          return@launch
        }
        launchInstall(ready.release, path)
      } finally {
        if (installJob === coroutineContext[Job]) {
          installJob = null
        }
      }
    }
  }

  private suspend fun launchInstall(
    release: AppReleaseInfo,
    apkPath: String,
  ) {
    val result = suspendRunCatching { controller.installApk(apkPath) }.getOrDefault(InstallLaunchResult.Failed)
    val current = state as? AppUpdateState.ReadyToInstall ?: return
    if (current.release != release || current.apkPath != apkPath) return
    when (result) {
      InstallLaunchResult.Launched -> {
        state = AppUpdateState.ReadyToInstall(
          release = release,
          apkPath = apkPath,
          needsInstallPermission = false,
          message = "已调起系统安装程序，请按提示完成更新",
        )
      }
      InstallLaunchResult.PermissionRequested -> {
        state = AppUpdateState.ReadyToInstall(
          release = release,
          apkPath = apkPath,
          needsInstallPermission = true,
          message = "已打开「允许安装未知应用」设置，授权后返回点击「检查权限并安装」",
        )
      }
      InstallLaunchResult.Failed -> {
        state = AppUpdateState.ReadyToInstall(
          release = release,
          apkPath = apkPath,
          needsInstallPermission = false,
          message = "无法自动调起系统安装器，请稍后重试",
        )
      }
    }
  }
}

private object ProcessUpdateSessionHolder {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var cachedSession: AppUpdateSession? = null
  private var cachedController: AppUpdateController? = null

  fun getOrCreate(controller: AppUpdateController): AppUpdateSession {
    val existing = cachedSession
    if (existing != null && cachedController === controller) return existing
    return AppUpdateSession(controller = controller, scope = scope).also {
      cachedController = controller
      cachedSession = it
    }
  }
}

@Composable
fun rememberAppUpdateSession(): AppUpdateSession {
  val controller = rememberAppUpdateController()
  return remember(controller) { ProcessUpdateSessionHolder.getOrCreate(controller) }
}

fun normalizeVersionName(raw: String): String =
  raw.trim().removePrefix("v").removePrefix("V")

/**
 * Semantic version comparison (`1.0.10 > 1.0.9`, `1.1.0 > 1.1.0-beta.1`, `1.4.0-beta.10 > 1.4.0-beta.2`).
 */
fun isRemoteVersionNewer(currentRaw: String, remoteRaw: String): Boolean {
  val current = normalizeVersionName(currentRaw).substringBefore('+')
  val remote = normalizeVersionName(remoteRaw).substringBefore('+')
  if (remote.isEmpty() || current.equals(remote, ignoreCase = true)) return false

  val curParts = current.split("-", limit = 2)
  val remParts = remote.split("-", limit = 2)
  val curNums = curParts[0].split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
  val remNums = remParts[0].split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
  val maxLen = maxOf(curNums.size, remNums.size)
  for (i in 0 until maxLen) {
    val c = curNums.getOrElse(i) { 0 }
    val r = remNums.getOrElse(i) { 0 }
    if (r != c) return r > c
  }

  val curPre = curParts.getOrNull(1)?.takeIf { it.isNotEmpty() }
  val remPre = remParts.getOrNull(1)?.takeIf { it.isNotEmpty() }
  return when {
    curPre == null && remPre == null -> false
    curPre != null && remPre == null -> true // stable > pre-release
    curPre == null && remPre != null -> false
    else -> comparePreRelease(curPre!!, remPre!!) > 0
  }
}

private fun comparePreRelease(curPre: String, remPre: String): Int {
  val curIds = curPre.split('.')
  val remIds = remPre.split('.')
  val maxLen = maxOf(curIds.size, remIds.size)
  for (i in 0 until maxLen) {
    val c = curIds.getOrNull(i)
    val r = remIds.getOrNull(i)
    if (c == null) return 1
    if (r == null) return -1
    val cNum = c.toIntOrNull()
    val rNum = r.toIntOrNull()
    val cmp = when {
      cNum != null && rNum != null -> rNum.compareTo(cNum)
      cNum != null && rNum == null -> 1
      cNum == null && rNum != null -> -1
      else -> r.compareTo(c, ignoreCase = true)
    }
    if (cmp != 0) return cmp
  }
  return 0
}

private val SHA256_REGEX = Regex("SHA-?256[：:\\s`*]+([0-9a-fA-F]{64})", RegexOption.IGNORE_CASE)

fun extractSha256FromNotes(notes: String): String? =
  SHA256_REGEX.find(notes)?.groupValues?.getOrNull(1)?.lowercase()

fun formatReleaseDate(isoUtc: String): String {
  val idx = isoUtc.indexOf('T')
  return if (idx > 0) isoUtc.substring(0, idx) else isoUtc
}

fun formatBytesHuman(bytes: Long): String {
  if (bytes <= 0L) return "未知大小"
  val mb = bytes / (1024.0 * 1024.0)
  return if (mb >= 1.0) {
    val tenths = ((mb * 10.0).toInt()) / 10.0
    "$tenths MB"
  } else {
    "${(bytes / 1024L).coerceAtLeast(1L)} KB"
  }
}

/** Strips redundant Markdown decorations and the trailing SHA-256 line for clean TV display. */
fun cleanReleaseNotesForDisplay(rawNotes: String): String {
  if (rawNotes.isBlank()) return "优化体验与问题修复。"
  return rawNotes
    .lineSequence()
    .map { it.trimEnd() }
    .filterNot { it.trim().startsWith("SHA-256", ignoreCase = true) || it.trim().startsWith("```") }
    .map { line ->
      val t = line.trimStart()
      when {
        t.startsWith("### ") -> t.removePrefix("### ").trim()
        t.startsWith("## ") -> t.removePrefix("## ").trim()
        t.startsWith("# ") -> t.removePrefix("# ").trim()
        t.startsWith("> ") -> t.removePrefix("> ").trim()
        t.startsWith("- ") -> "• " + t.removePrefix("- ").replace("**", "").trim()
        else -> line.replace("**", "").replace("`", "")
      }
    }
    .filter { it.isNotBlank() }
    .joinToString("\n").ifBlank { "优化体验与问题修复。" }
}
