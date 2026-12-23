package cattv.update

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.*

class AppUpdateSessionTest {
  private val release = AppReleaseInfo("v2.0.0", "2.0.0", "CatTV", "", "", "", "CatTV.apk", "", 500, null)

  private inner class FakeController : AppUpdateController {
    override val currentVersionName = "1.0.0"
    override val packageId = "test"
    var latest: AppReleaseInfo? = release
    var cached: String? = null
    var installs = 0
    var downloads = 0
    var permission = false
    var failure: String? = null
    var waitForDownload: CompletableDeferred<Unit>? = null
    override suspend fun fetchLatestRelease(forceRefresh: Boolean): AppReleaseInfo? {
      failure?.let { error(it) }
      return latest
    }
    override suspend fun cleanupStaleApks() = Unit
    override suspend fun findCachedApk(release: AppReleaseInfo) = cached
    override suspend fun downloadApk(release: AppReleaseInfo, onProgress: (Long, Long) -> Unit): String {
      downloads++
      onProgress(100, 500)
      waitForDownload?.await()
      cached = "local.apk"
      return "local.apk"
    }
    override suspend fun installApk(apkPath: String): InstallLaunchResult {
      installs++
      return if (permission) InstallLaunchResult.Launched else InstallLaunchResult.PermissionRequested
    }
  }

  @Test fun missingReleaseAndFailedChecksAreNotUpToDate() = runBlocking {
    val fake = FakeController()
    val session = AppUpdateSession(fake, this)
    session.checkForUpdate(true)
    yield()
    assertIs<AppUpdateState.UpdateAvailable>(session.state)
    fake.latest = null
    session.checkForUpdate(true)
    yield()
    assertIs<AppUpdateState.Error>(session.state)
    assertNull(session.availableRelease)
    fake.failure = "发布页暂无可用的 APK 安装包"
    session.checkForUpdate(true)
    yield()
    assertEquals(fake.failure, assertIs<AppUpdateState.Error>(session.state).message)
    fake.failure = null
    fake.latest = release.copy(versionName = "1.0.0", tagName = "v1.0.0")
    session.checkForUpdate(true)
    yield()
    assertTrue(session.state is AppUpdateState.UpToDate)
  }

  @Test fun downloadWaitsForClickAndPermissionCanBeRetried() = runBlocking {
    val fake = FakeController()
    val session = AppUpdateSession(fake, this)
    session.startDownload(release)
    yield()
    assertIs<AppUpdateState.ReadyToInstall>(session.state)
    assertEquals(0, fake.installs)
    session.installReady()
    yield()
    assertTrue(assertIs<AppUpdateState.ReadyToInstall>(session.state).needsInstallPermission)
    fake.permission = true
    session.installReady()
    yield()
    assertFalse(assertIs<AppUpdateState.ReadyToInstall>(session.state).needsInstallPermission)
    assertEquals(2, fake.installs)
  }

  @Test fun cachedApkNeedsConfirmationAndIsRecheckedBeforeInstall() = runBlocking {
    val fake = FakeController().apply { cached = "local.apk" }
    val session = AppUpdateSession(fake, this)
    session.startDownload(release)
    yield()
    assertEquals(0, fake.downloads)
    assertIs<AppUpdateState.ReadyToInstall>(session.state)
    fake.cached = null
    session.installReady()
    yield()
    assertEquals(0, fake.installs)
    assertEquals(release, assertIs<AppUpdateState.Error>(session.state).release)
  }

  @Test fun leavingSettingsCancelsPendingInstall() = runBlocking {
    val fake = FakeController().apply { cached = "local.apk" }
    val session = AppUpdateSession(fake, this)
    session.startDownload(release)
    yield()
    session.installReady()
    session.cancelPendingInstall()
    yield()
    assertEquals(0, fake.installs)
    assertTrue(session.state is AppUpdateState.ReadyToInstall)
  }

  @Test fun cancelAndRetryIsolatedFromOldDownload() = runBlocking {
    val fake = FakeController().apply { waitForDownload = CompletableDeferred() }
    val session = AppUpdateSession(fake, this)
    session.startDownload(release)
    session.startDownload(release)
    yield()
    assertEquals(1, fake.downloads)
    assertEquals(100L, assertIs<AppUpdateState.Downloading>(session.state).downloadedBytes)
    session.cancelDownload()
    fake.waitForDownload = null
    session.startDownload(release)
    yield()
    assertIs<AppUpdateState.ReadyToInstall>(session.state)
    assertEquals(2, fake.downloads)
    assertEquals(0, fake.installs)
  }

  @Test fun longNotesKeepKnownIssuesAtEnd() {
    val notes = (1..15).joinToString("\n") { "- 修改 $it" } + "\n### 已知问题\n- 首次滚动\n- 后台重启\nSHA-256: 123"
    val result = cleanReleaseNotesForDisplay(notes)
    assertEquals(18, result.lines().size)
    assertTrue(result.endsWith("已知问题\n• 首次滚动\n• 后台重启"))
  }
}
