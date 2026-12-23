package cattv.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cattv.state.AppState
import cattv.sync.LAN_SYNC_DEFAULT_TOKEN
import cattv.sync.LanSyncClient
import cattv.sync.LanSyncDiscoveredPeer
import cattv.sync.LanSyncManifest
import cattv.sync.LanSyncServerInfo
import cattv.sync.applyIncrementalLanSyncImport
import cattv.sync.buildMobileLanSyncPayload
import cattv.sync.normalizeImportTarget
import cattv.sync.rememberLanSyncController
import cattv.theme.catTv
import cattv.ui.components.CategoryPill
import cattv.ui.components.QrCodeImage
import cattv.ui.components.ScreenHeader
import cattv.ui.components.tvFocusRing
import cattv.ui.system.LocalDeviceProfile
import cattv.ui.system.rememberQrCodeScanLauncher
import cattv.util.suspendRunCatching
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class PendingSyncConfirmation(
  val peerLabel: String,
  val baseUrl: String,
  val token: String,
  val manifest: LanSyncManifest,
)

@Composable
fun SyncScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
) {
  val deviceProfile = LocalDeviceProfile.current
  val isTv = deviceProfile.isTv
  val canScanQr = deviceProfile.hasCamera && !isTv
  val p = MaterialTheme.catTv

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

  var showManual by remember { mutableStateOf(false) }
  var manualTarget by remember { mutableStateOf("") }
  var manualPin by remember { mutableStateOf("") }
  var importBusy by remember { mutableStateOf(false) }
  var importError by remember { mutableStateOf<String?>(null) }
  var importResult by remember { mutableStateOf<String?>(null) }

  var pinPromptPeer by remember { mutableStateOf<LanSyncDiscoveredPeer?>(null) }
  var pinPromptInput by remember { mutableStateOf("") }
  var pinPromptError by remember { mutableStateOf<String?>(null) }

  var pendingConfirm by remember { mutableStateOf<PendingSyncConfirmation?>(null) }

  fun previewImport(target: String, tokenInput: String, peerLabel: String? = null) {
    if (importBusy) return
    importBusy = true
    importError = null
    importResult = null
    pinPromptError = null
    scope.launch {
      try {
        suspendRunCatching {
          val (baseUrl, token) = normalizeImportTarget(target, tokenInput.ifBlank { LAN_SYNC_DEFAULT_TOKEN })
          val manifest = LanSyncClient.fetchManifest(baseUrl, token)
          PendingSyncConfirmation(
            peerLabel = peerLabel ?: baseUrl.removePrefix("http://").removePrefix("https://"),
            baseUrl = baseUrl,
            token = token,
            manifest = manifest,
          )
        }.onSuccess { confirm ->
          pinPromptPeer = null
          pendingConfirm = confirm
        }.onFailure { err ->
          val msg = err.message ?: err.toString()
          if (pinPromptPeer != null) {
            pinPromptError = msg
          } else {
            importError = msg
          }
        }
      } finally {
        importBusy = false
      }
    }
  }

  fun confirmImport(confirm: PendingSyncConfirmation) {
    if (importBusy) return
    importBusy = true
    importError = null
    importResult = null
    scope.launch {
      try {
        suspendRunCatching {
          val payload = LanSyncClient.fetchPayload(confirm.baseUrl, confirm.token)
          val result = applyIncrementalLanSyncImport(appState, payload)
          "导入成功：新增关注 ${result.addedFollowedStreamers}，新增收藏分区 ${result.addedSubscribedPartitions}，新增屏蔽词 ${result.addedDanmuBlockKeywords}" +
            (if (result.skippedPartitions > 0) "（${result.skippedPartitions} 个分区未匹配已跳过）" else "")
        }.onSuccess {
          pendingConfirm = null
          importResult = it
        }.onFailure {
          pendingConfirm = null
          importError = it.message ?: it.toString()
        }
      } finally {
        importBusy = false
      }
    }
  }

  val launchQrScan = rememberQrCodeScanLauncher { text ->
    val scanned = text?.trim().orEmpty()
    if (scanned.isBlank()) return@rememberQrCodeScanLauncher
    manualTarget = scanned
    previewImport(target = scanned, tokenInput = manualPin)
  }

  LaunchedEffect(Unit) {
    serverInfo = suspendRunCatching { controller.serverStatus() }.getOrNull()
  }

  LaunchedEffect(isTv) {
    if (!isTv) return@LaunchedEffect
    withFrameNanos { }
    delay(45)
    runCatching { primaryActionFocusRequester.requestFocus() }
  }

  val activePinPeer = pinPromptPeer
  if (activePinPeer != null) {
    val pinFieldFocus = remember { FocusRequester() }
    LaunchedEffect(activePinPeer) {
      withFrameNanos { }
      delay(40)
      runCatching { pinFieldFocus.requestFocus() }
    }
    Dialog(onDismissRequest = { if (!importBusy) pinPromptPeer = null }) {
      Surface(
        modifier = Modifier
          .widthIn(max = 420.dp)
          .fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.hairline),
      ) {
        Column(
          modifier = Modifier.padding(20.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(
            text = "输入 6 位配对码",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = p.textPrimary,
          )
          Text(
            text = "目标设备：${activePinPeer.name}（${activePinPeer.host}:${activePinPeer.port}）",
            style = MaterialTheme.typography.bodySmall,
            color = p.textSecondary,
          )
          OutlinedTextField(
            value = pinPromptInput,
            onValueChange = {
              pinPromptInput = it.trim().take(16)
              pinPromptError = null
            },
            modifier = Modifier
              .fillMaxWidth()
              .focusRequester(pinFieldFocus)
              .tvFocusRing(RoundedCornerShape(12.dp), focusedScale = 1.0f, matchChildFocus = true),
            shape = RoundedCornerShape(12.dp),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            label = { Text("共享端屏幕上显示的 6 位配对码") },
          )
          if (pinPromptError != null) {
            Text(pinPromptError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
          }
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CategoryPill(
              label = if (importBusy) "验证中…" else "连接并预览",
              selected = true,
              onClick = {
                if (pinPromptInput.isBlank()) {
                  pinPromptError = "请输入共享端显示的 6 位配对码"
                  return@CategoryPill
                }
                previewImport(
                  target = activePinPeer.baseUrl,
                  tokenInput = pinPromptInput,
                  peerLabel = activePinPeer.name,
                )
              },
            )
            CategoryPill(
              label = "取消",
              selected = false,
              onClick = { if (!importBusy) pinPromptPeer = null },
            )
          }
        }
      }
    }
  }

  val activeConfirm = pendingConfirm
  if (activeConfirm != null) {
    val confirmBtnFocus = remember { FocusRequester() }
    LaunchedEffect(activeConfirm) {
      withFrameNanos { }
      delay(40)
      runCatching { confirmBtnFocus.requestFocus() }
    }
    Dialog(onDismissRequest = { if (!importBusy) pendingConfirm = null }) {
      Surface(
        modifier = Modifier
          .widthIn(max = 440.dp)
          .fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = p.surface,
        border = BorderStroke(1.dp, p.hairline),
      ) {
        Column(
          modifier = Modifier.padding(20.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          Text(
            text = "确认增量导入数据",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = p.textPrimary,
          )
          val summary = activeConfirm.manifest.summary
          val sourceLabel = activeConfirm.manifest.source.client
          Text(
            text = "来源：${activeConfirm.peerLabel}（$sourceLabel）\n" +
              "包含关注主播：${summary.followedStreamers} 位\n" +
              "包含自定义分区：${summary.customCategories} 个\n" +
              "说明：本次导入为增量合并，不会覆盖或删除本机已有关注。",
            style = MaterialTheme.typography.bodySmall,
            color = p.textSecondary,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CategoryPill(
              label = if (importBusy) "正在导入…" else "确认导入",
              selected = true,
              onClick = { confirmImport(activeConfirm) },
              modifier = Modifier.focusRequester(confirmBtnFocus),
            )
            CategoryPill(
              label = "取消",
              selected = false,
              onClick = { if (!importBusy) pendingConfirm = null },
            )
          }
        }
      }
    }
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
        brandColor = p.accent,
      )
    }
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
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

    if (tabIndex == 0) {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape,
        color = p.surface,
        border = BorderStroke(1.dp, p.hairline),
      ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Text("一键导出（局域网共享）", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = p.textPrimary)
          Text(
            "开启后，手机、电视或桌面端可通过同一局域网扫码或输入 6 位配对码增量合并关注列表、收藏分区与弹幕屏蔽词。",
            style = MaterialTheme.typography.bodySmall,
            color = p.textSecondary,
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
                  "6 位配对码：${info.token}    端口：${info.port}",
                  style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                  color = p.accent,
                )
                Text(
                  "本机局域网 IP：${if (ips.isEmpty()) "未获取到" else ips.joinToString(" / ")}",
                  style = MaterialTheme.typography.bodyMedium,
                  color = p.textPrimary,
                )
                Text(
                  "配对码不会在网络中广播；闲置 10 分钟、满 15 分钟或连续输错 5 次后自动关闭共享。",
                  style = MaterialTheme.typography.bodySmall,
                  color = p.textTertiary,
                )
              }
            }
          } else {
            Text(
              "当前状态：未开启局域网共享",
              style = MaterialTheme.typography.bodySmall,
              color = p.textSecondary,
            )
          }

          if (exportError != null) {
            Text(exportError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
          }

          // Single stable CategoryPill callsite preserves TV D-pad focus across Start <-> Stop state changes.
          Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val isSharing = serverInfo != null
            CategoryPill(
              label = when {
                exportBusy -> if (isSharing) "正在停止…" else "正在启动…"
                isSharing -> "停止共享"
                else -> "开始局域网共享"
              },
              selected = true,
              onClick = {
                if (exportBusy) return@CategoryPill
                exportBusy = true
                exportError = null
                scope.launch {
                  try {
                    if (isSharing) {
                      suspendRunCatching { controller.stopServer() }
                        .onFailure { exportError = it.message ?: it.toString() }
                      serverInfo = suspendRunCatching { controller.serverStatus() }.getOrNull()
                    } else {
                      suspendRunCatching {
                        val payload = buildMobileLanSyncPayload(appState)
                        serverInfo = controller.startServer(payload)
                      }.onFailure { exportError = it.message ?: it.toString() }
                    }
                  } finally {
                    exportBusy = false
                  }
                }
              },
              modifier = Modifier.focusRequester(primaryActionFocusRequester),
            )

            CategoryPill(
              label = "刷新状态",
              selected = false,
              onClick = {
                exportError = null
                scope.launch { serverInfo = suspendRunCatching { controller.serverStatus() }.getOrNull() }
              },
            )
          }
        }
      }
    } else {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape,
        color = p.surface,
        border = BorderStroke(1.dp, p.hairline),
      ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          if (canScanQr) {
            CategoryPill("扫码导入", true, { if (!importBusy) launchQrScan() })
          }
          Text("局域网设备发现", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = p.textPrimary)
          Text(
            "在手机或桌面端开启「导出共享」后，点击下方「搜索局域网设备」并核对 6 位配对码即可同步。",
            style = MaterialTheme.typography.bodySmall,
            color = p.textSecondary,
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
                  try {
                    suspendRunCatching { peers = controller.discoverPeers() }
                      .onFailure { discoverError = it.message ?: it.toString() }
                  } finally {
                    discoverBusy = false
                  }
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
              color = p.textTertiary,
            )
          } else {
            peers.forEach { peer ->
              Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = p.surfaceMuted,
                border = BorderStroke(1.dp, p.hairline),
              ) {
                Row(
                  modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(peer.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = p.textPrimary)
                    Text(
                      "${peer.host}:${peer.port}",
                      style = MaterialTheme.typography.bodySmall,
                      color = p.textSecondary,
                    )
                  }
                  Spacer(modifier = Modifier.width(12.dp))
                  CategoryPill(
                    label = if (importBusy) "连接中…" else if (peer.token != null) "预览导入" else "输入配对码",
                    selected = true,
                    onClick = {
                      if (peer.token != null) {
                        previewImport(target = peer.baseUrl, tokenInput = peer.token, peerLabel = peer.name)
                      } else {
                        pinPromptInput = ""
                        pinPromptError = null
                        pinPromptPeer = peer
                      }
                    },
                  )
                }
              }
            }
          }
        }
      }

      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape,
        color = p.surface,
        border = BorderStroke(1.dp, p.hairline),
      ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          CategoryPill(if (showManual) "收起手动导入" else "手动输入 IP 或完整地址", showManual, {
            showManual = !showManual
          })
          if (showManual) {
            OutlinedTextField(
              value = manualTarget,
              onValueChange = { manualTarget = it },
              modifier = Modifier
                .fillMaxWidth()
                .tvFocusRing(RoundedCornerShape(12.dp), focusedScale = 1.0f, matchChildFocus = true),
              shape = RoundedCornerShape(12.dp),
              singleLine = true,
              label = { Text("共享端局域网 IP 或完整地址（如 192.168.1.8:38999）") },
            )

            OutlinedTextField(
              value = manualPin,
              onValueChange = { manualPin = it.trim().take(16) },
              modifier = Modifier
                .fillMaxWidth()
                .tvFocusRing(RoundedCornerShape(12.dp), focusedScale = 1.0f, matchChildFocus = true),
              shape = RoundedCornerShape(12.dp),
              singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
              label = { Text("6 位配对码（若上方地址已含 token 参数可留空）") },
            )

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
              CategoryPill(
                label = if (importBusy) "正在连接…" else "预览并导入",
                selected = manualTarget.trim().isNotEmpty(),
                onClick = {
                  if (manualTarget.trim().isNotEmpty() && !importBusy) {
                    previewImport(target = manualTarget, tokenInput = manualPin)
                  }
                },
              )
            }
          }
          if (importError != null) {
            Text(importError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
          }
          if (importResult != null) {
            Text(importResult!!, color = p.accent, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
          }
        }
      }
    }
  }
}
