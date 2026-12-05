package cattv.platform.douyin

import android.os.SystemClock
import cattv.util.AppLog
import cattv.util.asIntOrNull
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLQueryComponent
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

class DouyinWebApiAndroid(
  private val client: HttpClient,
) {
  companion object {
    // Offline fallback cookie if dynamic ttwid fetch fails.
    internal const val DEFAULT_COOKIE =
      "ttwid=1%7C2iDIYVmjzMcpZ20fcaFde0VghXAA3NaNXE_SLR68IyE%7C1761045455%7Cab35197d5cfb21df6cbb2fa7ef1c9262206b062c315b9d04da746d0b37dfbc7d"

    // Align UA with the working sample.
    const val DEFAULT_USER_AGENT =
      "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.5845.97 Safari/537.36 Core/1.116.567.400 QQBrowser/19.7.6764.400"

    private const val TTWID_TTL_MS = 6 * 60 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    internal fun extractTtwidPair(setCookies: List<String>): String? {
      for (raw in setCookies) {
        val pair = raw.substringBefore(';').trim()
        if (pair.startsWith("ttwid=", ignoreCase = true) && pair.length > "ttwid=".length) {
          return pair
        }
      }
      return null
    }
  }

  private data class CachedTtwid(
    val cookieHeader: String,
    val fetchedAtElapsedMs: Long,
  )

  private val ttwidMutex = Mutex()
  @Volatile private var cachedTtwid: CachedTtwid? = null
  @Volatile private var lastRefreshFailureElapsedMs: Long = 0L

  internal suspend fun resolveTtwidCookie(forceRefresh: Boolean = false): String = withContext(Dispatchers.IO) {
    val now = SystemClock.elapsedRealtime()
    if (!forceRefresh) {
      cachedTtwid?.takeIf { now - it.fetchedAtElapsedMs < TTWID_TTL_MS }?.let { return@withContext it.cookieHeader }
    } else if (lastRefreshFailureElapsedMs > 0L && now - lastRefreshFailureElapsedMs < 30_000L) {
      return@withContext cachedTtwid?.cookieHeader ?: DEFAULT_COOKIE
    }
    ttwidMutex.withLock {
      val nowLocked = SystemClock.elapsedRealtime()
      if (!forceRefresh) {
        cachedTtwid?.takeIf { nowLocked - it.fetchedAtElapsedMs < TTWID_TTL_MS }?.let { return@withLock it.cookieHeader }
      } else if (lastRefreshFailureElapsedMs > 0L && nowLocked - lastRefreshFailureElapsedMs < 30_000L) {
        return@withLock cachedTtwid?.cookieHeader ?: DEFAULT_COOKIE
      }
      // Stream headers via prepareGet so we read Set-Cookie without buffering the entire homepage HTML into RAM.
      val fresh = suspendRunCatching {
        client.prepareGet("https://live.douyin.com/") {
          headers {
            set("User-Agent", DEFAULT_USER_AGENT)
            set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            set("Accept-Language", "zh-CN,zh;q=0.9")
          }
        }.execute { resp ->
          extractTtwidPair(resp.headers.getAll("Set-Cookie").orEmpty())
        }
      }.getOrNull()

      if (!fresh.isNullOrBlank()) {
        cachedTtwid = CachedTtwid(cookieHeader = fresh, fetchedAtElapsedMs = SystemClock.elapsedRealtime())
        lastRefreshFailureElapsedMs = 0L
        AppLog.i("CatTV-Douyin", "refreshed dynamic ttwid cookie")
        fresh
      } else {
        lastRefreshFailureElapsedMs = SystemClock.elapsedRealtime()
        cachedTtwid?.cookieHeader ?: DEFAULT_COOKIE
      }
    }
  }

  data class PartitionResult(
    val rooms: List<DouyinRoom>,
    val hasMore: Boolean,
  )

  data class DouyinRoom(
    val webRid: String,
    val title: String,
    val ownerNickname: String,
    val coverUrl: String?,
    val avatarUrl: String?,
    val userCountStr: String,
  )

  data class StreamVariant(
    val key: String,
    val hlsUrl: String?,
    val flvUrl: String?,
    val backupHlsUrl: String? = null,
    val backupFlvUrl: String? = null,
    val vCodec: String? = null,
    val bitrateBps: Long = 0L,
    val resolution: String? = null,
  )

  data class EnterRoomResult(
    val title: String?,
    val anchorName: String?,
    val avatarUrl: String?,
    val coverUrl: String?,
    val viewerCountStr: String?,
    val roomId: String?,
    val msToken: String?,
    val hlsPullUrlMap: Map<String, String>,
    val flvPullUrlMap: Map<String, String>,
    val sdkStreamVariants: Map<String, StreamVariant> = emptyMap(),
  ) {
    val hasPlayableStream: Boolean
      get() = sdkStreamVariants.values.any { !it.hlsUrl.isNullOrBlank() || !it.flvUrl.isNullOrBlank() } ||
        hlsPullUrlMap.isNotEmpty() ||
        flvPullUrlMap.isNotEmpty()
  }

  private fun buildQuery(params: List<Pair<String, String>>): String {
    return params.joinToString("&") { (k, v) ->
      "${k.encodeURLQueryComponent()}=${v.encodeURLQueryComponent()}"
    }
  }

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  private fun JsonObject.string(path: List<String>): String? {
    var cur: JsonElement = this
    for (p in path) {
      cur = (cur as? JsonObject)?.get(p) ?: return null
    }
    return cur.stringValueOrNull()
  }

  private fun JsonObject.obj(path: List<String>): JsonObject? {
    var cur: JsonElement = this
    for (p in path) {
      cur = (cur as? JsonObject)?.get(p) ?: return null
    }
    return cur as? JsonObject
  }

  private fun JsonObject.arr(path: List<String>): JsonArray? {
    var cur: JsonElement = this
    for (p in path) {
      cur = (cur as? JsonObject)?.get(p) ?: return null
    }
    return cur as? JsonArray
  }

  /**
   * Parses Douyin's double-encoded `stream_url.live_core_sdk_data.pull_data.stream_data`,
   * which contains the true highest-bitrate `origin` (原画 1080p60/2K) HLS & FLV streams
   * that are typically absent from `hls_pull_url_map`.
   */
  private fun parseLiveCoreSdkStreamData(streamUrl: JsonObject?): Map<String, StreamVariant> {
    val raw = streamUrl?.string(listOf("live_core_sdk_data", "pull_data", "stream_data"))
      ?.trim()
      ?.takeIf { it.isNotBlank() }
      ?: return emptyMap()

    return runCatching {
      val root = json.parseToJsonElement(raw).asJsonObjectOrNull() ?: return emptyMap()
      val dataObj = root["data"] as? JsonObject ?: return emptyMap()
      val out = LinkedHashMap<String, StreamVariant>()
      for ((rawKey, el) in dataObj) {
        val tierObj = el as? JsonObject ?: continue
        val main = tierObj["main"] as? JsonObject ?: continue
        val backup = tierObj["backup"] as? JsonObject
        val hls = main["hls"].stringValueOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val flv = main["flv"].stringValueOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val backupHls = backup?.get("hls").stringValueOrNull()?.trim()?.takeIf { it.isNotBlank() }
        val backupFlv = backup?.get("flv").stringValueOrNull()?.trim()?.takeIf { it.isNotBlank() }
        if (hls == null && flv == null && backupHls == null && backupFlv == null) continue

        var vCodec: String? = null
        var bitrateBps = 0L
        var resolution: String? = null
        val sdkParamsRaw = main["sdk_params"].stringValueOrNull()?.trim()
        if (!sdkParamsRaw.isNullOrBlank()) {
          runCatching {
            val sp = json.parseToJsonElement(sdkParamsRaw).asJsonObjectOrNull() ?: return@runCatching
            vCodec = sp["VCodec"].stringValueOrNull()?.trim()?.takeIf { it.isNotBlank() }
            bitrateBps = sp["vbitrate"].asLongOrNull()
              ?: sp["vbitrate"].stringValueOrNull()?.toLongOrNull()
              ?: 0L
            resolution = sp["resolution"].stringValueOrNull()?.trim()?.takeIf { it.isNotBlank() }
          }
        }

        val normalizedKey = rawKey.trim().lowercase()
        out[normalizedKey] = StreamVariant(
          key = normalizedKey,
          hlsUrl = hls,
          flvUrl = flv,
          backupHlsUrl = backupHls,
          backupFlvUrl = backupFlv,
          vCodec = vCodec,
          bitrateBps = bitrateBps,
          resolution = resolution,
        )
      }
      out
    }.onFailure { err ->
      AppLog.w("CatTV-Douyin", "failed to parse live_core_sdk_data.stream_data: ${err.message}")
    }.getOrDefault(emptyMap())
  }

  private suspend fun requestPartitionJson(url: String, cookie: String): JsonObject? {
    val resp = client.get(url) {
      headers {
        set("User-Agent", DEFAULT_USER_AGENT)
        set("Cookie", cookie)
      }
    }
    if (!resp.status.isSuccess()) return null
    val text = resp.bodyAsText()
    if (text.isBlank()) return null
    return runCatching { json.parseToJsonElement(text).asJsonObjectOrNull() }.getOrNull()
  }

  private suspend fun requestRoomEnterRaw(url: String, webRid: String, cookie: String): Pair<HttpResponse, JsonObject?> {
    // Allow OkHttp transparent gzip decompression (removing Accept-Encoding: identity saves ~4-5x bandwidth).
    val resp = client.get(url) {
      headers {
        set("User-Agent", DEFAULT_USER_AGENT)
        set("Referer", "https://live.douyin.com/$webRid")
        set("Cookie", cookie)
      }
    }
    if (!resp.status.isSuccess()) return resp to null
    val text = resp.bodyAsText()
    val parsed = if (text.isBlank()) null else runCatching { json.parseToJsonElement(text).asJsonObjectOrNull() }.getOrNull()
    return resp to parsed
  }

  suspend fun fetchPartitionRooms(
    partition: String,
    partitionType: String,
    offset: Int,
    limit: Int,
    msToken: String,
  ): PartitionResult = withContext(Dispatchers.IO) {
    val params = listOf(
      "aid" to "6383",
      "app_name" to "douyin_web",
      "live_id" to "1",
      "device_platform" to "web",
      "language" to "zh-CN",
      "enter_from" to "web_homepage_hot",
      "cookie_enabled" to "true",
      "screen_width" to "1920",
      "screen_height" to "1080",
      "browser_language" to "zh-CN",
      "browser_platform" to "Win32",
      "browser_name" to "Chrome",
      "browser_version" to "116.0.0.0",
      "count" to limit.toString(),
      "offset" to offset.toString(),
      "partition" to partition,
      "partition_type" to partitionType,
      "req_from" to "2",
      "msToken" to msToken,
    )
    val query = buildQuery(params)
    val sign = withContext(Dispatchers.Default) { generateABogus(query, DEFAULT_USER_AGENT) }
    val url = "https://live.douyin.com/webcast/web/partition/detail/room/v2/?$query&a_bogus=${sign.encodeURLQueryComponent()}"

    val initialCookie = resolveTtwidCookie(forceRefresh = false)
    var root = requestPartitionJson(url, initialCookie)
    val initialStatus = root?.get("status_code").asIntOrNull() ?: -1
    if (root == null || initialStatus != 0) {
      val refreshedCookie = resolveTtwidCookie(forceRefresh = true)
      if (refreshedCookie != initialCookie) {
        requestPartitionJson(url, refreshedCookie)?.let { root = it }
      }
    }

    val resolvedRoot = root ?: throw IllegalStateException("抖音分区列表接口返回为空或非 JSON")
    val status = resolvedRoot["status_code"].asIntOrNull() ?: -1
    if (status != 0) {
      val msg = resolvedRoot.obj(listOf("data"))?.string(listOf("message"))
      throw IllegalStateException(msg ?: "抖音分区列表接口错误: status_code=$status")
    }

    val wrapper = resolvedRoot["data"].asJsonObjectOrNull() ?: return@withContext PartitionResult(emptyList(), hasMore = false)
    val dataArr = wrapper["data"].asJsonArrayOrNull() ?: return@withContext PartitionResult(emptyList(), hasMore = false)
    val rooms = dataArr.mapNotNull { entry ->
      val obj = entry as? JsonObject ?: return@mapNotNull null
      val webRid = obj["web_rid"].stringValueOrNull()?.trim().orEmpty()
      val room = (obj["room"] as? JsonObject) ?: return@mapNotNull null
      val title = room["title"].stringValueOrNull()?.trim().orEmpty()
      val owner = room.obj(listOf("owner"))
      val ownerNickname = owner?.string(listOf("nickname"))?.trim().orEmpty()
      val coverUrl = room.arr(listOf("cover", "url_list"))?.firstOrNull().stringValueOrNull()
      val avatarUrl = owner?.arr(listOf("avatar_thumb", "url_list"))?.firstOrNull().stringValueOrNull()
      val stats = room.obj(listOf("stats"))
      val userCountStr = (stats?.string(listOf("user_count_str")) ?: stats?.string(listOf("total_user_str"))).orEmpty()

      if (webRid.isBlank()) return@mapNotNull null
      DouyinRoom(
        webRid = webRid,
        title = title.ifBlank { "直播中" },
        ownerNickname = ownerNickname.ifBlank { "抖音主播" },
        coverUrl = coverUrl,
        avatarUrl = avatarUrl,
        userCountStr = userCountStr.ifBlank { "直播中" },
      )
    }

    val apiHasMore = wrapper["has_more"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull }
    val hasMore = apiHasMore ?: (rooms.size == limit)
    PartitionResult(rooms = rooms, hasMore = hasMore)
  }

  suspend fun fetchRoomEnter(webRid: String): EnterRoomResult = withContext(Dispatchers.IO) {
    val params = listOf(
      "aid" to "6383",
      "app_name" to "douyin_web",
      "live_id" to "1",
      "device_platform" to "web",
      "language" to "zh-CN",
      "browser_language" to "zh-CN",
      "browser_platform" to "Win32",
      "browser_name" to "Chrome",
      "browser_version" to "116.0.0.0",
      "web_rid" to webRid,
      "msToken" to "",
    )
    val query = buildQuery(params)
    val sign = withContext(Dispatchers.Default) { generateABogus(query, DEFAULT_USER_AGENT) }
    val url = "https://live.douyin.com/webcast/room/web/enter/?$query&a_bogus=${sign.encodeURLQueryComponent()}"

    val initialCookie = resolveTtwidCookie(forceRefresh = false)
    var (response, root) = requestRoomEnterRaw(url, webRid, initialCookie)
    val initialStatus = root?.get("status_code").asIntOrNull()
    if (root == null || root["data"] == null || (initialStatus != null && initialStatus != 0)) {
      val refreshedCookie = resolveTtwidCookie(forceRefresh = true)
      if (refreshedCookie != initialCookie) {
        val (retryResp, retryRoot) = requestRoomEnterRaw(url, webRid, refreshedCookie)
        if (retryRoot != null) {
          response = retryResp
          root = retryRoot
        }
      }
    }

    val msToken = response.headers["x-ms-token"]?.trim()?.takeIf { it.isNotBlank() }
    val resolvedRoot = root ?: throw IllegalStateException("抖音房间信息返回为空或非 JSON")
    val room = resolvedRoot.arr(listOf("data", "data"))?.firstOrNull().asJsonObjectOrNull()
    val user = resolvedRoot.obj(listOf("data", "user"))
    val anchorName = user?.string(listOf("nickname"))
    val avatarUrl = user?.obj(listOf("avatar_thumb"))?.arr(listOf("url_list"))?.firstOrNull().stringValueOrNull()
    val title = room?.string(listOf("title"))
    val coverUrl = room?.obj(listOf("cover"))?.arr(listOf("url_list"))?.firstOrNull().stringValueOrNull()
    val stats = room?.obj(listOf("stats"))
    val viewerCountStr = (stats?.string(listOf("user_count_str")) ?: stats?.string(listOf("total_user_str")))
    val roomId = room?.get("id_str").stringValueOrNull()
      ?: room?.get("id").stringValueOrNull()

    val streamUrl = room?.obj(listOf("stream_url"))
    val hlsMap = streamUrl?.obj(listOf("hls_pull_url_map"))?.mapValues { it.value.stringValueOrNull().orEmpty() }.orEmpty()
    val flvMap = streamUrl?.obj(listOf("flv_pull_url"))?.mapValues { it.value.stringValueOrNull().orEmpty() }.orEmpty()
    val sdkVariants = parseLiveCoreSdkStreamData(streamUrl)

    EnterRoomResult(
      title = title,
      anchorName = anchorName,
      avatarUrl = avatarUrl,
      coverUrl = coverUrl,
      viewerCountStr = viewerCountStr,
      roomId = roomId,
      msToken = msToken,
      hlsPullUrlMap = hlsMap.filterValues { it.isNotBlank() },
      flvPullUrlMap = flvMap.filterValues { it.isNotBlank() },
      sdkStreamVariants = sdkVariants,
    )
  }
}
