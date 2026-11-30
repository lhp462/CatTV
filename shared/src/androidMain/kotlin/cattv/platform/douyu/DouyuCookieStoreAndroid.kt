package cattv.platform.douyu

import android.content.Context
import android.webkit.CookieManager

class DouyuCookieStoreAndroid(
  appContext: Context,
) {
  private val lock = Any()
  private val prefs = appContext.getSharedPreferences("cattv_douyu", Context.MODE_PRIVATE)

  fun getCookie(): String? = synchronized(lock) {
    val map = parseCookieHeader(readRawCookieLocked())
    formatCookieMap(map).takeIf { it.isNotBlank() }
  }

  fun isLoggedIn(): Boolean = synchronized(lock) {
    val map = parseCookieHeader(readRawCookieLocked())
    val hasAuth = map.entries.any { (k, v) -> k.equals("acf_auth", ignoreCase = true) && v.isNotBlank() }
    val hasUid = map.entries.any { (k, v) -> k.equals("acf_uid", ignoreCase = true) && v.isNotBlank() && v != "0" }
    val hasLtkId = map.entries.any { (k, v) -> k.equals("acf_ltkid", ignoreCase = true) && v.isNotBlank() }
    hasAuth && (hasUid || hasLtkId)
  }

  fun extractDid(): String? = synchronized(lock) {
    val map = parseCookieHeader(readRawCookieLocked())
    map["dy_did"]?.takeIf { it.isNotBlank() }
      ?: map["acf_did"]?.takeIf { it.isNotBlank() }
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

  fun mergeFromPairs(pairs: Map<String, String>) {
    if (pairs.isEmpty()) return
    synchronized(lock) {
      val updated = parseCookieHeader(readRawCookieLocked()).toMutableMap()
      pairs.forEach { (k, v) ->
        val key = sanitizeToken(k)
        val value = sanitizeToken(v)
        if (key.isEmpty()) return@forEach
        if (value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
          updated.remove(key)
        } else {
          updated[key] = value
        }
      }
      persistLocked(updated)
    }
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

  fun clear() {
    synchronized(lock) {
      prefs.edit().remove("cookie").apply()
    }
    clearWebViewCookies()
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
          cm.setCookie(url, "$name=; Max-Age=0; Domain=.douyu.com; Path=/")
          cm.setCookie(url, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Domain=.douyu.com; Path=/")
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
      "https://www.douyu.com",
      "https://passport.douyu.com",
      "https://m.douyu.com",
      "https://open.douyucdn.cn",
    )
    val KNOWN_AUTH_COOKIE_KEYS = listOf(
      "acf_auth",
      "acf_uid",
      "acf_ltkid",
      "acf_username",
      "acf_nickname",
      "acf_did",
      "dy_did",
    )
  }
}
