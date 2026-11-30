package cattv.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import cattv.net.SharedOkHttp
import cattv.util.AppLog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Request

private const val TAG = "CatTV-Update"

@Serializable
private data class GitHubReleaseDto(
  @SerialName("tag_name") val tagName: String = "",
  val name: String? = null,
  val body: String? = null,
  @SerialName("published_at") val publishedAt: String? = null,
  @SerialName("html_url") val htmlUrl: String? = null,
  val draft: Boolean = false,
  val prerelease: Boolean = false,
  val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
private data class GitHubAssetDto(
  val name: String = "",
  @SerialName("browser_download_url") val browserDownloadUrl: String = "",
  val size: Long = 0L,
)

private val updateJson = Json {
  ignoreUnknownKeys = true
  isLenient = true
}

private val githubApiClient by lazy {
  SharedOkHttp.baseClient.newBuilder()
    .connectTimeout(12, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()
}

private val githubDownloadClient by lazy {
  SharedOkHttp.baseClient.newBuilder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .followRedirects(true)
    .followSslRedirects(true)
    .build()
}

private class AndroidAppUpdateController(
  context: Context,
) : AppUpdateController {
  private val appContext = context.applicationContext ?: context

  override val packageId: String = appContext.packageName

  override val currentVersionName: String = runCatching {
    appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
  }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.0.0"

  private fun updatesDir(): File = File(appContext.cacheDir, "updates").apply { mkdirs() }

  private fun safeFileName(raw: String): String {
    val sanitized = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
    return if (sanitized.endsWith(".apk", ignoreCase = true)) sanitized else "$sanitized.apk"
  }

  override suspend fun fetchLatestRelease(): AppReleaseInfo? = withContext(Dispatchers.IO) {
    val request = Request.Builder()
      .url(GITHUB_RELEASES_API_URL)
      .header("Accept", "application/vnd.github+json")
      .header("X-GitHub-Api-Version", "2022-11-28")
      .header("User-Agent", "CatTV/$currentVersionName")
      .get()
      .build()

    val call = githubApiClient.newCall(request)
    try {
      call.executeCancellable().use { response ->
        if (response.code == 404) {
          AppLog.i(TAG, "no published GitHub release found (404)")
          return@withContext null
        }
        if (response.code == 403 && response.header("X-RateLimit-Remaining") == "0") {
          throw IOException("GitHub 接口访问过于频繁，请稍后再试")
        }
        if (!response.isSuccessful) {
          throw IOException("检查更新失败（HTTP ${response.code}）")
        }
        val text = response.body?.string().orEmpty()
        if (text.isBlank()) throw IOException("GitHub 返回空响应")
        val dto = updateJson.decodeFromString(GitHubReleaseDto.serializer(), text)
        if (dto.draft || dto.tagName.isBlank()) return@withContext null

        val apkAssets = dto.assets.filter {
          it.name.endsWith(".apk", ignoreCase = true) && it.browserDownloadUrl.isNotBlank()
        }
        val apkAsset = apkAssets.firstOrNull { it.name.contains("CatTV", ignoreCase = true) }
          ?: apkAssets.firstOrNull()
          ?: return@withContext null

        val notes = dto.body.orEmpty()
        val info = AppReleaseInfo(
          tagName = dto.tagName.trim(),
          versionName = normalizeVersionName(dto.tagName),
          title = dto.name?.takeIf { it.isNotBlank() } ?: "CatTV ${dto.tagName}",
          notes = notes,
          publishedAt = dto.publishedAt.orEmpty(),
          htmlUrl = dto.htmlUrl ?: "$GITHUB_REPO_WEB_URL/releases/tag/${dto.tagName}",
          apkName = apkAsset.name,
          apkDownloadUrl = apkAsset.browserDownloadUrl,
          apkSizeBytes = apkAsset.size,
          expectedSha256 = extractSha256FromNotes(notes),
        )
        AppLog.i(TAG, "latest release=${info.tagName} current=$currentVersionName apk=${info.apkName}")
        info
      }
    } catch (e: CancellationException) {
      call.cancel()
      throw e
    }
  }

  override suspend fun findCachedApk(release: AppReleaseInfo): String? = withContext(Dispatchers.IO) {
    val file = File(updatesDir(), safeFileName(release.apkName))
    if (!file.isFile || file.length() <= 0L) return@withContext null
    if (release.apkSizeBytes > 0L && file.length() != release.apkSizeBytes) {
      runCatching { file.delete() }
      return@withContext null
    }
    val expectedHash = release.expectedSha256
    if (expectedHash != null) {
      val actualHash = runCatching { computeFileSha256(file) }.getOrNull()
      if (!expectedHash.equals(actualHash, ignoreCase = true)) {
        AppLog.w(TAG, "cached apk sha256 mismatch, removing ${file.name}")
        runCatching { file.delete() }
        return@withContext null
      }
    }
    file.absolutePath
  }

  override suspend fun downloadApk(
    release: AppReleaseInfo,
    onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
  ): String = withContext(Dispatchers.IO) {
    findCachedApk(release)?.let { cached ->
      val len = File(cached).length()
      withContext(Dispatchers.Main) { onProgress(len, len) }
      return@withContext cached
    }

    val dir = updatesDir()
    val finalFile = File(dir, safeFileName(release.apkName))
    val partFile = File(dir, "${finalFile.name}.part")
    if (partFile.exists()) runCatching { partFile.delete() }

    val request = Request.Builder()
      .url(release.apkDownloadUrl)
      .header("User-Agent", "CatTV/$currentVersionName")
      .get()
      .build()

    val call = githubDownloadClient.newCall(request)
    try {
      call.executeCancellable().use { response ->
        if (!response.isSuccessful) {
          throw IOException("下载失败（HTTP ${response.code}）")
        }
        val body = response.body ?: throw IOException("安装包响应为空")
        val contentLength = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes
        val digest = MessageDigest.getInstance("SHA-256")
        var downloaded = 0L
        var lastEmitNs = 0L
        val buffer = ByteArray(32 * 1024)

        body.byteStream().use { input ->
          FileOutputStream(partFile).use { output ->
            while (true) {
              currentCoroutineContext().ensureActive()
              val read = input.read(buffer)
              if (read < 0) break
              if (read == 0) continue
              output.write(buffer, 0, read)
              digest.update(buffer, 0, read)
              downloaded += read
              val nowNs = System.nanoTime()
              if (nowNs - lastEmitNs >= 120_000_000L) {
                lastEmitNs = nowNs
                val cur = downloaded
                withContext(Dispatchers.Main) { onProgress(cur, contentLength) }
              }
            }
            output.flush()
          }
        }

        if (downloaded <= 0L || (release.apkSizeBytes > 0L && downloaded != release.apkSizeBytes)) {
          runCatching { partFile.delete() }
          throw IOException("安装包下载不完整，请重试")
        }

        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val expectedSha256 = release.expectedSha256
        if (expectedSha256 != null && !expectedSha256.equals(actualSha256, ignoreCase = true)) {
          runCatching { partFile.delete() }
          AppLog.w(TAG, "sha256 mismatch expected=$expectedSha256 actual=$actualSha256")
          throw IOException("安装包校验失败（SHA-256 不匹配），请重试")
        }

        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
          partFile.copyTo(finalFile, overwrite = true)
          partFile.delete()
        }

        // Remove older cached APKs once the new one is verified.
        dir.listFiles()?.forEach { f ->
          if (f.absolutePath != finalFile.absolutePath) runCatching { f.delete() }
        }

        withContext(Dispatchers.Main) { onProgress(downloaded, downloaded) }
        AppLog.i(TAG, "downloaded apk=${finalFile.name} size=$downloaded sha256=$actualSha256")
        finalFile.absolutePath
      }
    } catch (e: CancellationException) {
      call.cancel()
      runCatching { partFile.delete() }
      throw e
    } catch (e: Throwable) {
      runCatching { partFile.delete() }
      throw e
    }
  }

  override fun installApk(apkPath: String): InstallLaunchResult {
    val file = File(apkPath)
    if (!file.isFile || file.length() <= 0L) {
      AppLog.w(TAG, "installApk missing file=$apkPath")
      return InstallLaunchResult.Failed
    }

    if (!appContext.packageManager.canRequestPackageInstalls()) {
      val settingsIntent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${appContext.packageName}"),
      ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      val canOpenSettings = settingsIntent.resolveActivity(appContext.packageManager) != null
      val openedSettings = if (canOpenSettings) {
        runCatching {
          appContext.startActivity(settingsIntent)
          true
        }.getOrElse {
          AppLog.w(TAG, "unknown-sources settings unavailable, trying direct install intent", it)
          false
        }
      } else {
        AppLog.i(TAG, "unknown-sources settings activity missing on this TV ROM; trying direct install intent")
        false
      }
      if (openedSettings) return InstallLaunchResult.PermissionRequested
    }

    return runCatching {
      val contentUri = FileProvider.getUriForFile(
        appContext,
        "${appContext.packageName}.fileprovider",
        file,
      )
      val clip = ClipData.newRawUri("apk", contentUri)
      val viewIntent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(contentUri, "application/vnd.android.package-archive")
        clipData = clip
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      val launchedView = if (viewIntent.resolveActivity(appContext.packageManager) != null) {
        runCatching {
          appContext.startActivity(viewIntent)
          true
        }.getOrDefault(false)
      } else {
        false
      }
      if (!launchedView) {
        @Suppress("DEPRECATION")
        val legacyInstallIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
          data = contentUri
          clipData = clip
          putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
          putExtra(Intent.EXTRA_RETURN_RESULT, false)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(legacyInstallIntent)
        AppLog.i(TAG, "launched fallback ACTION_INSTALL_PACKAGE for ${file.name}")
      } else {
        AppLog.i(TAG, "launched system installer for ${file.name}")
      }
      InstallLaunchResult.Launched
    }.getOrElse { err ->
      AppLog.e(TAG, "failed to launch installer for $apkPath", err)
      InstallLaunchResult.Failed
    }
  }

  override suspend fun cleanupStaleApks() = withContext(Dispatchers.IO) {
    val dir = File(appContext.cacheDir, "updates")
    if (!dir.isDirectory) return@withContext
    val versionRegex = Regex("v(\\d+(?:\\.\\d+)+)", RegexOption.IGNORE_CASE)
    dir.listFiles()?.forEach { f ->
      if (f.name.endsWith(".part")) {
        runCatching { f.delete() }
        return@forEach
      }
      val verInName = versionRegex.find(f.name)?.groupValues?.getOrNull(1)
      val isObsolete = verInName != null && !isRemoteVersionNewer(currentVersionName, verInName)
      if (isObsolete) {
        AppLog.i(TAG, "cleaning up installed/obsolete apk ${f.name}")
        runCatching { f.delete() }
      }
    }
  }
}

private suspend fun Call.executeCancellable(): okhttp3.Response {
  val job = currentCoroutineContext()[kotlinx.coroutines.Job]
  val handle = job?.invokeOnCompletion { if (it is CancellationException) cancel() }
  return try {
    execute()
  } finally {
    handle?.dispose()
  }
}

private fun computeFileSha256(file: File): String {
  val digest = MessageDigest.getInstance("SHA-256")
  val buf = ByteArray(32 * 1024)
  FileInputStream(file).use { input ->
    while (true) {
      val read = input.read(buf)
      if (read < 0) break
      if (read > 0) digest.update(buf, 0, read)
    }
  }
  return digest.digest().joinToString("") { "%02x".format(it) }
}

@Composable
actual fun rememberAppUpdateController(): AppUpdateController {
  val context = LocalContext.current
  return remember(context) { AndroidAppUpdateController(context) }
}
