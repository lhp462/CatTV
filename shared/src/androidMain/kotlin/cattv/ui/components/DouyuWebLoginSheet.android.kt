package cattv.ui.components

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.CookieManager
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

private const val DOUYU_LOGIN_URL = "https://passport.douyu.com/member/login"
private const val DOUYU_COOKIE_PROBE_URL_1 = "https://www.douyu.com"
private const val DOUYU_COOKIE_PROBE_URL_2 = "https://passport.douyu.com"

private fun hasRequiredDouyuCookies(cookieHeader: String?): Boolean {
  val raw = cookieHeader?.lowercase().orEmpty()
  return raw.contains("acf_auth=") || (raw.contains("acf_uid=") && raw.contains("acf_ltkid="))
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
            webViewClient = object : WebViewClient() {
              override fun onPageFinished(view: WebView?, url: String?) {
                probeAndMaybeFinish()
              }
            }
            runCatching { cookieManager.setAcceptThirdPartyCookies(this, true) }
            loadUrl(DOUYU_LOGIN_URL)
          }
        },
        onRelease = { view ->
          runCatching {
            (view.parent as? ViewGroup)?.removeView(view)
            view.webViewClient = WebViewClient()
            view.stopLoading()
            view.loadUrl("about:blank")
            view.clearHistory()
            view.clearCache(true)
            view.removeAllViews()
            view.destroy()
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
