package cattv.update

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import cattv.net.SharedOkHttp
import cattv.util.AppLog
import cattv.util.suspendRunCatching
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response

private const val TAG = "CatTV-Update"
private const val PREFS_NAME = "cattv_update_prefs"
private const val KEY_LAST_CHECK_AT_MS = "last_check_at_ms"
private const val KEY_ETAG = "etag"
private const val KEY_CACHED_RELEASE_BODY = "cached_release_body"
private const val KEY_CACHED_RELEASE_SHA256 = "cached_release_sha256"
private const val AUTO_CHECK_COOLDOWN_MS = 6L * 60L * 60L * 1000L
private const val STALE_APK_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
private const val MAX_SHA256_ASSET_BYTES = 4096

private val HEX_SHA256_REGEX = Regex("\\b([0-9a-fA-F]{64})\\b")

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
    // Never allow HTTPS -> HTTP downgrade on update API / asset redirects.
    .followSslRedirects(false)
    .build()
}

private val githubDownloadClient by lazy {
  SharedOkHttp.baseClient.newBuilder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(45, TimeUnit.SECONDS)
    .followRedirects(true)
    // Never allow HTTPS -> HTTP downgrade during APK downloads.
    .followSslRedirects(false)
    .build()
}

private fun isTrustedGitHubHttpsUrl(rawUrl: String): Boolean {
  val parsed = rawUrl.toHttpUrlOrNull() ?: return false
  if (!parsed.isHttps) return false
  val host = parsed.host.lowercase(Locale.US)
  return host == "github.com" ||
    host == "api.github.com" ||
    host == "objects.githubusercontent.com" ||
    host == "release-assets.githubusercontent.com" ||
    host.endsWith(".githubusercontent.com")
}

