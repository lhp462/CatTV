package cattv.platform.bilibili

import cattv.model.Platform
import cattv.model.Streamer
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import cattv.util.normalizeHttpUrl
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class BilibiliSearchApiAndroid(
  private val client: HttpClient,
  private val cookieStore: BilibiliCookieStoreAndroid,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }
  private val emTagPattern = Regex("(?i)</?em[^>]*>")
  private val buvidMutex = Mutex()

  private fun stripEmTags(input: String): String = input.replace(emTagPattern, "")

  private fun normalizeImage(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val full = if (trimmed.startsWith("http")) trimmed else "https:$trimmed"
    return if (full.contains('@')) full else "$full@400w.jpg"
  }

  private fun parseCookiePairs(cookie: String): MutableList<Pair<String, String>> {
    if (cookie.isBlank()) return mutableListOf()
    return cookie.split(';')
      .map { it.trim() }
      .mapNotNull { seg ->
        val idx = seg.indexOf('=')
        if (idx <= 0) return@mapNotNull null
        val k = seg.substring(0, idx).trim()
        val v = seg.substring(idx + 1).trim()
        if (k.isBlank()) return@mapNotNull null
        k to v
      }
      .toMutableList()
  }

  private fun findCookie(pairs: List<Pair<String, String>>, key: String): String? {
    return pairs.firstOrNull { (k, _) -> k.equals(key, ignoreCase = true) }?.second
  }

  private fun upsertCookie(pairs: MutableList<Pair<String, String>>, key: String, value: String) {
    val idx = pairs.indexOfFirst { (k, _) -> k.equals(key, ignoreCase = true) }
    if (idx >= 0) pairs[idx] = key to value else pairs.add(key to value)
  }

  private fun buildCookieHeader(pairs: List<Pair<String, String>>): String {
    return pairs.joinToString("; ") { (k, v) -> "$k=$v" }
  }

  private suspend fun ensureBuvid(cookieHeader: String): String {
    val pairs = parseCookiePairs(cookieHeader)
    if (findCookie(pairs, "buvid3") != null && findCookie(pairs, "buvid4") != null) return cookieHeader

    return buvidMutex.withLock {
      val latestCookie = cookieStore.getCookie().orEmpty()
      val latestPairs = parseCookiePairs(latestCookie)
      if (findCookie(latestPairs, "buvid3") != null && findCookie(latestPairs, "buvid4") != null) {
        return@withLock latestCookie
      }

      val resp = client.get("https://api.bilibili.com/x/frontend/finger/spi") {
        headers {
          set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36")
          set("Referer", "https://live.bilibili.com/")
          if (latestCookie.isNotBlank()) set("Cookie", latestCookie)
        }
      }
      if (!resp.status.isSuccess()) return@withLock latestCookie
      val text = resp.bodyAsText()

      val root = runCatching { json.parseToJsonElement(text).asJsonObjectOrNull() }.getOrNull() ?: return@withLock latestCookie
      val data = root["data"].asJsonObjectOrNull()
      val b3 = data?.get("b_3").asStringOrNull()
      val b4 = data?.get("b_4").asStringOrNull()
      if (!b3.isNullOrBlank()) upsertCookie(latestPairs, "buvid3", b3)
      if (!b4.isNullOrBlank()) upsertCookie(latestPairs, "buvid4", b4)
      val updated = buildCookieHeader(latestPairs)
      if (updated != latestCookie && updated.isNotBlank()) {
        cookieStore.mergeFromCookieHeader(updated)
      }
      updated
    }
  }

  suspend fun searchRooms(keyword: String, page: Int = 1): List<Streamer> = withContext(Dispatchers.IO) {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty()) return@withContext emptyList()

    val initialCookie = cookieStore.getCookie().orEmpty()
    val cookieHeader = suspendRunCatching { ensureBuvid(initialCookie) }.getOrElse { initialCookie }

    val resp = client.get("https://api.bilibili.com/x/web-interface/search/type") {
      parameter("context", "")
      parameter("search_type", "live")
      parameter("cover_type", "user_cover")
      parameter("order", "")
      parameter("keyword", trimmed)
      parameter("category_id", "")
      parameter("__refresh__", "")
      parameter("_extra", "")
      parameter("highlight", "0")
      parameter("single_column", "0")
      parameter("page", page.toString())
      headers {
        set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36")
        set("Referer", "https://live.bilibili.com/")
        if (cookieHeader.isNotBlank()) set("Cookie", cookieHeader)
      }
    }
    if (!resp.status.isSuccess()) return@withContext emptyList()
    val text = resp.bodyAsText()

    val root = runCatching { json.parseToJsonElement(text).asJsonObjectOrNull() }.getOrNull()
      ?: return@withContext emptyList()
    val code = root["code"].asLongOrNull() ?: -1L
    if (code != 0L) return@withContext emptyList()

    val liveUsers = root["data"].asJsonObjectOrNull()
      ?.get("result").asJsonObjectOrNull()
      ?.get("live_user").asJsonArrayOrNull()
      ?: return@withContext emptyList()

    liveUsers.mapNotNull { el ->
      val obj = el.asJsonObjectOrNull() ?: return@mapNotNull null
      val roomId = obj["roomid"].asLongOrNull()?.toString().orEmpty()
      if (roomId.isBlank()) return@mapNotNull null

      val title = stripEmTags(obj["title"].asStringOrNull().orEmpty()).trim().ifBlank { "暂无标题" }
      val name = stripEmTags(obj["uname"].asStringOrNull().orEmpty()).trim().ifBlank { "B站主播" }
      val cover = normalizeHttpUrl(normalizeImage(obj["cover"].asStringOrNull()))
      val avatar = normalizeHttpUrl(normalizeImage(obj["uface"].asStringOrNull()))
      val watching = obj["online"].asStringOrNull().orEmpty()
      val isLive = (obj["live_status"].asLongOrNull() ?: 0L) == 1L

      Streamer(
        platform = Platform.Bilibili,
        roomId = roomId,
        name = name,
        title = title,
        viewerText = watching,
        avatarUrl = avatar,
        coverUrl = cover,
        isLive = isLive,
      )
    }
  }
}

