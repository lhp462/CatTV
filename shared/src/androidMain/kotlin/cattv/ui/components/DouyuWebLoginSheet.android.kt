package cattv.ui.components

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale

private const val DOUYU_LOGIN_URL = "https://passport.douyu.com/member/login"
private const val DOUYU_COOKIE_PROBE_URL_1 = "https://www.douyu.com"
private const val DOUYU_COOKIE_PROBE_URL_2 = "https://passport.douyu.com"

private val DOUYU_ALLOWED_HOSTS = setOf(
  "douyu.com",
  "douyucdn.cn",
  "geetest.com",
  "gtimg.com",
  "qq.com",
  "163.com",
)

private fun isAllowedDouyuWebUrl(rawUrl: String?): Boolean {
  val uri = runCatching { android.net.Uri.parse(rawUrl ?: return false) }.getOrNull() ?: return false
  if (!uri.scheme.equals("https", ignoreCase = true)) return false
  val host = uri.host?.lowercase(Locale.US)?.trimEnd('.') ?: return false
  return DOUYU_ALLOWED_HOSTS.any { allowed -> host == allowed || host.endsWith(".$allowed") }
}

private fun parseCookieValues(cookieHeader: String?): Map<String, String> {
  if (cookieHeader.isNullOrBlank()) return emptyMap()
  val map = LinkedHashMap<String, String>()
  for (part in cookieHeader.split(';')) {
    val idx = part.indexOf('=')
    if (idx <= 0) continue
    val k = part.substring(0, idx).trim().lowercase(Locale.US)
    val v = part.substring(idx + 1).trim()
    if (k.isNotEmpty() && v.isNotEmpty() && !v.equals("deleted", ignoreCase = true)) {
      map[k] = v
    }
  }
  return map
}

private fun hasRequiredDouyuCookies(cookieHeader: String?): Boolean {
  val map = parseCookieValues(cookieHeader)
  val hasAuth = !map["acf_auth"].isNullOrBlank()
  val uid = map["acf_uid"]
  val hasUid = !uid.isNullOrBlank() && uid != "0"
  val hasLtkId = !map["acf_ltkid"].isNullOrBlank()
  return hasAuth && (hasUid || hasLtkId)
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun DouyuWebLoginSheet(
  onDismissRequest: () -> Unit,
  onCookieCaptured: (cookieHeader: String) -> Unit,
) {
  val cookieManager = remember {
    CookieManager.getInstance().apply {
      setAcceptCookie(true)
    }
  }
  val onCookieCapturedLatest by rememberUpdatedState(onCookieCaptured)

  var status by remember { mutableStateOf("请在网页登录斗鱼账号，登录后自动捕获高画质 Cookie") }
  var handled by remember { mutableStateOf(false) }

  fun probeAndMaybeFinish() {
    if (handled) return
    val merged = listOfNotNull(
      cookieManager.getCookie(DOUYU_COOKIE_PROBE_URL_1)?.trim()?.takeIf { it.isNotBlank() },
      cookieManager.getCookie(DOUYU_COOKIE_PROBE_URL_2)?.trim()?.takeIf { it.isNotBlank() },
    ).distinct().joinToString("; ").trim().ifBlank { null }

    if (hasRequiredDouyuCookies(merged)) {
      handled = true
      status = "已获取斗鱼登录 Cookie，正在保存…"
      onCookieCapturedLatest(merged!!)
    }
  }

  ModalBottomSheet(onDismissRequest = onDismissRequest) {
    Column(
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Text("斗鱼网页登录", style = MaterialTheme.typography.titleMedium)
      Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))

      AndroidView(
        factory = { ctx ->
          WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            @Suppress("DEPRECATION")
            settings.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            settings.saveFormData = false
            webViewClient = object : WebViewClient() {
              override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString()
                return !isAllowedDouyuWebUrl(url)
              }

              override fun onPageFinished(view: WebView?, url: String?) {
                probeAndMaybeFinish()
              }
            }
            runCatching { cookieManager.setAcceptThirdPartyCookies(this, true) }
            loadUrl(DOUYU_LOGIN_URL)
          }
        },
        onRelease = { view ->
          try {
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.webViewClient = WebViewClient() }
            runCatching { view.stopLoading() }
            runCatching { view.loadUrl("about:blank") }
            runCatching { view.clearHistory() }
            runCatching { view.clearCache(true) }
            runCatching { view.removeAllViews() }
          } finally {
            runCatching { view.destroy() }
          }
        },
        modifier = Modifier
          .fillMaxWidth()
          .height(520.dp),
      )

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = onDismissRequest) { Text("关闭") }
        TextButton(onClick = { probeAndMaybeFinish() }) { Text("完成") }
      }
      Spacer(modifier = Modifier.height(12.dp))
    }
  }
}