private class AndroidAppUpdateController(
  context: Context,
) : AppUpdateController {
  private val appContext = context.applicationContext ?: context
  private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  override val packageId: String = appContext.packageName

  override val currentVersionName: String = runCatching {
    getSelfPackageInfo(flags = 0)?.versionName
  }.getOrNull()?.takeIf { it.isNotBlank() } ?: "1.0.0"

  private fun updatesDir(): File = File(appContext.cacheDir, "updates").apply { mkdirs() }

  private fun safeFileName(raw: String): String {
    val sanitized = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
    return if (sanitized.endsWith(".apk", ignoreCase = true)) sanitized else "$sanitized.apk"
  }

  override suspend fun fetchLatestRelease(forceRefresh: Boolean): AppReleaseInfo? = withContext(Dispatchers.IO) {
    val now = System.currentTimeMillis()
    val cachedBody = prefs.getString(KEY_CACHED_RELEASE_BODY, null)?.takeIf { it.isNotBlank() }
    val cachedSha256 = prefs.getString(KEY_CACHED_RELEASE_SHA256, null)?.takeIf { it.isNotBlank() }

    if (!forceRefresh) {
      val lastCheckAt = prefs.getLong(KEY_LAST_CHECK_AT_MS, 0L)
      if (lastCheckAt > 0L && now - lastCheckAt in 0L until AUTO_CHECK_COOLDOWN_MS && cachedBody != null) {
        val cachedInfo = suspendRunCatching {
          parseReleaseInfo(cachedBody, cachedSha256Override = cachedSha256, allowNetworkShaFetch = false)
        }.getOrNull()
        if (cachedInfo != null) {
          AppLog.i(TAG, "using cached release=${cachedInfo.tagName} within 6h auto-check cooldown")
          return@withContext cachedInfo
        }
      }
    }

    val savedEtag = if (cachedBody != null) prefs.getString(KEY_ETAG, null)?.takeIf { it.isNotBlank() } else null
    val requestBuilder = Request.Builder()
      .url(GITHUB_RELEASES_API_URL)
      .header("Accept", "application/vnd.github+json")
      .header("X-GitHub-Api-Version", "2022-11-28")
      .header("User-Agent", "CatTV/$currentVersionName")
      .get()
    if (savedEtag != null) {
      requestBuilder.header("If-None-Match", savedEtag)
    }

    val call = githubApiClient.newCall(requestBuilder.build())
    call.useCancellable { response ->
      if (response.code == 304 && cachedBody != null) {
        prefs.edit().putLong(KEY_LAST_CHECK_AT_MS, now).apply()
        val cachedInfo = suspendRunCatching {
          parseReleaseInfo(cachedBody, cachedSha256Override = cachedSha256, allowNetworkShaFetch = true)
        }.getOrNull()
        if (cachedInfo != null) {
          if (cachedInfo.expectedSha256 != null && cachedInfo.expectedSha256 != cachedSha256) {
            prefs.edit().putString(KEY_CACHED_RELEASE_SHA256, cachedInfo.expectedSha256).apply()
          }
          AppLog.i(TAG, "release unchanged (304 Not Modified) tag=${cachedInfo.tagName}")
          return@useCancellable cachedInfo
        }
        // Cached payload could not be parsed; clear stale ETag so next attempt fetches fresh body.
        prefs.edit().remove(KEY_ETAG).remove(KEY_CACHED_RELEASE_BODY).remove(KEY_CACHED_RELEASE_SHA256).apply()
        throw IOException("缓存的更新信息已失效，请重新检查")
      }
      if (response.code == 404) {
        prefs.edit().putLong(KEY_LAST_CHECK_AT_MS, now).apply()
        AppLog.i(TAG, "no published GitHub release found (404)")
        return@useCancellable null
      }
      if (response.code == 429 || (response.code == 403 && response.header("X-RateLimit-Remaining") == "0")) {
        throw IOException("GitHub 接口访问过于频繁，请稍后再试")
      }
      if (!response.isSuccessful) {
        throw IOException("检查更新失败（HTTP ${response.code}）")
      }
      val text = response.body?.string().orEmpty()
      if (text.isBlank()) throw IOException("GitHub 返回空响应")
      val info = parseReleaseInfo(text, cachedSha256Override = null, allowNetworkShaFetch = true)

      val editor = prefs.edit()
        .putLong(KEY_LAST_CHECK_AT_MS, now)
        .putString(KEY_CACHED_RELEASE_BODY, text)
      val responseEtag = response.header("ETag")?.takeIf { it.isNotBlank() }
      if (responseEtag != null) {
        editor.putString(KEY_ETAG, responseEtag)
      } else {
        editor.remove(KEY_ETAG)
      }
      if (info?.expectedSha256 != null) {
        editor.putString(KEY_CACHED_RELEASE_SHA256, info.expectedSha256)
      } else {
        editor.remove(KEY_CACHED_RELEASE_SHA256)
      }
      editor.apply()

      if (info != null) {
        AppLog.i(
          TAG,
          "latest release=${info.tagName} current=$currentVersionName apk=${info.apkName} hasSha256=${info.expectedSha256 != null}",
        )
      }
      info
    }
  }

  private suspend fun parseReleaseInfo(
    bodyText: String,
    cachedSha256Override: String?,
    allowNetworkShaFetch: Boolean,
  ): AppReleaseInfo? {
    val dto = updateJson.decodeFromString(GitHubReleaseDto.serializer(), bodyText)
    if (dto.draft || dto.tagName.isBlank()) return null

    val apkAssets = dto.assets.filter {
      it.name.endsWith(".apk", ignoreCase = true) && it.browserDownloadUrl.isNotBlank()
    }
    val apkAsset = apkAssets.firstOrNull { it.name.contains("CatTV", ignoreCase = true) }
      ?: apkAssets.firstOrNull()
      ?: return null

    if (!isTrustedGitHubHttpsUrl(apkAsset.browserDownloadUrl)) {
      AppLog.w(TAG, "rejected untrusted apk download url=${AppLog.redactUrl(apkAsset.browserDownloadUrl)}")
      throw IOException("安装包下载地址不受信任")
    }

    val notes = dto.body.orEmpty()
    var expectedSha256 = extractSha256FromNotes(notes) ?: cachedSha256Override
    if (expectedSha256 == null && allowNetworkShaFetch) {
      val shaAsset = dto.assets.firstOrNull {
        it.name.equals("${apkAsset.name}.sha256", ignoreCase = true)
      } ?: dto.assets.firstOrNull {
        it.name.endsWith(".sha256", ignoreCase = true) &&
          it.name.startsWith(apkAsset.name.removeSuffix(".apk"), ignoreCase = true)
      } ?: dto.assets.firstOrNull {
        it.name.endsWith(".sha256", ignoreCase = true)
      }
      if (shaAsset != null && isTrustedGitHubHttpsUrl(shaAsset.browserDownloadUrl)) {
        expectedSha256 = fetchSha256FromAsset(shaAsset.browserDownloadUrl)
      }
    }

    return AppReleaseInfo(
      tagName = dto.tagName.trim(),
      versionName = normalizeVersionName(dto.tagName),
      title = dto.name?.takeIf { it.isNotBlank() } ?: "CatTV ${dto.tagName}",
      notes = notes,
      publishedAt = dto.publishedAt.orEmpty(),
      htmlUrl = dto.htmlUrl ?: "$GITHUB_REPO_WEB_URL/releases/tag/${dto.tagName}",
      apkName = apkAsset.name,
      apkDownloadUrl = apkAsset.browserDownloadUrl,
      apkSizeBytes = apkAsset.size,
      expectedSha256 = expectedSha256,
    )
  }

  private suspend fun fetchSha256FromAsset(assetUrl: String): String? {
    if (!isTrustedGitHubHttpsUrl(assetUrl)) return null
    val request = Request.Builder()
      .url(assetUrl)
      .header("User-Agent", "CatTV/$currentVersionName")
      .get()
      .build()
    val call = githubApiClient.newCall(request)
    return try {
      call.useCancellable { response ->
        if (!response.isSuccessful) return@useCancellable null
        if (!isTrustedGitHubHttpsUrl(response.request.url.toString())) {
          AppLog.w(TAG, "rejected untrusted sha256 redirect url=${AppLog.redactUrl(response.request.url.toString())}")
          return@useCancellable null
        }
        val bytes = response.body?.byteStream()?.use { stream ->
          val buf = ByteArray(MAX_SHA256_ASSET_BYTES)
          var total = 0
          while (total < buf.size) {
            currentCoroutineContext().ensureActive()
            val n = stream.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
          }
          buf.copyOf(total)
        } ?: return@useCancellable null
        val text = String(bytes, Charsets.UTF_8)
        HEX_SHA256_REGEX.find(text)?.groupValues?.getOrNull(1)?.lowercase(Locale.US)
      }
    } catch (e: IOException) {
      AppLog.w(TAG, "failed to fetch .sha256 asset: ${e.message}")
      null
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
    val verified = runCatching { verifyApkPackageAndSignature(file) }.isSuccess
    if (!verified) {
      AppLog.w(TAG, "cached apk package/signature verification failed, removing ${file.name}")
      runCatching { file.delete() }
      return@withContext null
    }
    file.absolutePath
  }

  override suspend fun downloadApk(
    release: AppReleaseInfo,
    onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
  ): String = withContext(Dispatchers.IO) {
    if (!isTrustedGitHubHttpsUrl(release.apkDownloadUrl)) {
      throw IOException("安装包下载地址不受信任，已中止下载")
    }

    findCachedApk(release)?.let { cached ->
      val len = File(cached).length()
      withContext(Dispatchers.Main) { onProgress(len, len) }
      return@withContext cached
    }

    val dir = updatesDir()
    val finalFile = File(dir, safeFileName(release.apkName))
    val partFile = File.createTempFile("cattv-dl-", ".part", dir)

    val request = Request.Builder()
      .url(release.apkDownloadUrl)
      .header("User-Agent", "CatTV/$currentVersionName")
      .get()
      .build()

    val call = githubDownloadClient.newCall(request)
    try {
      call.useCancellable { response ->
        if (!response.isSuccessful) {
          throw IOException("下载失败（HTTP ${response.code}）")
        }
        val finalUrl = response.request.url.toString()
        if (!isTrustedGitHubHttpsUrl(finalUrl)) {
          AppLog.w(TAG, "rejected untrusted redirect target=${AppLog.redactUrl(finalUrl)}")
          throw IOException("安装包重定向地址不受信任，已中止下载")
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
          throw IOException("安装包下载不完整，请重试")
        }

        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val expectedSha256 = release.expectedSha256
        if (expectedSha256 != null && !expectedSha256.equals(actualSha256, ignoreCase = true)) {
          AppLog.w(TAG, "sha256 mismatch expected=$expectedSha256 actual=$actualSha256")
          throw IOException("安装包校验失败（SHA-256 不匹配），请重试")
        }

        verifyApkPackageAndSignature(partFile)

        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
          partFile.copyTo(finalFile, overwrite = true)
        }

        // Remove older cached APKs once the new one is verified (leave any unrelated temp .part untouched).
        dir.listFiles()?.forEach { f ->
          if (f.isFile && f.name.endsWith(".apk", ignoreCase = true) && f.absolutePath != finalFile.absolutePath) {
            runCatching { f.delete() }
          }
        }

        withContext(Dispatchers.Main) { onProgress(downloaded, downloaded) }
        AppLog.i(TAG, "downloaded & verified apk=${finalFile.name} size=$downloaded sha256=$actualSha256")
        finalFile.absolutePath
      }
    } finally {
      if (partFile.exists()) {
        runCatching { partFile.delete() }
      }
    }
  }

  override fun installApk(apkPath: String): InstallLaunchResult {
    val file = File(apkPath)
    if (!file.isFile || file.length() <= 0L) {
      AppLog.w(TAG, "installApk missing file=$apkPath")
      return InstallLaunchResult.Failed
    }
    val inUpdatesDir = runCatching {
      file.canonicalFile.parentFile == updatesDir().canonicalFile
    }.getOrDefault(false)
    if (!inUpdatesDir) {
      AppLog.w(TAG, "installApk rejected path outside updates cache")
      return InstallLaunchResult.Failed
    }

    if (!appContext.packageManager.canRequestPackageInstalls()) {
      val settingsIntent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        Uri.parse("package:${appContext.packageName}"),
      ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      val openedSettings = try {
        appContext.startActivity(settingsIntent)
        true
      } catch (e: ActivityNotFoundException) {
        AppLog.i(TAG, "unknown-sources settings activity missing on this TV ROM; trying direct install intent")
        false
      } catch (t: Throwable) {
        AppLog.w(TAG, "unknown-sources settings unavailable, trying direct install intent", t)
        false
      }
      if (openedSettings) return InstallLaunchResult.PermissionRequested
    }

    return try {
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
      try {
        appContext.startActivity(viewIntent)
        AppLog.i(TAG, "launched system installer for ${file.name}")
      } catch (_: ActivityNotFoundException) {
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
      }
      InstallLaunchResult.Launched
    } catch (err: Throwable) {
      AppLog.e(TAG, "failed to launch installer for $apkPath", err)
      InstallLaunchResult.Failed
    }
  }

  override suspend fun cleanupStaleApks() = withContext(Dispatchers.IO) {
    val dir = File(appContext.cacheDir, "updates")
    if (!dir.isDirectory) return@withContext
    val now = System.currentTimeMillis()
    val versionRegex = Regex("v(\\d+(?:\\.\\d+)+(?:-[0-9A-Za-z.]+)?)", RegexOption.IGNORE_CASE)
    dir.listFiles()?.forEach { f ->
      if (!f.isFile) return@forEach
      if (f.name.endsWith(".part", ignoreCase = true)) {
        runCatching { f.delete() }
        return@forEach
      }
      val isExpired = f.lastModified() > 0L && (now - f.lastModified()) > STALE_APK_MAX_AGE_MS
      val verInName = versionRegex.find(f.name)?.groupValues?.getOrNull(1)
      val isObsolete = verInName != null && !isRemoteVersionNewer(currentVersionName, verInName)
      if (isExpired || isObsolete) {
        AppLog.i(TAG, "cleaning up stale apk ${f.name} expired=$isExpired obsolete=$isObsolete")
        runCatching { f.delete() }
      }
    }
  }

  private fun verifyApkPackageAndSignature(apkFile: File) {
    val signingFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      PackageManager.GET_SIGNING_CERTIFICATES
    } else {
      @Suppress("DEPRECATION")
      PackageManager.GET_SIGNATURES
    }

    val installedInfo = getSelfPackageInfo(signingFlag)
      ?: throw IOException("无法读取当前应用签名信息")
    var installedSigners = extractSignerDigests(installedInfo)
    if (installedSigners.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      @Suppress("DEPRECATION")
      val fallback = getSelfPackageInfo(PackageManager.GET_SIGNATURES)
      if (fallback != null) installedSigners = extractSignerDigests(fallback)
    }
    if (installedSigners.isEmpty()) {
      throw IOException("当前应用签名证书为空，无法校验更新包")
    }

    val archiveInfo = getArchivePackageInfo(apkFile.absolutePath, signingFlag)
      ?: throw IOException("安装包损坏或无法解析")
    if (archiveInfo.packageName != appContext.packageName) {
      AppLog.w(TAG, "apk packageName mismatch expected=${appContext.packageName} actual=${archiveInfo.packageName}")
      throw IOException("安装包应用 ID 不匹配，已拒绝安装")
    }

    var archiveSigners = extractSignerDigests(archiveInfo)
    if (archiveSigners.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      @Suppress("DEPRECATION")
      val fallback = getArchivePackageInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
      if (fallback != null) archiveSigners = extractSignerDigests(fallback)
    }
    if (archiveSigners.isEmpty()) {
      throw IOException("安装包缺少有效签名证书，已拒绝安装")
    }

    val multipleSigners = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && (
      archiveInfo.signingInfo?.hasMultipleSigners() == true ||
        installedInfo.signingInfo?.hasMultipleSigners() == true
      )
    val matched = if (multipleSigners) {
      archiveSigners == installedSigners
    } else {
      archiveSigners.any { it in installedSigners }
    }
    if (!matched) {
      AppLog.w(TAG, "apk signing certificate mismatch for ${apkFile.name}")
      throw IOException("安装包签名与当前版本不一致，已拒绝安装")
    }
  }

  private fun getSelfPackageInfo(flags: Int): PackageInfo? {
    val pm = appContext.packageManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      pm.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
      @Suppress("DEPRECATION")
      pm.getPackageInfo(appContext.packageName, flags)
    }
  }

  private fun getArchivePackageInfo(archivePath: String, flags: Int): PackageInfo? {
    val pm = appContext.packageManager
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
      @Suppress("DEPRECATION")
      pm.getPackageArchiveInfo(archivePath, flags)
    }
  }

  private fun extractSignerDigests(packageInfo: PackageInfo): Set<String> {
    val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val info = packageInfo.signingInfo
      when {
        info == null -> {
          @Suppress("DEPRECATION")
          packageInfo.signatures
        }
        info.hasMultipleSigners() -> info.apkContentsSigners
        else -> info.signingCertificateHistory
      }
    } else {
      @Suppress("DEPRECATION")
      packageInfo.signatures
    }.orEmpty()

    if (signatures.isEmpty()) return emptySet()
    val md = MessageDigest.getInstance("SHA-256")
    return signatures.mapTo(LinkedHashSet()) { sig ->
      md.reset()
      md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
    }
  }
}

private suspend fun <T> Call.useCancellable(
  block: suspend (Response) -> T,
): T {
  val job = currentCoroutineContext()[Job]
  val handle = job?.invokeOnCompletion { cause ->
    if (cause != null) cancel()
  }
  return try {
    currentCoroutineContext().ensureActive()
    execute().use { response ->
      block(response)
    }
  } catch (e: IOException) {
    currentCoroutineContext().ensureActive()
    throw e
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
