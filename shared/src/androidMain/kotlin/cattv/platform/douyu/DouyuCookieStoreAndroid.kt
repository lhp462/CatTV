package cattv.platform.douyu

import android.content.Context

class DouyuCookieStoreAndroid(
  appContext: Context,
) {
  private val prefs = appContext.getSharedPreferences("cattv_douyu", Context.MODE_PRIVATE)

  fun getCookie(): String? = prefs.getString("cookie", null)?.takeIf { it.isNotBlank() }

  fun isLoggedIn(): Boolean {
    val raw = getCookie()?.lowercase().orEmpty()
    if (raw.isBlank()) return false
    return raw.contains("acf_auth=") || raw.contains("acf_uid=") || raw.contains("acf_ltkid=")
  }

  fun extractDid(): String? {
    val map = parseCookieHeader(getCookie().orEmpty())
    return map["dy_did"]?.takeIf { it.isNotBlank() }
      ?: map["acf_did"]?.takeIf { it.isNotBlank() }
  }

  fun mergeFromCookieHeader(cookieHeader: String) {
    if (cookieHeader.isBlank()) return
    val existing = parseCookieHeader(getCookie().orEmpty())
    val updated = existing.toMutableMap()
    parseCookieHeader(cookieHeader).forEach { (k, v) ->
      if (k.isNotBlank() && v.isNotBlank()) updated[k] = v
    }
    val cookie = updated.entries.joinToString("; ") { (k, v) -> "$k=$v" }
    if (cookie.isNotBlank()) prefs.edit().putString("cookie", cookie).apply()
  }

  fun mergeFromPairs(pairs: Map<String, String>) {
    if (pairs.isEmpty()) return
    val existing = parseCookieHeader(getCookie().orEmpty())
    val updated = existing.toMutableMap()
    pairs.forEach { (k, v) ->
      val key = k.trim()
      val value = v.trim()
      if (key.isNotEmpty() && value.isNotEmpty()) updated[key] = value
    }
    val cookie = updated.entries.joinToString("; ") { (k, v) -> "$k=$v" }
    if (cookie.isNotBlank()) prefs.edit().putString("cookie", cookie).apply()
  }

  fun mergeFromSetCookieHeaders(setCookie: List<String>) {
    if (setCookie.isEmpty()) return
    val existing = parseCookieHeader(getCookie().orEmpty())
    val updated = existing.toMutableMap()
    setCookie.forEach { header ->
      val pair = header.substringBefore(';').trim()
      val idx = pair.indexOf('=')
      if (idx <= 0) return@forEach
      val k = pair.substring(0, idx).trim()
      val v = pair.substring(idx + 1).trim()
      if (k.isNotEmpty() && v.isNotEmpty()) updated[k] = v
    }
    val cookie = updated.entries.joinToString("; ") { (k, v) -> "$k=$v" }
    if (cookie.isNotBlank()) prefs.edit().putString("cookie", cookie).apply()
  }

  fun clear() {
    prefs.edit().remove("cookie").apply()
  }

  private fun parseCookieHeader(header: String): Map<String, String> {
    if (header.isBlank()) return emptyMap()
    return header.split(';')
      .map { it.trim() }
      .mapNotNull { kv ->
        val idx = kv.indexOf('=')
        if (idx <= 0) return@mapNotNull null
        kv.substring(0, idx).trim() to kv.substring(idx + 1).trim()
      }.toMap()
  }
}
