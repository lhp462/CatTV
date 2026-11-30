package cattv.platform.bilibili

import android.content.Context
import android.webkit.CookieManager

class BilibiliCookieStoreAndroid(
  appContext: Context,
) {
  private val lock = Any()
  private val prefs = appContext.getSharedPreferences("cattv_bilibili", Context.MODE_PRIVATE)

  fun getCookie(): String? = synchronized(lock) {
    val map = parseCookieHeader(readRawCookieLocked())
    formatCookieMap(map).takeIf { it.isNotBlank() }
  }

  fun isLoggedIn(): Boolean = synchronized(lock) {
    val map = parseCookieHeader(readRawCookieLocked())
    map.entries.any { (k, v) -> k.equals("SESSDATA", ignoreCase = true) && v.isNotBlank() }
  }

  fun mergeFromCookieHeader(cookieHeader: String) {
    if (cookieHeader.isBlank()) return
    synchronized(lock) {
      val updated = parseCookieHeader(readRawCookieLocked()).toMutableMap()
      parseCookieHeader(cookieHeader).forEach { (k, v) ->
        if (k.isNotEmpty() && v.isNotEmpty() && !v.equals("deleted", ignoreCase = true)) {
          updated[k] = v
        }
      }
      persistLocked(updated)
    }
  }

  fun clear() {
    synchronized(lock) {
      prefs.edit().remove("cookie").apply()
    }
    clearWebViewCookies()
  }

  fun mergeFromSetCookieHeaders(setCookie: List<String>) {
    if (setCookie.isEmpty()) return
    synchronized(lock) {
      val updated = parseCookieHeader(readRawCookieLocked()).toMutableMap()
      setCookie.forEach { header ->
        val segments = header.split(';')
        val pair = segments.firstOrNull()?.trim().orEmpty()
        val idx = pair.indexOf('=')
        if (idx <= 0) return@forEach
        val k = sanitizeToken(pair.substring(0, idx))
        val v = sanitizeToken(pair.substring(idx + 1))
        if (k.isEmpty()) return@forEach

        val expiredByAttr = segments.drop(1).any { attr ->
          val eq = attr.indexOf('=')
          if (eq <= 0) return@any false
          val attrName = attr.substring(0, eq).trim()
          val attrVal = attr.substring(eq + 1).trim()
          attrName.equals("Max-Age", ignoreCase = true) && (attrVal.toLongOrNull() ?: 1L) <= 0L
        }
        if (expiredByAttr || v.isEmpty() || v.equals("deleted", ignoreCase = true)) {
          updated.remove(k)
        } else {
          updated[k] = v
        }
      }
      persistLocked(updated)
    }
  }

  private fun readRawCookieLocked(): String = prefs.getString("cookie", null).orEmpty()

  private fun persistLocked(map: Map<String, String>) {
    val cookie = formatCookieMap(map)
    if (cookie.isNotBlank()) {
      prefs.edit().putString("cookie", cookie).apply()
    } else {
      prefs.edit().remove("cookie").apply()
    }
  }

  private fun clearWebViewCookies() {
    runCatching {
      val cm = CookieManager.getInstance()
      val names = LinkedHashSet<String>(KNOWN_AUTH_COOKIE_KEYS)
      WEBVIEW_COOKIE_URLS.forEach { url ->
        parseCookieHeader(cm.getCookie(url).orEmpty()).keys.forEach { names.add(it) }
      }
      WEBVIEW_COOKIE_URLS.forEach { url ->
        names.forEach { name ->
          cm.setCookie(url, "$name=; Max-Age=0; Path=/")
          cm.setCookie(url, "$name=; Max-Age=0; Domain=.bilibili.com; Path=/")
          cm.setCookie(url, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Domain=.bilibili.com; Path=/")
        }
      }
      cm.flush()
    }
  }

  private fun sanitizeToken(raw: String): String =
    CONTROL_CHARS_REGEX.replace(raw, "").replace(";", "").trim()

  private fun formatCookieMap(map: Map<String, String>): String =
    map.entries.joinToString("; ") { (k, v) -> "$k=$v" }

  private fun parseCookieHeader(header: String): Map<String, String> {
    if (header.isBlank()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    header.split(';').forEach { segment ->
      val kv = segment.trim()
      val idx = kv.indexOf('=')
      if (idx <= 0) return@forEach
      val k = sanitizeToken(kv.substring(0, idx))
      val v = sanitizeToken(kv.substring(idx + 1))
      if (k.isNotEmpty() && v.isNotEmpty()) {
        result[k] = v
      }
    }
    return result
  }

  private companion object {
    val CONTROL_CHARS_REGEX = Regex("[\\r\\n\\u0000-\\u001F\\u007F]")
    val WEBVIEW_COOKIE_URLS = listOf(
      "https://www.bilibili.com",
      "https://passport.bilibili.com",
      "https://live.bilibili.com",
      "https://api.bilibili.com",
      "https://api.live.bilibili.com",
    )
    val KNOWN_AUTH_COOKIE_KEYS = listOf(
      "SESSDATA",
      "bili_jct",
      "DedeUserID",
      "DedeUserID__ckMd5",
      "sid",
    )
  }
}
