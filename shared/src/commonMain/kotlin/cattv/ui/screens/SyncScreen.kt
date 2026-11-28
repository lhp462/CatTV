package cattv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cattv.state.AppState
import cattv.sync.LAN_SYNC_DEFAULT_TOKEN
import cattv.sync.LanSyncClient
import cattv.sync.LanSyncDiscoveredPeer
import cattv.sync.LanSyncServerInfo
import cattv.sync.applyIncrementalLanSyncImport
import cattv.sync.buildMobileLanSyncPayload
import cattv.sync.normalizeImportTarget
import cattv.sync.rememberLanSyncController
import cattv.ui.components.CategoryPill
import cattv.ui.components.QrCodeImage
import cattv.ui.components.ScreenHeader
import cattv.ui.components.tvFocusRing
import cattv.ui.system.LocalDeviceProfile
import cattv.ui.system.UiFormFactorMode
import cattv.ui.system.rememberQrCodeScanLauncher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SyncScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
) {
  val deviceProfile = LocalDeviceProfile.current
  val isTv = deviceProfile.isTv
  val canScanQr = deviceProfile.hasCamera && !isTv

  val controller = rememberLanSyncController()
  val scope = rememberCoroutineScope()
  val cardShape = RoundedCornerShape(18.dp)
  val primaryActionFocusRequester = remember { FocusRequester() }

  var tabIndex by remember { mutableIntStateOf(if (isTv) 1 else 0) }

  var serverInfo by remember { mutableStateOf<LanSyncServerInfo?>(null) }
  var exportBusy by remember { mutableStateOf(false) }
  var exportError by remember { mutableStateOf<String?>(null) }

  var peers by remember { mutableStateOf<List<LanSyncDiscoveredPeer>>(emptyList()) }
  var discoverBusy by remember { mutableStateOf(false) }
  var discoverError by remember { mutableStateOf<String?>(null) }

  var manualTarget by remember { mutableStateOf("") }
  var importBusy by remember { mutableStateOf(false) }
  var importError by remember { mutableStateOf<String?>(null) }
  var importResult by remember { mutableStateOf<String?>(null) }

  fun startImport(target: String, tokenInput: String) {
    if (importBusy) return
    importBusy = true
    importError = null
    importResult = null
    scope.launch {
      runCatching {
        val (baseUrl, token) = normalizeImportTarget(target, tokenInput.ifBlank { LAN_SYNC_DEFAULT_TOKEN })
        val payload = LanSyncClient.fetchPayload(baseUrl, token)
        val result = applyIncrementalLanSyncImport(appState, payload)
        "导入成功：新增关注 ${result.addedFollowedStreamers}，新增订阅分区 ${result.addedSubscribedPartitions}，新增屏蔽词 ${result.addedDanmuBlockKeywords}" +
          (if (result.skippedPartitions > 0) "（${result.skippedPartitions} 个分区未匹配已跳过）" else "")
      }.onSuccess { importResult = it }
        .onFailure { importError = it.message ?: it.toString() }
      importBusy = false
    }
  }

  val launchQrScan = rememberQrCodeScanLauncher { text ->
    val scanned = text?.trim().orEmpty()
    if (scanned.isBlank()) return@rememberQrCodeScanLauncher
    manualTarget = scanned
    startImport(target = scanned, tokenInput = LAN_SYNC_DEFAULT_TOKEN)
  }

  LaunchedEffect(Unit) {
    serverInfo = runCatching { controller.serverStatus() }.getOrNull()
  }

  // On TV, move focus cleanly to the primary action button when opening SyncScreen (avoiding bottom-left rail -> bottom empty jump).
  LaunchedEffect(isTv) {
    if (!isTv) return@LaunchedEffect
    withFrameNanos { }
    delay(45)
    runCatching { primaryActionFocusRequester.requestFocus() }
  }

  val modeLabel = when (appState.uiFormFactorMode) {
    UiFormFactorMode.Auto -> "界面模式：自动识别 (${if (isTv) "TV大屏" else "触控"})"
    UiFormFactorMode.Tv -> "界面模式：强制 TV 大屏"
    UiFormFactorMode.Mobile -> "界面模式：强制手机触控"
  }

  Column(
    modifier = modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(
        horizontal = if (isTv) 30.dp else 14.dp,
        vertical = if (isTv) 26.dp else 12.dp,
      ),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    if (isTv) {
      ScreenHeader(
        title = "多端同步",
        subtitle = "在手机 / 电脑 / 电视之间同步关注列表、收藏分区与弹幕屏蔽词",
        brandColor = MaterialTheme.colorScheme.primary,
      )
    }
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CategoryPill(
          label = "从其他设备导入",
          selected = tabIndex == 1,
          onClick = { tabIndex = 1 },
        )
        CategoryPill(
          label = "导出共享本机数据",
          selected = tabIndex == 0,
          onClick = { tabIndex = 0 },
        )
      }

      CategoryPill(
        label = modeLabel,
        selected = false,
        onClick = { appState.cycleUiFormFactorMode() },
      )
    }

    if (tabIndex == 0) {
      ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape,
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text("一键导出（局域网共享）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
          Text(
            "开启后，手机、电视或桌面端可通过同一局域网扫描或扫码导入关注列表、收藏分区与弹幕屏蔽词（增量合并）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
          )

          if (serverInfo != null) {
            val info = serverInfo!!
            val ips = info.hosts.filter { it != "127.0.0.1" && it != "localhost" }
            val primaryIp = ips.firstOrNull()
            val qrPayload = primaryIp?.let { "http://$it:${info.port}?token=${info.token}" }

            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(18.dp),
              verticalAlignment = Alignment.CenterVertically,
            ) {
              if (qrPayload != null) {
                Box(
                  modifier = Modifier
                    .size(136.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .padding(8.dp),
                  contentAlignment = Alignment.Center,
                ) {
                  QrCodeImage(data = qrPayload, modifier = Modifier.size(120.dp))
                }
              }
              Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                  "端口：${info.port}    Token：${info.token}",
                  style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                  color = MaterialTheme.colorScheme.primary,
                )
                Text(
                  "本机局域网 IP：${if (ips.isEmpty()) "未获取到" else ips.joinToString(" / ")}",
                  style = MaterialTheme.typography.bodyMedium,
                )
                if (qrPayload != null) {
                  Text(
                    "手机端 CatTV 可直接使用「扫码导入」扫描左侧二维码",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                  )
                }
              }
            }
          } else {
            Text(
              "当前状态：未开启局域网共享",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
          }

          if (exportError != null) {
            Text(exportError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
          }

          Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (serverInfo == null) {
              CategoryPill(
                label = if (exportBusy) "正在启动…" else "开始局域网共享",
                selected = true,
                onClick = {
                  if (exportBusy) return@CategoryPill
                  exportBusy = true
                  exportError = null
                  scope.launch {
                    runCatching {
                      val payload = buildMobileLanSyncPayload(appState)
                      serverInfo = controller.startServer(payload)
                    }.onFailure { exportError = it.message ?: it.toString() }
                    exportBusy = false
                  }
                },
                modifier = Modifier.focusRequester(primaryActionFocusRequester),
              )
            } else {
              CategoryPill(
                label = "停止共享",
                selected = true,
                onClick = {
                  if (exportBusy) return@CategoryPill
                  exportBusy = true
                  exportError = null
                  scope.launch {
                    runCatching { controller.stopServer() }
                      .onFailure { exportError = it.message ?: it.toString() }
                    serverInfo = runCatching { controller.serverStatus() }.getOrNull()
                    exportBusy = false
                  }
                },
                modifier = Modifier.focusRequester(primaryActionFocusRequester),
              )
            }

            CategoryPill(
              label = "刷新状态",
              selected = false,
              onClick = {
                exportError = null
                scope.launch { serverInfo = runCatching { controller.serverStatus() }.getOrNull() }
              },
            )
          }
        }
      }
    } else {
      ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape,
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text("一键导入（局域网自动发现）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
          Text(
            "在手机或桌面端开启「导出共享」后，点击下方「搜索局域网设备」即可免输入一键同步到电视端。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
          )

          if (discoverError != null) {
            Text(discoverError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
          }

          Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CategoryPill(
              label = if (discoverBusy) "正在扫描局域网…" else "搜索局域网设备",
              selected = true,
              onClick = {
                if (discoverBusy) return@CategoryPill
                discoverBusy = true
                discoverError = null
                scope.launch {
                  runCatching { peers = controller.discoverPeers() }
                    .onFailure { discoverError = it.message ?: it.toString() }
                  discoverBusy = false
                }
              },
              modifier = Modifier.focusRequester(primaryActionFocusRequester),
            )
            if (peers.isNotEmpty()) {
              CategoryPill(
                label = "清空列表",
                selected = false,
                onClick = { peers = emptyList() },
              )
            }
          }

          if (peers.isEmpty()) {
            Text(
              "暂未发现局域网共享端（若路由器隔离了 mDNS 广播，可使用下方手动输入 IP 导入）。",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
          } else {
            peers.forEach { peer ->
              ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
              ) {
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(peer.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    Text(
                      "${peer.host}:${peer.port}",
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    )
                  }
                  Spacer(modifier = Modifier.width(12.dp))
                  CategoryPill(
                    label = if (importBusy) "导入中…" else "一键导入",
                    selected = true,
                    onClick = { startImport(target = peer.baseUrl, tokenInput = peer.token ?: LAN_SYNC_DEFAULT_TOKEN) },
                  )
                }
              }
            }
          }
        }
      }

      ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape,
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text("手动输入地址导入", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

          OutlinedTextField(
            value = manualTarget,
            onValueChange = { manualTarget = it },
            modifier = Modifier
              .fillMaxWidth()
              .tvFocusRing(RoundedCornerShape(12.dp), focusedScale = 1.0f, matchChildFocus = true),
            shape = RoundedCornerShape(12.dp),
            singleLine = true,
            label = { Text("共享端 IP 或完整地址（如 192.168.1.8:8765）") },
          )

          if (importError != null) {
            Text(importError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
          }
          if (importResult != null) {
            Text(importResult!!, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
          }

          Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (canScanQr) {
              CategoryPill(
                label = "扫码导入",
                selected = false,
                onClick = { if (!importBusy) launchQrScan() },
              )
            }
            CategoryPill(
              label = if (importBusy) "正在导入…" else "开始导入",
              selected = manualTarget.trim().isNotEmpty(),
              onClick = {
                if (manualTarget.trim().isNotEmpty() && !importBusy) {
                  startImport(target = manualTarget, tokenInput = LAN_SYNC_DEFAULT_TOKEN)
                }
              },
            )
          }
        }
      }
    }
  }
}
