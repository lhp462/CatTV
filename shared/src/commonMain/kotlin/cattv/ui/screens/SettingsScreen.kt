package cattv.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cattv.state.AppState
import cattv.state.ThemeMode
import cattv.theme.catTv
import cattv.ui.components.CategoryPill
import cattv.ui.components.ScreenHeader
import cattv.ui.player.VideoRenderMode
import cattv.ui.system.LocalIsTv
import cattv.ui.system.UiFormFactorMode
import cattv.ui.system.rememberDeviceMediaSummary
import cattv.update.AppReleaseInfo
import cattv.update.AppUpdateSession
import cattv.update.AppUpdateState
import cattv.update.GITHUB_REPO
import cattv.update.cleanReleaseNotesForDisplay
import cattv.update.formatBytesHuman
import cattv.update.formatReleaseDate
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.width

@OptIn(ExperimentalLayoutApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
  appState: AppState,
  updateSession: AppUpdateSession,
  modifier: Modifier = Modifier,
) {
  val isTv = LocalIsTv
  val p = MaterialTheme.catTv
  val primaryFocusRequester = remember { FocusRequester() }
  val mediaSummary = rememberDeviceMediaSummary()

  // Dismiss startup banner once the user arrives in Settings.
  LaunchedEffect(Unit) {
    updateSession.dismissStartupBanner()
  }

  val pages = listOf("显示与外观", "播放与画质", "弹幕设置", "性能与存储", "关于与更新")
  var active by remember { mutableStateOf(if (updateSession.availableRelease != null) 4 else 0) }
  val nav = remember { FocusRequester() }
  var navFocused by remember { mutableStateOf(false) }
  cattv.ui.components.TvDialogFocusEffect(enabled = isTv, primary = nav, hasFocus = { navFocused })
  val prefs = appState.preferences
  val clearImages = cattv.ui.components.rememberImageCacheClearer()
  val scope = rememberCoroutineScope()
  var confirmClear by remember { mutableStateOf(false) }
  var disableHistory by remember { mutableStateOf(false) }
  var clearResult by remember { mutableStateOf("") }
  if (confirmClear) {
    androidx.compose.material3.AlertDialog(
      onDismissRequest = { confirmClear = false },
      title = { Text(if (disableHistory) "关闭最近观看并清空记录？" else "清空观看记录？") },
      text = { Text("此操作无法撤销，关注和收藏不会受影响。") },
      dismissButton = { CategoryPill("取消", false, { confirmClear = false }) },
      confirmButton = { CategoryPill("确认清空", true, {
        if (disableHistory) appState.updatePreferences(appState.preferences.copy(rememberViewing = false))
        else appState.clearRecentlyWatched()
        clearResult = "已清空观看记录"
        confirmClear = false
      }) },
    )
  }
  val panel: @Composable (Int) -> Unit = { page ->
    when (page) {
      0 -> SettingsSectionCard(pages[0], Icons.Default.Tune) {
        SettingOptionRow(
          title = "主题外观",
          subtitle = "默认深色更适合客厅大屏观看",
        ) {
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            CategoryPill(
              label = "跟随系统",
              selected = appState.themeMode == ThemeMode.System,
              onClick = { appState.updateThemeMode(ThemeMode.System) },
            )
            CategoryPill(
              label = "深色",
              selected = appState.themeMode == ThemeMode.Dark,
              onClick = { appState.updateThemeMode(ThemeMode.Dark) },
            )
            CategoryPill(
              label = "浅色",
              selected = appState.themeMode == ThemeMode.Light,
              onClick = { appState.updateThemeMode(ThemeMode.Light) },
            )
          }
        }

        if (isTv) {
          SettingOptionRow(
            title = "屏幕防裁切",
            subtitle = "部分老电视边缘会被裁切，开启后四周留出安全边距",
          ) {
            FlowRow(
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              CategoryPill(
                label = "关闭",
                selected = !appState.tvOverscanSafeArea,
                onClick = { appState.updateTvOverscanSafeArea(false) },
              )
              CategoryPill(
                label = "开启安全边距",
                selected = appState.tvOverscanSafeArea,
                onClick = { appState.updateTvOverscanSafeArea(true) },
              )
            }
          }
        }

        SettingOptionRow(
          title = "界面形态",
          subtitle = "默认自动识别 TV 大屏或触控界面",
        ) {
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            CategoryPill(
              label = "自动识别",
              selected = appState.uiFormFactorMode == UiFormFactorMode.Auto,
              onClick = { appState.updateUiFormFactorMode(UiFormFactorMode.Auto) },
            )
            CategoryPill(
              label = "TV 大屏",
              selected = appState.uiFormFactorMode == UiFormFactorMode.Tv,
              onClick = { appState.updateUiFormFactorMode(UiFormFactorMode.Tv) },
            )
            CategoryPill(
              label = "手机触控",
              selected = appState.uiFormFactorMode == UiFormFactorMode.Mobile,
              onClick = { appState.updateUiFormFactorMode(UiFormFactorMode.Mobile) },
            )
          }
        }
        ToggleSetting("大字体", "放大标题、正文和操作提示", prefs.largeText) {
          appState.updatePreferences(prefs.copy(largeText = it))
        }
        if (isTv) {
          SettingOptionRow("每行直播间", "自动模式会根据屏幕宽度调整卡片数量") {
            Choices(listOf(0, 3, 4, 5, 6), prefs.columns, { if (it == 0) "自动" else "$it 列" }) {
              appState.updatePreferences(prefs.copy(columns = it))
            }
          }
          ToggleSetting("精简分区顶部", "自动和流畅优先固定紧凑顶部，画质优先向下浏览时收起标题和次要分类", prefs.compactHeader) {
            appState.updatePreferences(prefs.copy(compactHeader = it))
          }
        }
      }
      1 -> SettingsSectionCard(pages[1], Icons.Default.Tune) {
        SettingOptionRow(
          title = "播放兼容",
          subtitle = "${appState.videoRenderMode.shortDesc}（本机默认：${mediaSummary.autoRenderStrategyLabel}）",
        ) {
          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            VideoRenderMode.entries.forEach { mode ->
              CategoryPill(
                label = mode.label,
                selected = appState.videoRenderMode == mode,
                onClick = { appState.updateVideoRenderMode(mode) },
              )
            }
          }
        }
        SettingOptionRow("视频增强", "开启后增加图形负载，出现掉帧时会自动降低强度") {
          Choices(cattv.ui.player.VideoSharpenMode.entries, appState.videoSharpenMode, { it.label }, appState::updateVideoSharpenMode)
        }
        ToggleSetting("记住清晰度和线路", "按平台沿用手动选择，未选择时使用自动模式", prefs.rememberStream) {
          appState.updatePreferences(prefs.copy(rememberStream = it, streams = emptyMap()))
        }
        ToggleSetting("播放诊断", "观看时显示分辨率、帧率、解码和缓冲信息", prefs.diagnostics) {
          appState.updatePreferences(prefs.copy(diagnostics = it))
        }
      }
      2 -> SettingsSectionCard(pages[2], Icons.Default.Tune) {
        ToggleSetting("默认开启弹幕", "下次进入直播间时生效", prefs.danmaku) {
          appState.updatePreferences(prefs.copy(danmaku = it))
        }
        SettingOptionRow("弹幕字号", "播放时也可在播控面板调整") {
          Choices(listOf(1f, 1.15f, 1.2f, 1.3f, 1.45f), if (isTv) appState.landscapeDanmakuFontScale else appState.danmakuFontScale,
            { "${(it * 100).toInt()}%" }) {
            if (isTv) appState.updateLandscapeDanmakuFontScale(it) else appState.updateDanmakuFontScale(it)
          }
        }
        SettingOptionRow("弹幕透明度", "百分比越低，画面遮挡越少") {
          Choices(listOf(0.3f, 0.5f, 0.75f, 1f), appState.danmakuOpacity, { "${(it * 100).toInt()}%" }, appState::updateDanmakuOpacity)
        }
        SettingOptionRow("显示区域", "从画面顶部开始显示") {
          Choices(listOf(0.25f, 0.5f, 0.75f, 1f), appState.danmakuAreaFraction, { "${(it * 100).toInt()}%" }, appState::updateDanmakuAreaFraction)
        }
        SettingOptionRow("屏蔽词", "每行一个词，最多 40 个，每个最多 40 字，已保存 ${appState.danmuBlockKeywords.size} 个") {
          var draft by remember { mutableStateOf(appState.danmuBlockKeywords.joinToString("\n")) }
          androidx.compose.material3.OutlinedTextField(draft, { draft = it }, modifier = Modifier.fillMaxWidth(), maxLines = 4,
            placeholder = { Text("输入要屏蔽的关键词") })
          CategoryPill("保存屏蔽词", false, {
            appState.setDanmuBlockKeywords(draft.lines())
            draft = appState.danmuBlockKeywords.joinToString("\n")
          })
        }
      }
      3 -> SettingsSectionCard(pages[3], Icons.Default.Tune) {
        SettingOptionRow("性能模式", "自动模式会在32 位盒子和低刷新率电视上简化卡片焦点。流畅优先还会减少头像和同屏弹幕，画质优先保留完整效果。视频清晰度请在播放时单独选择") {
          Choices(cattv.state.PerformanceMode.entries, prefs.performance, { it.label }) {
            appState.updatePreferences(prefs.copy(performance = it))
          }
        }
        ToggleSetting("界面动画", "控制页面过渡和遥控器焦点动效", prefs.animations) {
          appState.updatePreferences(prefs.copy(animations = it))
        }
        ToggleSetting("最近观看", "仅在本机保存最近 20 个直播间，关闭后清除记录", prefs.rememberViewing) {
          if (!it && appState.recentlyWatched.isNotEmpty()) {
            disableHistory = true
            confirmClear = true
          } else appState.updatePreferences(prefs.copy(rememberViewing = it))
        }
        SettingOptionRow("本机数据", clearResult.ifBlank { "清理图片不会影响关注、收藏或登录状态" }) {
          FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CategoryPill("清理图片缓存", false, {
              if (clearResult != "正在清理…") scope.launch {
                clearResult = "正在清理…"
                clearResult = if (clearImages()) "已清理图片缓存" else "清理失败，请重试"
              }
            })
            CategoryPill("清空观看记录", false, {
              disableHistory = false
              confirmClear = true
            })
          }
        }
      }
      else -> {
        UpdateSectionCard(updateSession, primaryFocusRequester)
        SettingsSectionCard(
          title = "关于 CatTV 与本机兼容信息",
          icon = Icons.Default.Info,
        ) {
          Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
              text = "版本：v${updateSession.currentVersionName}    包名：${updateSession.packageId}",
              style = MaterialTheme.typography.bodyMedium,
              color = p.textPrimary,
            )
            Text(
              text = "设备：${mediaSummary.deviceModel} · ${mediaSummary.androidVersion} · ${mediaSummary.socFamilyLabel}",
              style = MaterialTheme.typography.bodySmall,
              color = p.textSecondary,
            )
            Text(
              text = "显示能力：${mediaSummary.displayHdrLabel}    硬件解码：${mediaSummary.decodersLabel}",
              style = MaterialTheme.typography.bodySmall,
              color = p.textSecondary,
            )
            Text(
              text = "项目仓库：github.com/$GITHUB_REPO · 每次启动自动检查 GitHub Release 更新",
              style = MaterialTheme.typography.bodySmall,
              color = p.textTertiary,
            )
          }
        }
      }
    }
  }
  if (isTv) {
    Row(modifier.fillMaxSize().padding(horizontal = 30.dp, vertical = 24.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
      Column(Modifier.width(200.dp).verticalScroll(rememberScrollState()).onFocusChanged { navFocused = it.hasFocus },
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ScreenHeader(title = "设置", brandColor = p.accent)
        pages.forEachIndexed { i, title ->
          CategoryPill(title, active == i, { active = i }, modifier = Modifier.fillMaxWidth()
            .then(if (i == active) Modifier.focusRequester(nav) else Modifier)
            .onFocusChanged { if (it.isFocused) active = i })
        }
      }
      androidx.compose.runtime.key(active) {
        // Keep horizontal navigation inside an option row. At its left edge return
        // to this page, even if another category is physically closer to the row.
        Column(
          Modifier.weight(1f)
            .focusProperties {
              exit = { direction -> if (direction == FocusDirection.Left) nav else FocusRequester.Default }
            }
            .focusGroup()
            .verticalScroll(rememberScrollState()).padding(6.dp),
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          panel(active)
        }
      }
    }
  } else {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
      pages.indices.forEach { panel(it) }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choices(values: List<T>, selected: T, label: (T) -> String, select: (T) -> Unit) {
  FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    for (value in values) CategoryPill(label(value), selected == value, { select(value) })
  }
}

@Composable
private fun ToggleSetting(title: String, detail: String, selected: Boolean, onChange: (Boolean) -> Unit) {
  SettingOptionRow(title, detail) { Choices(listOf(true, false), selected, { if (it) "开启" else "关闭" }, onChange) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UpdateSectionCard(
  updateSession: AppUpdateSession,
  primaryFocusRequester: FocusRequester,
) {
  val p = MaterialTheme.catTv
  androidx.compose.runtime.DisposableEffect(updateSession) {
    onDispose { updateSession.cancelPendingInstall() }
  }
  val state = updateSession.state
  val release: AppReleaseInfo? = updateSession.availableRelease

  val badgeText: String
  val badgeBg: Color
  val badgeFg: Color
  when (state) {
    is AppUpdateState.Checking -> {
      badgeText = "正在检查…"
      badgeBg = p.surfaceMuted
      badgeFg = p.textSecondary
    }
    is AppUpdateState.UpToDate -> {
      badgeText = "已是最新"
      badgeBg = p.accentSoft
      badgeFg = p.accent
    }
    is AppUpdateState.UpdateAvailable -> {
      badgeText = "发现新版本 ${state.release.tagName}"
      badgeBg = p.live
      badgeFg = Color.White
    }
    is AppUpdateState.Downloading -> {
      val pct = if (state.fraction >= 0f) "${(state.fraction * 100f).toInt()}%" else ""
      badgeText = "正在下载 $pct".trim()
      badgeBg = p.accentSoft
      badgeFg = p.accent
    }
    is AppUpdateState.ReadyToInstall -> {
      badgeText = "安装包已就绪"
      badgeBg = p.accentSoft
      badgeFg = p.accent
    }
    is AppUpdateState.Error -> {
      badgeText = if (state.release != null) "下载失败" else "检查失败"
      badgeBg = p.live.copy(alpha = 0.2f)
      badgeFg = p.live
    }
    AppUpdateState.Idle -> {
      badgeText = "当前 v${updateSession.currentVersionName}"
      badgeBg = p.surfaceMuted
      badgeFg = p.textSecondary
    }
  }

  SettingsSectionCard(
    title = "应用更新",
    icon = Icons.Default.SystemUpdate,
    trailing = {
      Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (state !is AppUpdateState.Idle) {
          Text(
            text = "当前 v${updateSession.currentVersionName}",
            style = MaterialTheme.typography.labelMedium,
            color = p.textTertiary,
          )
        }
        Box(
          modifier = Modifier
            .background(badgeBg, CircleShape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
          Text(
            text = badgeText,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = badgeFg,
          )
        }
      }
    },
  ) {
    if (release != null) {
      val dateText = formatReleaseDate(release.publishedAt)
      val meta = buildList {
        add(release.title)
        add(formatBytesHuman(release.apkSizeBytes))
        if (dateText.isNotBlank()) add(dateText)
      }.joinToString(" · ")
      Text(
        text = meta,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        color = p.textPrimary,
      )
    } else {
      val statusLine = when (state) {
        is AppUpdateState.Checking -> "正在连接 GitHub Releases 检查最新版本…"
        is AppUpdateState.UpToDate -> {
          val tagSuffix = state.latestTag?.let { "（线上最新 $it）" } ?: ""
          "当前已是最新版本 v${state.currentVersion}$tagSuffix。自动检查结果缓存 6 小时。"
        }
        is AppUpdateState.Error -> state.message
        else -> "启动时自动检查更新，结果缓存 6 小时。手动检查可立即刷新。"
      }
      Text(
        text = statusLine,
        style = MaterialTheme.typography.bodyMedium,
        color = if (state is AppUpdateState.Error) p.live else p.textSecondary,
      )
    }

    if (state is AppUpdateState.Downloading) {
      val fraction = state.fraction.coerceAtLeast(0.02f)
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .height(7.dp)
            .background(p.surfaceMuted, CircleShape),
        ) {
          Box(
            modifier = Modifier
              .fillMaxWidth(fraction)
              .fillMaxHeight()
              .background(p.accent, CircleShape),
          )
        }
        val progressDetail = if (state.totalBytes > 0L) {
          val pct = (state.fraction * 100f).toInt().coerceIn(0, 100)
          "已下载 ${formatBytesHuman(state.downloadedBytes)} / ${formatBytesHuman(state.totalBytes)}（$pct%）"
        } else {
          "已下载 ${formatBytesHuman(state.downloadedBytes)}…"
        }
        Text(
          text = progressDetail,
          style = MaterialTheme.typography.labelMedium,
          color = p.accent,
        )
      }
    }

    if (state is AppUpdateState.ReadyToInstall && !state.message.isNullOrBlank()) {
      Text(
        text = state.message,
        style = MaterialTheme.typography.bodySmall,
        color = if (state.needsInstallPermission) p.accent else p.textSecondary,
      )
    }

    if (state is AppUpdateState.Error && release != null) {
      Text(
        text = state.message,
        style = MaterialTheme.typography.bodySmall,
        color = p.live,
      )
    }

    val isTv = LocalIsTv
    val primaryLabel: String
    val primaryIcon: ImageVector
    val primaryOnClick: () -> Unit
    val showRecheckAction: Boolean
    when (state) {
      is AppUpdateState.UpdateAvailable -> {
        primaryLabel = "立即下载更新 (${state.release.tagName})"
        primaryIcon = Icons.Default.Download
        primaryOnClick = { updateSession.startDownload(state.release) }
        showRecheckAction = true
      }
      is AppUpdateState.Downloading -> {
        primaryLabel = "取消下载"
        primaryIcon = Icons.Default.Close
        primaryOnClick = { updateSession.cancelDownload() }
        showRecheckAction = false
      }
      is AppUpdateState.ReadyToInstall -> {
        primaryLabel = if (state.needsInstallPermission) "检查权限并安装" else "立即安装 (${state.release.tagName})"
        primaryIcon = Icons.Default.CheckCircle
        primaryOnClick = { updateSession.installReady() }
        showRecheckAction = true
      }
      is AppUpdateState.Error -> {
        if (state.release != null) {
          primaryLabel = "重试下载"
          primaryIcon = Icons.Default.Download
          primaryOnClick = { updateSession.startDownload(state.release) }
          showRecheckAction = true
        } else {
          primaryLabel = "重新检查更新"
          primaryIcon = Icons.Default.Refresh
          primaryOnClick = { updateSession.checkForUpdate(manual = true) }
          showRecheckAction = false
        }
      }
      AppUpdateState.Checking -> {
        primaryLabel = "正在检查更新…"
        primaryIcon = Icons.Default.Refresh
        primaryOnClick = {}
        showRecheckAction = false
      }
      AppUpdateState.Idle, is AppUpdateState.UpToDate -> {
        primaryLabel = "检查更新"
        primaryIcon = Icons.Default.Refresh
        primaryOnClick = { updateSession.checkForUpdate(manual = true) }
        showRecheckAction = false
      }
    }

    var secondaryFocused by remember { mutableStateOf(false) }
    var actionsHadFocus by remember { mutableStateOf(false) }

    LaunchedEffect(isTv, showRecheckAction) {
      if (isTv && !showRecheckAction && secondaryFocused) {
        secondaryFocused = false
        withFrameNanos { }
        runCatching { primaryFocusRequester.requestFocus() }
      }
    }

    LaunchedEffect(isTv, state::class) {
      if (isTv && actionsHadFocus) {
        withFrameNanos { }
        if (!actionsHadFocus) {
          runCatching { primaryFocusRequester.requestFocus() }
        }
      }
    }

    // Single stable primary CategoryPill callsite preserves TV focus across all AppUpdateState transitions.
    FlowRow(
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
      modifier = Modifier.onFocusChanged { actionsHadFocus = it.hasFocus },
    ) {
      CategoryPill(
        label = primaryLabel,
        selected = true,
        leadingIcon = primaryIcon,
        onClick = primaryOnClick,
        modifier = Modifier.focusRequester(primaryFocusRequester),
      )
      if (showRecheckAction) {
        CategoryPill(
          label = "重新检查",
          selected = false,
          leadingIcon = Icons.Default.Refresh,
          onClick = {
            if (isTv) runCatching { primaryFocusRequester.requestFocus() }
            updateSession.checkForUpdate(manual = true)
          },
          modifier = Modifier.onFocusChanged { secondaryFocused = it.isFocused || it.hasFocus },
        )
      }
    }
    updateSession.lastCheckLabel?.let {
      Text("上次成功检查  $it", style = MaterialTheme.typography.bodySmall, color = p.textSecondary)
    }
    if (release != null) {
      val notes = remember(release.notes) { cleanReleaseNotesForDisplay(release.notes) }
      val pages = remember(notes, isTv) {
        if (isTv) notes.lines().flatMap { it.chunked(60) }.chunked(4).map { it.joinToString("\n") }
        else listOf(notes)
      }
      var page by remember(notes, isTv) { mutableStateOf(0) }
      var expanded by remember(notes) { mutableStateOf(false) }
      if (pages.size > 1) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          CategoryPill("上一页", false, { page = (page + pages.lastIndex) % pages.size })
          CategoryPill("更新说明 ${page + 1}/${pages.size} · 下一页", false, { page = (page + 1) % pages.size })
        }
      } else if (!isTv) {
        CategoryPill(if (expanded) "收起更新说明" else "展开完整更新说明", false, { expanded = !expanded })
      }
      Text(
        text = pages[page],
        maxLines = if (isTv || expanded) Int.MAX_VALUE else 5,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        style = MaterialTheme.typography.bodySmall, color = p.textSecondary,
        modifier = Modifier.fillMaxWidth().background(p.surfaceMuted, RoundedCornerShape(12.dp)).padding(12.dp),
      )
    }
  }
}

@Composable
private fun SettingsSectionCard(
  title: String,
  icon: ImageVector,
  trailing: (@Composable () -> Unit)? = null,
  content: @Composable () -> Unit,
) {
  val p = MaterialTheme.catTv
  val shape = RoundedCornerShape(18.dp)
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .background(p.surface, shape)
      .border(BorderStroke(1.dp, p.hairline), shape)
      .padding(horizontal = 20.dp, vertical = 18.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = p.accent,
          modifier = Modifier.size(20.dp),
        )
        Text(
          text = title,
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
          color = p.textPrimary,
        )
      }
      if (trailing != null) {
        trailing()
      }
    }
    content()
  }
}

@Composable
private fun SettingOptionRow(
  title: String,
  subtitle: String,
  content: @Composable () -> Unit,
) {
  val p = MaterialTheme.catTv
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        color = p.textPrimary,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = p.textTertiary,
      )
    }
    content()
  }
}
