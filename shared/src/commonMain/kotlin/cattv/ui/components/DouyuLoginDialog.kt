package cattv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cattv.repo.DouyuQrCode
import cattv.repo.DouyuQrStatus
import cattv.repo.CatTvRepository
import cattv.ui.system.LocalIsTv
import cattv.util.suspendRunCatching
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun DouyuLoginDialog(
  repo: CatTvRepository,
  onDismissRequest: () -> Unit,
  onLoginSuccess: () -> Unit,
) {
  val isTv = LocalIsTv
  val scope = rememberCoroutineScope()
  var useWebLogin by remember { mutableStateOf(false) }
  var useCookieInput by remember { mutableStateOf(false) }
  var cookieInput by remember { mutableStateOf("") }
  var cookieError by remember { mutableStateOf<String?>(null) }
  var webLoginError by remember { mutableStateOf<String?>(null) }

  var qrCode by remember { mutableStateOf<DouyuQrCode?>(null) }
  var statusText by remember { mutableStateOf("正在生成斗鱼登录二维码…") }
  var expired by remember { mutableStateOf(false) }
  var reloadTrigger by remember { mutableIntStateOf(0) }
  val closeFocusRequester = remember { FocusRequester() }
  val cookieInputFocusRequester = remember { FocusRequester() }
  var dialogHasFocus by remember { mutableStateOf(false) }

  LaunchedEffect(reloadTrigger, useCookieInput, useWebLogin) {
    if (useCookieInput || useWebLogin) return@LaunchedEffect
    qrCode = null
    expired = false
    statusText = "正在生成斗鱼登录二维码…"
    suspendRunCatching { repo.generateDouyuQrCode() }
      .onSuccess { code ->
        qrCode = code
        statusText = "请使用手机斗鱼 App 扫码登录"
      }
      .onFailure { err ->
        expired = true
        statusText = err.message ?: "二维码生成失败，请重试"
      }
  }

  LaunchedEffect(qrCode?.code, useCookieInput, useWebLogin) {
    if (useCookieInput || useWebLogin) return@LaunchedEffect
    val code = qrCode?.code ?: return@LaunchedEffect
    var consecutiveErrors = 0
    while (isActive && !expired) {
      delay(2_000L)
      val poll = suspendRunCatching { repo.pollDouyuQrCode(code) }.getOrNull()
      if (poll == null) {
        consecutiveErrors += 1
        if (consecutiveErrors >= 6) {
          expired = true
          statusText = "网络请求连续失败，请检查网络后刷新二维码"
        } else if (consecutiveErrors >= 3) {
          statusText = "网络连接波动，正在重试查询扫码状态…"
        }
        continue
      }
      consecutiveErrors = 0
      when (poll.status) {
        DouyuQrStatus.Waiting -> {
          statusText = "请使用手机斗鱼 App 扫码登录"
        }
        DouyuQrStatus.Scanned -> {
          statusText = "已扫码，请在斗鱼 App 中点击确认登录"
        }
        DouyuQrStatus.Confirmed -> {
          webLoginError = null
          statusText = "登录成功！"
          onLoginSuccess()
          onDismissRequest()
          return@LaunchedEffect
        }
        DouyuQrStatus.Expired -> {
          expired = true
          statusText = "二维码已过期，请点击刷新"
        }
        DouyuQrStatus.Failed -> {
          expired = true
          statusText = poll.message ?: "登录失败，请刷新或使用 Cookie 登录"
        }
      }
    }
  }

  LaunchedEffect(useCookieInput, useWebLogin) {
    dialogHasFocus = false
  }

  TvDialogFocusEffect(
    key1 = useCookieInput,
    enabled = !useWebLogin,
    primary = if (useCookieInput) cookieInputFocusRequester else closeFocusRequester,
    fallback = if (useCookieInput) closeFocusRequester else null,
    hasFocus = { dialogHasFocus },
  )

  if (useWebLogin) {
    var capturedHeader by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(capturedHeader) {
      val header = capturedHeader ?: return@LaunchedEffect
      val saved = suspendRunCatching {
        repo.mergeDouyuCookie(header)
        repo.isDouyuLoggedIn()
      }.getOrDefault(false)
      if (saved) {
        webLoginError = null
        onLoginSuccess()
        onDismissRequest()
      } else {
        capturedHeader = null
        webLoginError = "未能保存完整登录凭据，请重试或粘贴 Cookie"
        dialogHasFocus = false
        useWebLogin = false
      }
    }
    DouyuWebLoginSheet(
      onDismissRequest = onDismissRequest,
      onCookieCaptured = { capturedHeader = it },
    )
    return
  }

  Dialog(onDismissRequest = onDismissRequest) {
    Surface(
      modifier = Modifier
        .widthIn(max = 440.dp)
        .fillMaxWidth()
        .onFocusChanged { dialogHasFocus = it.hasFocus },
      shape = RoundedCornerShape(24.dp),
      color = MaterialTheme.colorScheme.surface,
      contentColor = MaterialTheme.colorScheme.onSurface,
      border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
      tonalElevation = 8.dp,
      shadowElevation = 18.dp,
    ) {
      Column(
        modifier = Modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Text(
          text = if (useCookieInput) "斗鱼 Cookie 登录" else "斗鱼扫码登录",
          style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
        )
        Text(
          text = "登录后可解除大房间 4M 码率限制，解锁蓝光 8M / 10M 真原画",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
          textAlign = TextAlign.Center,
        )

        if (useCookieInput) {
          OutlinedTextField(
            value = cookieInput,
            onValueChange = {
              cookieInput = it
              cookieError = null
            },
            modifier = Modifier
              .fillMaxWidth()
              .focusRequester(cookieInputFocusRequester)
              .onFocusChanged { if (it.hasFocus) dialogHasFocus = true }
              .tvFocusRing(RoundedCornerShape(12.dp), focusedScale = 1.0f, matchChildFocus = true),
            shape = RoundedCornerShape(12.dp),
            minLines = 3,
            maxLines = 5,
            label = { Text("粘贴包含 acf_auth / acf_uid / dy_did 的 Cookie") },
          )
          if (cookieError != null) {
            Text(
              text = cookieError!!,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
              textAlign = TextAlign.Center,
            )
          }
          Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            CategoryPill(
              label = "保存登录",
              selected = true,
              onClick = {
                val raw = cookieInput
                  .replace(Regex("[\\r\\n\\u0000-\\u001F]"), " ")
                  .trim()
                if (!raw.contains("=")) {
                  cookieError = "Cookie 格式无效，请粘贴完整请求头 Cookie"
                  return@CategoryPill
                }
                scope.launch {
                  val saved = suspendRunCatching {
                    repo.mergeDouyuCookie(raw)
                    repo.isDouyuLoggedIn()
                  }.getOrElse { err ->
                    cookieError = "保存 Cookie 失败：${err.message ?: "请重试"}"
                    return@launch
                  }
                  if (!saved) {
                    cookieError = "Cookie 缺少必要登录字段（需包含 acf_auth 及 acf_uid/acf_ltkid）"
                    return@launch
                  }
                  onLoginSuccess()
                  onDismissRequest()
                }
              },
            )
            CategoryPill(
              label = "返回扫码",
              selected = false,
              onClick = {
                dialogHasFocus = false
                useCookieInput = false
              },
            )
            CategoryPill(
              label = "关闭",
              selected = false,
              onClick = onDismissRequest,
              modifier = Modifier
                .focusRequester(closeFocusRequester)
                .onFocusChanged { if (it.hasFocus) dialogHasFocus = true },
            )
          }
        } else {
          Box(
            modifier = Modifier
              .size(216.dp)
              .clip(RoundedCornerShape(16.dp))
              .background(Color.White)
              .padding(12.dp),
            contentAlignment = Alignment.Center,
          ) {
            val code = qrCode
            if (code != null && !expired) {
              QrCodeImage(
                data = code.url,
                modifier = Modifier.size(192.dp),
              )
            } else if (!expired) {
              CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            } else {
              Text(
                text = "二维码已失效",
                color = Color.Black.copy(alpha = 0.75f),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
              )
            }
          }

          Text(
            text = statusText,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.primary,
            textAlign = TextAlign.Center,
          )
          if (webLoginError != null) {
            Text(
              text = webLoginError!!,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
              textAlign = TextAlign.Center,
            )
          }

          Spacer(modifier = Modifier.height(2.dp))

          Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            if (expired) {
              CategoryPill(
                label = "刷新二维码",
                selected = true,
                onClick = {
                  webLoginError = null
                  reloadTrigger += 1
                },
              )
            }
            CategoryPill(
              label = "粘贴Cookie",
              selected = false,
              onClick = {
                webLoginError = null
                dialogHasFocus = false
                useCookieInput = true
              },
            )
            if (!isTv) {
              CategoryPill(
                label = "网页登录",
                selected = false,
                onClick = {
                  webLoginError = null
                  dialogHasFocus = false
                  useWebLogin = true
                },
              )
            }
            CategoryPill(
              label = "关闭",
              selected = false,
              onClick = onDismissRequest,
              modifier = Modifier
                .focusRequester(closeFocusRequester)
                .onFocusChanged { if (it.hasFocus) dialogHasFocus = true },
            )
          }
        }
      }
    }
  }
}
