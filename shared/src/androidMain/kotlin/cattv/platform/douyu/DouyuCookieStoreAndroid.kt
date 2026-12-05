package cattv.platform.douyu

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import cattv.util.AndroidKeystoreCipher
import cattv.util.AppLog
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class DouyuCookieStoreAndroid(
  appContext: Context,
) {
  private val lock = Any()
  private val prefs = appContext.getSharedPreferences("cattv_douyu", Context.MODE_PRIVATE)
  private var cachedMap: LinkedHashMap<String, String>? = null

  fun getCookie(): String? = synchronized(lock) {
    formatCookieMap(loadMapLocked()).takeIf { it.isNotBlank() }
  }

  fun isLoggedIn(): Boolean = synchronized(lock) {
    val map = loadMapLocked()
    val hasAuth = map.entries.any { (k, v) -> k.equals("acf_auth", ignoreCase = true) && v.isNotBlank() }
    val hasUid = map.entries.any { (k, v) -> k.equals("acf_uid", ignoreCase = true) && v.isNotBlank() && v != "0" }
    val hasLtkId = map.entries.any { (k, v) -> k.equals("acf_ltkid", ignoreCase = true) && v.isNotBlank() }
    hasAuth && (hasUid || hasLtkId)
  }

  fun extractDid(): String? = synchronized(lock) {
    val map = loadMapLocked()
    map.entries.firstOrNull { it.key.equals("dy_did", ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }
      ?: map.entries.firstOrNull { it.key.equals("acf_did", ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }
  }

  fun mergeFromCookieHeader(cookieHeader: String) {
    if (cookieHeader.isBlank()) return
    synchronized(lock) {
      val updated = LinkedHashMap(loadMapLocked())
      parseCookieHeader(cookieHeader).forEach { (k, v) ->
        if (k.isNotEmpty() && v.isNotEmpty() && !v.equals("deleted", ignoreCase = true)) {
          putCaseInsensitive(updated, k, v)
        }
      }
      persistLocked(updated)
    }
  }

  fun mergeFromPairs(pairs: Map<String, String>) {
    if (pairs.isEmpty()) return
    synchronized(lock) {
      val updated = LinkedHashMap(loadMapLocked())
      pairs.forEach { (k, v) ->
        val key = sanitizeToken(k)
        val value = sanitizeToken(v)
        if (key.isEmpty()) return@forEach
        if (value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
          removeCaseInsensitive(updated, key)
        } else {
          putCaseInsensitive(updated, key, value)
        }
      }
      persistLocked(updated)
    }
  }

  fun mergeFromSetCookieHeaders(setCookie: List<String>) {
    if (setCookie.isEmpty()) return
    synchronized(lock) {
      val updated = LinkedHashMap(loadMapLocked())
      val nowMs = System.currentTimeMillis()
      setCookie.forEach { header ->
        val segments = header.split(';')
        val pair = segments.firstOrNull()?.trim().orEmpty()
        val idx = pair.indexOf('=')
        if (idx <= 0) return@forEach
        val k = sanitizeToken(pair.substring(0, idx))
        val v = sanitizeToken(pair.substring(idx + 1))
        if (k.isEmpty()) return@forEach

        var maxAgeSec: Long? = null
        var expiresValue: String? = null
        for (i in 1 until segments.size) {
          val attr = segments[i]
          val eq = attr.indexOf('=')
          if (eq <= 0) continue
          val attrName = attr.substring(0, eq).trim()
          val attrVal = attr.substring(eq + 1).trim()
          when {
            attrName.equals("Max-Age", ignoreCase = true) -> {
              val parsed = attrVal.toLongOrNull()
              if (parsed != null) maxAgeSec = parsed
            }
            attrName.equals("Expires", ignoreCase = true) -> {
              if (attrVal.isNotEmpty()) expiresValue = attrVal
            }
          }
        }
        // RFC 6265 §5.3: Max-Age takes precedence over Expires whenever a valid Max-Age is present.
        val resolvedMaxAge = maxAgeSec
        val resolvedExpires = expiresValue
        val expiredByAttr = when {
          resolvedMaxAge != null -> resolvedMaxAge <= 0L
          resolvedExpires != null -> isExpiredHttpDate(resolvedExpires, nowMs)
          else -> false
        }
        if (expiredByAttr || v.isEmpty() || v.equals("deleted", ignoreCase = true)) {
          removeCaseInsensitive(updated, k)
        } else {
          putCaseInsensitive(updated, k, v)
        }
      }
      persistLocked(updated)
    }
  }

  fun clear() {
    synchronized(lock) {
      cachedMap = LinkedHashMap()
      prefs.edit().remove("cookie").apply()
    }
    clearWebViewCookies()
  }

  private fun loadMapLocked(): LinkedHashMap<String, String> {
    cachedMap?.let { return it }
    val raw = prefs.getString("cookie", null).orEmpty()
    if (raw.isBlank()) {
      return LinkedHashMap<String, String>().also { cachedMap = it }
    }
    if (raw.startsWith(AndroidKeystoreCipher.PREFIX)) {
      return when (val result = AndroidKeystoreCipher.decrypt(raw)) {
        is AndroidKeystoreCipher.DecryptResult.Success -> {
          parseCookieHeader(result.plaintext).also { cachedMap = it }
        }
        AndroidKeystoreCipher.DecryptResult.CorruptedOrKeyMissing -> {
          AppLog.w(TAG, "stored cookie unreadable or key missing; clearing entry")
          prefs.edit().remove("cookie").apply()
          LinkedHashMap<String, String>().also { cachedMap = it }
        }
        AndroidKeystoreCipher.DecryptResult.TransientError -> {
          AppLog.w(TAG, "transient AndroidKeyStore error while loading cookie; keeping persisted entry for retry")
          LinkedHashMap()
        }
      }
    }
    val parsed = parseCookieHeader(raw)
    cachedMap = parsed
    // Transparently migrate legacy plaintext cookie storage to AndroidKeyStore AES-GCM after round-trip verification.
    if (parsed.isNotEmpty()) {
      val encrypted = AndroidKeystoreCipher.encryptVerified(formatCookieMap(parsed))
      if (encrypted != null) {
        prefs.edit().putString("cookie", encrypted).apply()
      }
    }
    return parsed
  }

  private fun persistLocked(map: LinkedHashMap<String, String>) {
    cachedMap = LinkedHashMap(map)
    val cookie = formatCookieMap(map)
    if (cookie.isNotBlank()) {
      prefs.edit().putString("cookie", AndroidKeystoreCipher.encrypt(cookie)).apply()
    } else {
      prefs.edit().remove("cookie").apply()
    }
  }

  private fun clearWebViewCookies() {
    val task = Runnable {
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
    if (Looper.myLooper() == Looper.getMainLooper()) {
      task.run()
    } else {
      Handler(Looper.getMainLooper()).post(task)
    }
  }

  private fun putCaseInsensitive(map: LinkedHashMap<String, String>, key: String, value: String) {
    val existingKey = map.keys.firstOrNull { it.equals(key, ignoreCase = true) }
    if (existingKey != null && existingKey != key) {
      map.remove(existingKey)
    }
    map[key] = value
  }

  private fun removeCaseInsensitive(map: LinkedHashMap<String, String>, key: String) {
    val existingKey = map.keys.firstOrNull { it.equals(key, ignoreCase = true) }
    if (existingKey != null) {
      map.remove(existingKey)
    }
  }

  private fun sanitizeToken(raw: String): String =
    CONTROL_CHARS_REGEX.replace(raw, "").replace(";", "").trim()

  private fun formatCookieMap(map: Map<String, String>): String =
    map.entries.joinToString("; ") { (k, v) -> "$k=$v" }

  private fun parseCookieHeader(header: String): LinkedHashMap<String, String> {
    val cleaned = header.trim().replaceFirst(COOKIE_HEADER_PREFIX_REGEX, "").trim()
    val result = LinkedHashMap<String, String>()
    if (cleaned.isBlank()) return result
    cleaned.split(';').forEach { segment ->
      val kv = segment.trim()
      val idx = kv.indexOf('=')
      if (idx <= 0) return@forEach
      val k = sanitizeToken(kv.substring(0, idx))
      val v = sanitizeToken(kv.substring(idx + 1))
      if (k.isNotEmpty() && v.isNotEmpty()) {
        putCaseInsensitive(result, k, v)
      }
    }
    return result
  }

  private fun isExpiredHttpDate(raw: String, nowMs: Long): Boolean {
    val normalized = raw.trim().replace(MULTI_SPACE_REGEX, " ")
    if (normalized.isEmpty()) return false
    val hasFourDigitYear = FOUR_DIGIT_YEAR_REGEX.containsMatchIn(normalized)
    val patterns = if (hasFourDigitYear) HTTP_DATE_4DIGIT_YEAR_PATTERNS else HTTP_DATE_2DIGIT_YEAR_PATTERNS
    for (pattern in patterns) {
      val parsed = runCatching {
        val fmt = SimpleDateFormat(pattern, Locale.US).apply {
          // Set GMT timezone BEFORE set2DigitYearStart so defaultCenturyStartYear resolves to 1970 UTC.
          timeZone = TimeZone.getTimeZone("GMT")
          isLenient = true
          if (!hasFourDigitYear) {
            // RFC 6265 §5.1.1 century rule: 00..69 -> 2000..2069, 70..99 -> 1970..1999.
            set2DigitYearStart(Date(0L))
          }
        }
        val pos = ParsePosition(0)
        val date = fmt.parse(normalized, pos)
        if (date != null && pos.index == normalized.length) date.time else null
      }.getOrNull()
      if (parsed != null) return parsed <= nowMs
    }
    return false
  }

  private companion object {
    const val TAG = "CatTV-DouyuCookie"
    val CONTROL_CHARS_REGEX = Regex("[\\r\\n\\u0000-\\u001F\\u007F]")
    val COOKIE_HEADER_PREFIX_REGEX = Regex("^cookie\\s*:\\s*", RegexOption.IGNORE_CASE)
    val MULTI_SPACE_REGEX = Regex("\\s+")
    val FOUR_DIGIT_YEAR_REGEX = Regex("(?:[A-Za-z]{3}[\\s-]|\\d{2}:\\d{2}:\\d{2}\\s)\\d{4}(?:\\s|$)")
    val HTTP_DATE_2DIGIT_YEAR_PATTERNS = arrayOf(
      "EEE, d-MMM-yy HH:mm:ss zzz",
      "EEE, d MMM yy HH:mm:ss zzz",
      "EEE MMM d HH:mm:ss yy",
      "d-MMM-yy HH:mm:ss zzz",
      "d MMM yy HH:mm:ss zzz",
    )
    val HTTP_DATE_4DIGIT_YEAR_PATTERNS = arrayOf(
      "EEE, d MMM yyyy HH:mm:ss zzz",
      "EEE, d-MMM-yyyy HH:mm:ss zzz",
      "EEE MMM d HH:mm:ss yyyy",
      "d MMM yyyy HH:mm:ss zzz",
      "d-MMM-yyyy HH:mm:ss zzz",
    )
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
