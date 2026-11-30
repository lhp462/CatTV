package cattv.platform.bilibili

import android.os.SystemClock
import cattv.model.Platform
import cattv.model.Streamer
import cattv.util.formatViewerCountWanIfNeeded
import cattv.util.normalizeHttpUrl
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import java.security.MessageDigest
import kotlin.math.min
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

class BilibiliLiveListApiAndroid(
  private val client: HttpClient,
) {
  private companion object {
    private val ACCESS_ID_REGEX = Regex("\"access_id\"\\s*:\\s*\"([^\"]+)\"")
    private const val W_WEBID_TTL_MS = 30 * 60 * 1000L
    private const val WBI_KEY_TTL_MS = 6 * 60 * 60 * 1000L
    private const val FALLBACK_WBI_MIXIN = "ea1db124af3c7062474693fa704f4ff8"
    private const val MOBILE_UA =
      "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val MIXIN_KEY_ENC_TAB = intArrayOf(
      46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
      27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
      37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
      22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )
  }

  private data class CachedString(
    val value: String,
    val cachedAtElapsedMs: Long,
  )

  private val json = Json { ignoreUnknownKeys = true; isLenient = true }
  private val wWebidMutex = Mutex()
  private val wbiKeyMutex = Mutex()

  @Volatile private var cachedWWebid: CachedString? = null
  @Volatile private var cachedWbiMixinKey: CachedString? = null

  private fun md5Hex(input: String): String {
    val bytes = MessageDigest.getInstance("MD5").digest(input.encodeToByteArray())
    return bytes.joinToString("") { b -> "%02x".format(b) }
  }

  private fun takeFilename(url: String): String? {
    val slash = url.lastIndexOf('/')
    if (slash < 0) return null
    val tail = url.substring(slash + 1)
    val dot = tail.lastIndexOf('.')
    if (dot <= 0) return null
    return tail.substring(0, dot)
  }

  private fun getMixinKey(orig: String): String {
    val bytes = orig.encodeToByteArray()
    val take = min(32, MIXIN_KEY_ENC_TAB.size)
    val sb = StringBuilder(32)
    for (i in 0 until take) {
      val idx = MIXIN_KEY_ENC_TAB[i]
      val b = bytes.getOrNull(idx) ?: 0
      sb.append((b.toInt() and 0xFF).toChar())
    }
    return sb.toString()
  }

  private fun urlEncodedWbiComponent(input: String): String {
    val out = StringBuilder(input.length + 16)
    for (ch in input) {
      when {
        ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' || ch == '~' -> out.append(ch)
        ch == '!' || ch == '\'' || ch == '(' || ch == ')' || ch == '*' -> Unit
        else -> {
          val bytes = ch.toString().encodeToByteArray()
          for (b in bytes) out.append(String.format("%%%02X", b.toInt() and 0xFF))
        }
      }
    }
    return out.toString()
  }

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  private fun JsonElement?.longValueOrNull(): Long? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    return p.longOrNull ?: p.content.toLongOrNull()
  }

  private suspend fun ensureWbiMixinKey(): String {
    val now = SystemClock.elapsedRealtime()
    cachedWbiMixinKey?.takeIf { now - it.cachedAtElapsedMs < WBI_KEY_TTL_MS }?.let { return it.value }

    return wbiKeyMutex.withLock {
      val nowLocked = SystemClock.elapsedRealtime()
      cachedWbiMixinKey?.takeIf { nowLocked - it.cachedAtElapsedMs < WBI_KEY_TTL_MS }?.let { return@withLock it.value }

      val dynamicKey = suspendRunCatching {
        val text = client.get("https://api.bilibili.com/x/web-interface/nav") {
          headers {
            append("User-Agent", MOBILE_UA)
            append("Referer", "https://www.bilibili.com/")
          }
        }.bodyAsText()
        val wbi = json.parseToJsonElement(text).jsonObject["data"]?.jsonObject?.get("wbi_img")?.jsonObject
        val imgKey = wbi?.get("img_url").stringValueOrNull()?.trim()?.let(::takeFilename)
        val subKey = wbi?.get("sub_url").stringValueOrNull()?.trim()?.let(::takeFilename)
        if (!imgKey.isNullOrBlank() && !subKey.isNullOrBlank()) {
          getMixinKey(imgKey + subKey)
        } else {
          null
        }
      }.getOrNull()

      if (!dynamicKey.isNullOrBlank()) {
        cachedWbiMixinKey = CachedString(dynamicKey, SystemClock.elapsedRealtime())
        dynamicKey
      } else {
        cachedWbiMixinKey?.value ?: FALLBACK_WBI_MIXIN
      }
    }
  }

  private suspend fun ensureWWebid(): String {
    val now = SystemClock.elapsedRealtime()
    cachedWWebid?.takeIf { it.value.isNotBlank() && (now - it.cachedAtElapsedMs) < W_WEBID_TTL_MS }?.let { return it.value }

    return wWebidMutex.withLock {
      val nowLocked = SystemClock.elapsedRealtime()
      cachedWWebid?.takeIf { it.value.isNotBlank() && (nowLocked - it.cachedAtElapsedMs) < W_WEBID_TTL_MS }?.let { return@withLock it.value }

      val html = client.get("https://live.bilibili.com/lol") {
        headers {
          append("User-Agent", MOBILE_UA)
          append("Referer", "https://www.bilibili.com/")
        }
      }.bodyAsText()

      val match = ACCESS_ID_REGEX.find(html) ?: error("B站 access_id 获取失败")
      val wWebid = match.groupValues.getOrNull(1)?.trim().orEmpty()
      if (wWebid.isBlank()) error("B站 access_id 为空")
      cachedWWebid = CachedString(wWebid, SystemClock.elapsedRealtime())
      wWebid
    }
  }

  private suspend fun fetchSecondList(parentAreaId: Int, areaId: Int, page: Int): List<JsonObject> {
    val wWebid = ensureWWebid()
    val wts = (System.currentTimeMillis() / 1000L).toString()
    val mixinKey = ensureWbiMixinKey()

    val pairs = listOf(
      "area_id" to areaId.toString(),
      "page" to page.toString(),
      "parent_area_id" to parentAreaId.toString(),
      "platform" to "web",
      "sort_type" to "",
      "vajra_business_key" to "",
      "w_webid" to wWebid,
      "web_location" to "444.253",
      "wts" to wts,
    ).sortedBy { it.first }

    val encodedQuery = pairs.joinToString("&") { (k, v) ->
      "${urlEncodedWbiComponent(k)}=${urlEncodedWbiComponent(v)}"
    }
    val wRid = md5Hex(encodedQuery + mixinKey)

    val url = "https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?$encodedQuery&w_rid=$wRid"
    val text = client.get(url) {
      headers {
        append("User-Agent", MOBILE_UA)
        append("Referer", "https://www.bilibili.com/")
        append("Cookie", "buvid3=i;")
      }
    }.bodyAsText()

    val root = json.parseToJsonElement(text).jsonObject
    val code = root["code"].longValueOrNull() ?: -1L
    if (code != 0L) error(root["message"].stringValueOrNull() ?: "B站列表接口错误: code=$code")

    val list = root["data"]?.jsonObject?.get("list")?.jsonArray ?: return emptyList()
    return list.mapNotNull { it as? JsonObject }
  }

  private suspend fun fetchHotIndexList(page: Int, pageSize: Int): List<JsonObject> {
    val url =
      "https://api.live.bilibili.com/xlive/web-interface/v1/index/getList?platform=web&parent_area_id=0&area_id=0&page=$page&page_size=$pageSize"
    val text = client.get(url) {
      headers {
        append("User-Agent", "Mozilla/5.0")
        append("Referer", "https://live.bilibili.com/")
      }
    }.bodyAsText()

    val root = json.parseToJsonElement(text).jsonObject
    val code = root["code"]?.jsonPrimitive?.longOrNull ?: -1
    if (code != 0L) return emptyList()
    val data = root["data"]?.jsonObject ?: return emptyList()

    fun extractFromModules(arr: JsonArray?): List<JsonObject> {
      if (arr == null) return emptyList()
      return arr.flatMap { mod ->
        val obj = mod.jsonObject
        val list = obj["list"]?.jsonArray ?: return@flatMap emptyList()
        list.mapNotNull { it as? JsonObject }
      }
    }

    return buildList {
      addAll(extractFromModules(data["room_list"] as? JsonArray))
    }
  }

  suspend fun fetchLiveList(
    parentAreaId: Int,
    areaId: Int,
    page: Int,
    pageSize: Int,
  ): List<Streamer> {
    val rooms: List<JsonObject> = suspendRunCatching {
      // Align with desktop: use /second/getList for real (parent, area) filtering.
      // Hot tab (0,0) is not supported by /second/getList; fallback to /index/getList.
      if (parentAreaId == 0 && areaId == 0) {
        fetchHotIndexList(page = page, pageSize = pageSize)
      } else {
        fetchSecondList(parentAreaId = parentAreaId, areaId = areaId, page = page)
      }
    }.getOrElse { emptyList() }

    return rooms.mapNotNull { r ->
      val roomId =
        (r["roomid"].longValueOrNull() ?: r["room_id"].longValueOrNull() ?: r["roomId"].longValueOrNull())
          ?.toString()
          .orEmpty()
      if (roomId.isBlank()) return@mapNotNull null
      val name = r["uname"].stringValueOrNull()?.trim().orEmpty()
      val title = r["title"].stringValueOrNull()?.trim().orEmpty()
      val cover = normalizeHttpUrl(
        r["user_cover"].stringValueOrNull()
          ?: r["cover"].stringValueOrNull()
          ?: r["keyframe"].stringValueOrNull(),
      )
      val avatar = normalizeHttpUrl(r["face"].stringValueOrNull())

      val liveStatus = r["live_status"].longValueOrNull() ?: r["liveStatus"].longValueOrNull()
      val isLive = liveStatus?.let { it == 1L } ?: true
      if (!isLive) return@mapNotNull null

      val watchedNum = r["watched_show"]?.jsonObject?.get("num")?.stringValueOrNull()?.trim()
        ?: r["watched_show"]?.jsonObject?.get("num")?.longValueOrNull()?.toString()
      val online = r["online"].longValueOrNull() ?: 0L
      val viewerStr = when {
        !watchedNum.isNullOrBlank() -> watchedNum
        online > 0 -> formatViewerCountWanIfNeeded(online.toString())
        else -> ""
      }

      Streamer(
        platform = Platform.Bilibili,
        roomId = roomId,
        name = name.ifBlank { "B站主播" },
        title = title.ifBlank { "直播中" },
        viewerText = viewerStr,
        avatarUrl = avatar,
        coverUrl = cover,
        isLive = isLive,
      )
    }
  }
}
