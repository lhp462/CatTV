package cattv.platform.bilibili

import android.os.SystemClock
import cattv.model.Platform
import cattv.model.Streamer
import cattv.util.AppLog
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import cattv.util.formatViewerCountWanIfNeeded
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

class BilibiliLiveListApiAndroid(
  private val client: HttpClient,
  private val cookieProvider: () -> String? = { null },
  private val wbiSigner: BilibiliWbiSigner = BilibiliWbiSigner(client),
) {
  private companion object {
    private val ACCESS_ID_REGEX = Regex("\"access_id\"\\s*:\\s*\"([^\"]+)\"")
    private const val W_WEBID_TTL_MS = 30 * 60 * 1000L
    private const val MOBILE_UA =
      "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
  }

  private data class CachedString(
    val value: String,
    val cachedAtElapsedMs: Long,
  )

  private val json = Json { ignoreUnknownKeys = true; isLenient = true }
  private val wWebidMutex = Mutex()
  @Volatile private var cachedWWebid: CachedString? = null

  private suspend fun ensureWWebid(forceRefresh: Boolean = false): String {
    val now = SystemClock.elapsedRealtime()
    if (!forceRefresh) {
      cachedWWebid?.takeIf { it.value.isNotBlank() && (now - it.cachedAtElapsedMs) < W_WEBID_TTL_MS }?.let { return it.value }
    }

    return wWebidMutex.withLock {
      val nowLocked = SystemClock.elapsedRealtime()
      if (!forceRefresh) {
        cachedWWebid?.takeIf { it.value.isNotBlank() && (nowLocked - it.cachedAtElapsedMs) < W_WEBID_TTL_MS }?.let { return@withLock it.value }
      }

      val resp = client.get("https://live.bilibili.com/lol") {
        headers {
          set("User-Agent", MOBILE_UA)
          set("Referer", "https://www.bilibili.com/")
        }
      }
      if (!resp.status.isSuccess()) error("B站 access_id 页面请求失败: HTTP ${resp.status.value}")
      val html = resp.bodyAsText()

      val match = ACCESS_ID_REGEX.find(html) ?: error("B站 access_id 获取失败")
      val wWebid = match.groupValues.getOrNull(1)?.trim().orEmpty()
      if (wWebid.isBlank()) error("B站 access_id 为空")
      cachedWWebid = CachedString(wWebid, SystemClock.elapsedRealtime())
      wWebid
    }
  }

  private suspend fun fetchSecondListOnce(
    parentAreaId: Int,
    areaId: Int,
    page: Int,
    forceRefreshAuth: Boolean,
  ): Pair<Long, List<JsonObject>> {
    val wWebid = ensureWWebid(forceRefresh = forceRefreshAuth)
    val cookie = cookieProvider()?.trim().orEmpty()
    val effectiveCookie = if (cookie.contains("buvid3=", ignoreCase = true)) cookie else if (cookie.isNotEmpty()) "$cookie; buvid3=i" else "buvid3=i;"

    val (signedQuery, _) = wbiSigner.signQuery(
      params = listOf(
        "area_id" to areaId.toString(),
        "page" to page.toString(),
        "parent_area_id" to parentAreaId.toString(),
        "platform" to "web",
        "sort_type" to "",
        "vajra_business_key" to "",
        "w_webid" to wWebid,
        "web_location" to "444.253",
      ),
      cookie = cookie,
      forceRefresh = forceRefreshAuth,
    )

    val url = "https://api.live.bilibili.com/xlive/web-interface/v1/second/getList?$signedQuery"
    val resp = client.get(url) {
      headers {
        set("User-Agent", MOBILE_UA)
        set("Referer", "https://www.bilibili.com/")
        set("Cookie", effectiveCookie)
      }
    }
    if (!resp.status.isSuccess()) error("B站列表请求失败: HTTP ${resp.status.value}")
    val text = resp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull() ?: error("B站列表响应格式错误")
    val code = root["code"].asLongOrNull() ?: -1L
    if (code != 0L) {
      return code to emptyList()
    }
    val list = root["data"].asJsonObjectOrNull()?.get("list").asJsonArrayOrNull() ?: return 0L to emptyList()
    return 0L to list.mapNotNull { it as? JsonObject }
  }

  private suspend fun fetchSecondList(parentAreaId: Int, areaId: Int, page: Int): List<JsonObject> {
    val (code, rooms) = fetchSecondListOnce(parentAreaId, areaId, page, forceRefreshAuth = false)
    if (code == 0L) return rooms
    if (code == -352L || code == -403L || code == -412L) {
      AppLog.w("CatTV-Bilibili", "second/getList rejected code=$code; invalidating WBI/w_webid cache and retrying once")
      cachedWWebid = null
      wbiSigner.invalidate()
      val (retryCode, retryRooms) = fetchSecondListOnce(parentAreaId, areaId, page, forceRefreshAuth = true)
      if (retryCode == 0L) return retryRooms
      error("B站列表接口风控/错误: code=$retryCode")
    }
    error("B站列表接口错误: code=$code")
  }

  private suspend fun fetchHotIndexList(page: Int, pageSize: Int): List<JsonObject> {
    val resp = client.get("https://api.live.bilibili.com/xlive/web-interface/v1/index/getList") {
      parameter("platform", "web")
      parameter("parent_area_id", 0)
      parameter("area_id", 0)
      parameter("page", page)
      parameter("page_size", pageSize)
      headers {
        set("User-Agent", MOBILE_UA)
        set("Referer", "https://live.bilibili.com/")
      }
    }
    if (!resp.status.isSuccess()) error("B站热门列表请求失败: HTTP ${resp.status.value}")
    val text = resp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull() ?: return emptyList()
    val code = root["code"].asLongOrNull() ?: -1L
    if (code != 0L) error("B站热门列表请求失败")
    val data = root["data"].asJsonObjectOrNull() ?: return emptyList()

    fun extractFromModules(arr: JsonArray?): List<JsonObject> {
      if (arr == null) return emptyList()
      return arr.flatMap { mod ->
        val obj = mod.asJsonObjectOrNull() ?: return@flatMap emptyList()
        val list = obj["list"].asJsonArrayOrNull() ?: return@flatMap emptyList()
        list.mapNotNull { it as? JsonObject }
      }
    }

    return extractFromModules(data["room_list"].asJsonArrayOrNull())
  }

  suspend fun fetchLiveList(
    parentAreaId: Int,
    areaId: Int,
    page: Int,
    pageSize: Int,
  ): List<Streamer> = withContext(Dispatchers.IO) {
    val rooms: List<JsonObject> = suspendRunCatching {
      if (parentAreaId == 0 && areaId == 0) {
        fetchHotIndexList(page = page, pageSize = pageSize)
      } else {
        fetchSecondList(parentAreaId = parentAreaId, areaId = areaId, page = page)
      }
    }.onFailure { err ->
      AppLog.w("CatTV-Bilibili", "fetchLiveList failed parent=$parentAreaId area=$areaId page=$page: ${err.message}")
    }.getOrElse { emptyList() }

    rooms.mapNotNull { r ->
      val roomId =
        (r["roomid"].asLongOrNull() ?: r["room_id"].asLongOrNull() ?: r["roomId"].asLongOrNull())
          ?.toString()
          .orEmpty()
      if (roomId.isBlank()) return@mapNotNull null
      val name = r["uname"].asStringOrNull()?.trim().orEmpty()
      val title = r["title"].asStringOrNull()?.trim().orEmpty()
      val cover = normalizeHttpUrl(
        r["user_cover"].asStringOrNull()
          ?: r["cover"].asStringOrNull()
          ?: r["keyframe"].asStringOrNull(),
      )
      val avatar = normalizeHttpUrl(r["face"].asStringOrNull())

      val liveStatus = r["live_status"].asLongOrNull() ?: r["liveStatus"].asLongOrNull()
      val isLive = liveStatus?.let { it == 1L } ?: true
      if (!isLive) return@mapNotNull null

      val watchedObj = r["watched_show"].asJsonObjectOrNull()
      val watchedNum = watchedObj?.get("num").asStringOrNull()?.trim()
        ?: watchedObj?.get("num").asLongOrNull()?.toString()
      val online = r["online"].asLongOrNull() ?: 0L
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
