package cattv.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import cattv.ui.player.VideoSharpenMode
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
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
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

  LaunchedEffect(isTv) {
    if (!isTv) return@LaunchedEffect
    withFrameNanos { }
    delay(45)
    runCatching { primaryFocusRequester.requestFocus() }
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(
        horizontal = if (isTv) 30.dp else 14.dp,
        vertical = if (isTv) 26.dp else 12.dp,
      ),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    if (isTv) {
      ScreenHeader(
        title = "设置",
        subtitle = "应用更新、显示外观与播放偏好",
        brandColor = p.accent,
      )
    }

    UpdateSectionCard(
      updateSession = updateSession,
      primaryFocusRequester = primaryFocusRequester,
    )

    SettingsSectionCard(
      title = "外观与界面",
      icon = Icons.Default.Palette,
    ) {
      SettingOptionRow(
        title = "主题模式",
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

      SettingOptionRow(
        title = "界面布局",
        subtitle = "自动根据设备形态切换 TV 大屏或触控界面",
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
            label = "强制 TV 大屏",
            selected = appState.uiFormFactorMode == UiFormFactorMode.Tv,
            onClick = { appState.updateUiFormFactorMode(UiFormFactorMode.Tv) },
          )
          CategoryPill(
            label = "强制手机触控",
            selected = appState.uiFormFactorMode == UiFormFactorMode.Mobile,
            onClick = { appState.updateUiFormFactorMode(UiFormFactorMode.Mobile) },
          )
        }
      }
    }

    SettingsSectionCard(
      title = "播放偏好",
      icon = Icons.Default.Tune,
    ) {
      SettingOptionRow(
        title = "色彩与渲染模式",
        subtitle = "${appState.videoRenderMode.shortDesc}（当前设备：${mediaSummary.autoRenderStrategyLabel}）",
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

      SettingOptionRow(
        title = "编码优先",
        subtitle = "设备支持硬解时优先拉取 HEVC，同码率画质更高",
      ) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          CategoryPill(
            label = "优先 HEVC",
            selected = appState.preferHevc,
            onClick = { appState.updatePreferHevc(true) },
          )
          CategoryPill(
            label = "兼容 H.264",
            selected = !appState.preferHevc,
            onClick = { appState.updatePreferHevc(false) },
          )
        }
      }

      SettingOptionRow(
        title = "画质增强",
        subtitle = "默认关闭以保障高帧率；开启会增加 GPU 负担",
      ) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          VideoSharpenMode.entries.forEach { mode ->
            CategoryPill(
              label = mode.label,
              selected = appState.videoSharpenMode == mode,
              onClick = { appState.updateVideoSharpenMode(mode) },
            )
          }
        }
      }

      SettingOptionRow(
        title = "硬件隧道播放（实验性）",
        subtitle = "部分电视盒子支持更低抖动输出；如遇黑屏请关闭",
      ) {
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          CategoryPill(
            label = "关闭",
            selected = !appState.tunneledPlayback,
            onClick = { appState.updateTunneledPlayback(false) },
          )
          CategoryPill(
            label = "开启",
            selected = appState.tunneledPlayback,
            onClick = { appState.updateTunneledPlayback(true) },
          )
        }
      }
    }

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

    Spacer(modifier = Modifier.height(12.dp))
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UpdateSectionCard(
  updateSession: AppUpdateSession,
  primaryFocusRequester: FocusRequester,
) {
  val p = MaterialTheme.catTv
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

      val cleanNotes = remember(release.notes) { cleanReleaseNotesForDisplay(release.notes) }
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .background(p.surfaceMuted, RoundedCornerShape(12.dp))
          .padding(horizontal = 14.dp, vertical = 12.dp),
      ) {
        Text(
          text = cleanNotes,
          style = MaterialTheme.typography.bodySmall,
          color = p.textSecondary,
        )
      }
    } else {
      val statusLine = when (state) {
        is AppUpdateState.Checking -> "正在连接 GitHub Releases 检查最新版本…"
        is AppUpdateState.UpToDate -> {
          val tagSuffix = state.latestTag?.let { "（线上最新 $it）" } ?: ""
          "当前已是最新版本 v${state.currentVersion}$tagSuffix。应用每次启动时都会自动检查更新。"
        }
        is AppUpdateState.Error -> state.message
        else -> "每次启动应用时会自动检查 GitHub Release 更新，也可以点击下方按钮立即检查。"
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

    FlowRow(
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      when (state) {
        is AppUpdateState.UpdateAvailable -> {
          CategoryPill(
            label = "立即下载更新 (${state.release.tagName})",
            selected = true,
            leadingIcon = Icons.Default.Download,
            onClick = { updateSession.startDownload(state.release) },
            modifier = Modifier.focusRequester(primaryFocusRequester),
          )
          CategoryPill(
            label = "重新检查",
            selected = false,
            leadingIcon = Icons.Default.Refresh,
            onClick = { updateSession.checkForUpdate(manual = true) },
          )
        }
        is AppUpdateState.Downloading -> {
          CategoryPill(
            label = "取消下载",
            selected = true,
            leadingIcon = Icons.Default.Close,
            onClick = { updateSession.cancelDownload() },
            modifier = Modifier.focusRequester(primaryFocusRequester),
          )
        }
        is AppUpdateState.ReadyToInstall -> {
          CategoryPill(
            label = if (state.needsInstallPermission) "已授权，立即安装" else "立即安装 (${state.release.tagName})",
            selected = true,
            leadingIcon = Icons.Default.CheckCircle,
            onClick = { updateSession.installReady() },
            modifier = Modifier.focusRequester(primaryFocusRequester),
          )
          CategoryPill(
            label = "重新检查",
            selected = false,
            leadingIcon = Icons.Default.Refresh,
            onClick = { updateSession.checkForUpdate(manual = true) },
          )
        }
        is AppUpdateState.Error -> {
          if (state.release != null) {
            CategoryPill(
              label = "重试下载",
              selected = true,
              leadingIcon = Icons.Default.Download,
              onClick = { updateSession.startDownload(state.release) },
              modifier = Modifier.focusRequester(primaryFocusRequester),
            )
            CategoryPill(
              label = "重新检查",
              selected = false,
              leadingIcon = Icons.Default.Refresh,
              onClick = { updateSession.checkForUpdate(manual = true) },
            )
          } else {
            CategoryPill(
              label = "重新检查更新",
              selected = true,
              leadingIcon = Icons.Default.Refresh,
              onClick = { updateSession.checkForUpdate(manual = true) },
              modifier = Modifier.focusRequester(primaryFocusRequester),
            )
          }
        }
        AppUpdateState.Checking -> {
          CategoryPill(
            label = "正在检查更新…",
            selected = true,
            leadingIcon = Icons.Default.Refresh,
            onClick = {},
            modifier = Modifier.focusRequester(primaryFocusRequester),
          )
        }
        AppUpdateState.Idle, is AppUpdateState.UpToDate -> {
          CategoryPill(
            label = "检查更新",
            selected = true,
            leadingIcon = Icons.Default.Refresh,
            onClick = { updateSession.checkForUpdate(manual = true) },
            modifier = Modifier.focusRequester(primaryFocusRequester),
          )
        }
      }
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
