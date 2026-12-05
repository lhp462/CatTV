package cattv.repo.android

import android.content.Context
import android.os.SystemClock
import cattv.util.AppLog
import cattv.model.Platform
import cattv.model.Streamer
import cattv.net.createHttpClient
import cattv.platform.bilibili.BilibiliAuthApiAndroid
import cattv.platform.bilibili.BilibiliCookieStoreAndroid
import cattv.platform.bilibili.BilibiliDanmakuClientAndroid
import cattv.platform.bilibili.BilibiliLiveListApiAndroid
import cattv.platform.bilibili.BilibiliSearchApiAndroid
import cattv.platform.bilibili.BilibiliStreamUrlResolverAndroid
import cattv.platform.bilibili.BilibiliWbiSigner
import cattv.platform.douyin.DouyinWebApiAndroid
import cattv.platform.douyin.DouyinDanmakuClientAndroid
import cattv.platform.douyu.DouyuAuthApiAndroid
import cattv.platform.douyu.DouyuCate2DirectoryApi
import cattv.platform.douyu.DouyuCate3DirectoryApi
import cattv.platform.douyu.DouyuCategoriesApi
import cattv.platform.douyu.DouyuCookieStoreAndroid
import cattv.platform.douyu.DouyuDanmakuClientAndroid
import cattv.platform.douyu.DouyuSearchApiAndroid
import cattv.platform.douyu.DouyuThreeCateApi
import cattv.platform.douyu.DouyuStreamUrlResolverAndroid
import cattv.platform.huya.HuyaDanmakuClientAndroid
import cattv.platform.huya.HuyaLiveListApiAndroid
import cattv.platform.huya.HuyaSearchApiAndroid
import cattv.platform.huya.HuyaStreamUrlResolverAndroid
import cattv.repo.BilibiliCate1
import cattv.repo.BilibiliCate2
import cattv.repo.BilibiliQrCode
import cattv.repo.BilibiliQrPollResult
import cattv.repo.DouyinCate1
import cattv.repo.DouyinCate2
import cattv.repo.DouyuCate1
import cattv.repo.DouyuCate2
import cattv.repo.DouyuCate3
import cattv.repo.DouyuCategories
import cattv.repo.DouyuPlayInfo
import cattv.repo.DouyuQrCode
import cattv.repo.DouyuQrPollResult
import cattv.repo.CatTvRepository
import cattv.repo.DanmakuMessage
import cattv.repo.HuyaCate1
import cattv.repo.HuyaCate2
import cattv.repo.PagedResult
import cattv.util.asIntOrNull
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import cattv.util.formatViewerCountWanIfNeeded
import cattv.util.normalizeHttpUrl
import cattv.util.sanitizeRoomIdSegment
import cattv.util.suspendRunCatching
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

class AndroidCatTvRepository(
  private val appContext: Context,
) : CatTvRepository, Closeable {
  private companion object {
    const val DOUYU_CATE_CACHE_TTL_MS = 15 * 60_000L
    const val DOUYU_CATE3_CACHE_TTL_MS = 15 * 60_000L
    const val DOUYU_CATE3_CACHE_MAX_ENTRIES = 64
  }

  private data class CachedDouyuCate3(
    val items: List<DouyuCate3>,
    val cachedAtElapsedMs: Long,
  )

  private data class CachedDouyuCategories(
    val categories: DouyuCategories,
    val cachedAtElapsedMs: Long,
  )

  private val client by lazy { createHttpClient() }
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  private val douyuCategoriesApi by lazy { DouyuCategoriesApi(client) }
  private val douyuThreeCateApi by lazy { DouyuThreeCateApi(client) }
  private val douyuCate2DirectoryApi by lazy { DouyuCate2DirectoryApi(client) }
  private val douyuCate3DirectoryApi by lazy { DouyuCate3DirectoryApi(client) }

  @Volatile private var cachedHuyaCategories: List<HuyaCate1>? = null
  @Volatile private var cachedBilibiliCategories: List<BilibiliCate1>? = null
  @Volatile private var cachedDouyinCategories: List<DouyinCate1>? = null
  @Volatile private var cachedDouyuCategories: CachedDouyuCategories? = null
  private val douyuCateMutex = Mutex()
  private val cachedDouyuThreeCate = ConcurrentHashMap<String, CachedDouyuCate3>()

  private val douyuCookieStore by lazy { DouyuCookieStoreAndroid(appContext) }
  private val douyuStreamResolverLazy = lazy {
    DouyuStreamUrlResolverAndroid(
      appContext = appContext,
      client = client,
      cookieProvider = { douyuCookieStore.getCookie() },
      didProvider = { douyuCookieStore.extractDid() },
    )
  }
  private val douyuStreamResolver by douyuStreamResolverLazy
  private val douyuAuthApi by lazy {
    DouyuAuthApiAndroid(
      cookieStore = douyuCookieStore,
      onSessionUpdated = {
        if (douyuStreamResolverLazy.isInitialized()) {
          douyuStreamResolver.clearSessionCache()
        }
      },
    )
  }
  private val douyuDanmakuClient by lazy {
    DouyuDanmakuClientAndroid(
      realRoomIdResolver = { roomId -> douyuStreamResolver.resolveRealRoomId(roomId) },
    )
  }
  private val douyuSearchApi by lazy { DouyuSearchApiAndroid(client) }

  private val huyaLiveListApi by lazy { HuyaLiveListApiAndroid(client) }
  private val huyaStreamResolver by lazy { HuyaStreamUrlResolverAndroid(client) }
  private val huyaDanmakuClient by lazy { HuyaDanmakuClientAndroid() }
  private val huyaSearchApi by lazy { HuyaSearchApiAndroid(client) }

  private val douyinWebApi by lazy { DouyinWebApiAndroid(client) }
  private val douyinDanmakuClientLazy = lazy { DouyinDanmakuClientAndroid(appContext, douyinWebApi) }
  private val douyinDanmakuClient by douyinDanmakuClientLazy

  private val bilibiliCookieStore by lazy { BilibiliCookieStoreAndroid(appContext) }
  private val bilibiliWbiSigner by lazy { BilibiliWbiSigner(client) }
  private val bilibiliAuthApi by lazy { BilibiliAuthApiAndroid(client, bilibiliCookieStore) }
  private val bilibiliLiveListApi by lazy {
    BilibiliLiveListApiAndroid(
      client = client,
      cookieProvider = { bilibiliCookieStore.getCookie() },
      wbiSigner = bilibiliWbiSigner,
    )
  }
  private val bilibiliStreamResolver by lazy {
    BilibiliStreamUrlResolverAndroid(client) { bilibiliCookieStore.getCookie() }
  }
  private val bilibiliSearchApi by lazy { BilibiliSearchApiAndroid(client, bilibiliCookieStore) }
  private val bilibiliDanmakuClient by lazy {
    BilibiliDanmakuClientAndroid(
      httpClient = client,
      cookieProvider = { bilibiliCookieStore.getCookie() },
      wbiSigner = bilibiliWbiSigner,
    )
  }

  override fun peekCachedHuyaCategories(): List<HuyaCate1>? =
    cachedHuyaCategories?.takeIf { it.isNotEmpty() }

  override fun peekCachedBilibiliCategories(): List<BilibiliCate1>? =
    cachedBilibiliCategories?.takeIf { it.isNotEmpty() }

  override fun peekCachedDouyinCategories(): List<DouyinCate1>? =
    cachedDouyinCategories?.takeIf { it.isNotEmpty() }

  override fun peekCachedDouyuCategories(): DouyuCategories? {
    val entry = cachedDouyuCategories ?: return null
    val now = SystemClock.elapsedRealtime()
    if (now - entry.cachedAtElapsedMs > DOUYU_CATE_CACHE_TTL_MS) return null
    return entry.categories.takeIf { it.cate1List.isNotEmpty() }
  }

  override fun peekCachedDouyuThreeCate(cate2Id: String): List<DouyuCate3>? {
    val key = cate2Id.trim()
    if (key.isEmpty()) return null
    val entry = cachedDouyuThreeCate[key] ?: return null
    val now = SystemClock.elapsedRealtime()
    if (now - entry.cachedAtElapsedMs > DOUYU_CATE3_CACHE_TTL_MS) {
      cachedDouyuThreeCate.remove(key, entry)
      return null
    }
    return entry.items.takeIf { it.isNotEmpty() }
  }

  override fun trimMemory() {
    if (douyuStreamResolverLazy.isInitialized()) {
      runCatching { douyuStreamResolver.trimMemory() }
    }
    if (douyinDanmakuClientLazy.isInitialized()) {
      runCatching { douyinDanmakuClient.trimMemory() }
    }
  }

  override fun close() {
    if (douyuStreamResolverLazy.isInitialized()) {
      runCatching { douyuStreamResolver.close() }
    }
    if (douyinDanmakuClientLazy.isInitialized()) {
      runCatching { douyinDanmakuClient.close() }
    }
    // Do NOT call client.close(): client uses Ktor OkHttp engine backed by SharedOkHttp.baseClient,
    // and closing it shuts down the process-wide OkHttp Dispatcher (KTOR-9391).
    cachedHuyaCategories = null
    cachedBilibiliCategories = null
    cachedDouyinCategories = null
    cachedDouyuCategories = null
    cachedDouyuThreeCate.clear()
  }

  private fun readAssetText(path: String): String {
    return appContext.assets.open(path).bufferedReader().use { it.readText() }
  }

  override suspend fun searchAnchors(platform: Platform, keyword: String): List<Streamer> {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty()) return emptyList()
    return when (platform) {
      Platform.Douyu -> suspendRunCatching { douyuSearchApi.searchAnchors(trimmed) }.getOrElse { emptyList() }
      Platform.Huya -> suspendRunCatching { huyaSearchApi.searchAnchors(trimmed) }.getOrElse { emptyList() }
      Platform.Bilibili -> suspendRunCatching { bilibiliSearchApi.searchRooms(trimmed) }.getOrElse { emptyList() }
      Platform.Douyin -> suspendRunCatching {
        val info = douyinWebApi.fetchRoomEnter(trimmed)
        val title = info.title?.trim().orEmpty().ifBlank { "直播中" }
        val name = info.anchorName?.trim().orEmpty().ifBlank { "抖音主播" }
        val isLive = info.hasPlayableStream
        listOf(
          Streamer(
            platform = Platform.Douyin,
            roomId = trimmed,
            name = name,
            title = title,
            viewerText = "",
            avatarUrl = normalizeHttpUrl(info.avatarUrl),
            coverUrl = null,
            isLive = isLive,
          ),
        )
      }.getOrElse { emptyList() }
      else -> emptyList()
    }
  }

  override suspend fun fetchLiveStatus(streamer: Streamer): Boolean? {
    return when (streamer.platform) {
      Platform.Douyu -> suspendRunCatching { douyuStreamResolver.isLive(streamer.roomId) }.getOrNull()
      Platform.Huya -> suspendRunCatching { huyaStreamResolver.isLive(streamer.roomId) }.getOrNull()
      Platform.Douyin -> suspendRunCatching {
        val info = douyinWebApi.fetchRoomEnter(streamer.roomId)
        info.hasPlayableStream
      }.getOrNull()
      Platform.Bilibili -> suspendRunCatching { fetchBilibiliLiveStatus(streamer.roomId) }.getOrNull()
      else -> null
    }
  }

  override suspend fun fetchFollowedStreamerSnapshot(streamer: Streamer): Streamer? {
    val roomId = streamer.roomId.trim()
    if (roomId.isBlank()) return null

    return when (streamer.platform) {
      Platform.Douyu -> suspendRunCatching {
        val info = fetchDouyuFollowInfo(roomId)
        streamer.copy(
          name = info.name ?: streamer.name,
          title = info.title ?: streamer.title,
          viewerText = info.viewerText ?: streamer.viewerText,
          avatarUrl = info.avatarUrl ?: streamer.avatarUrl,
          coverUrl = info.coverUrl ?: streamer.coverUrl,
          isLive = info.isLive ?: streamer.isLive,
        )
      }.getOrNull()

      Platform.Huya -> suspendRunCatching {
        val info = fetchHuyaFollowInfo(roomId)
        streamer.copy(
          name = info.name ?: streamer.name,
          title = info.title ?: streamer.title,
          viewerText = info.viewerText ?: streamer.viewerText,
          avatarUrl = info.avatarUrl ?: streamer.avatarUrl,
          coverUrl = info.coverUrl ?: streamer.coverUrl,
          isLive = info.isLive ?: streamer.isLive,
        )
      }.getOrNull()

      Platform.Bilibili -> suspendRunCatching {
        val info = fetchBilibiliFollowInfo(roomId)
        streamer.copy(
          name = info.name ?: streamer.name,
          title = info.title ?: streamer.title,
          viewerText = info.viewerText ?: streamer.viewerText,
          avatarUrl = info.avatarUrl ?: streamer.avatarUrl,
          coverUrl = info.coverUrl ?: streamer.coverUrl,
          isLive = info.isLive ?: streamer.isLive,
        )
      }.getOrNull()

      Platform.Douyin -> suspendRunCatching {
        val info = douyinWebApi.fetchRoomEnter(roomId)
        val isLive = info.hasPlayableStream
        streamer.copy(
          name = info.anchorName?.trim()?.ifBlank { null } ?: streamer.name,
          title = info.title?.trim()?.ifBlank { null } ?: streamer.title,
          viewerText = info.viewerCountStr?.trim()?.ifBlank { null } ?: streamer.viewerText,
          avatarUrl = normalizeHttpUrl(info.avatarUrl) ?: streamer.avatarUrl,
          coverUrl = normalizeHttpUrl(info.coverUrl) ?: streamer.coverUrl,
          isLive = isLive,
        )
      }.getOrNull()

      else -> null
    }
  }

  private data class FollowInfo(
    val name: String?,
    val title: String?,
    val viewerText: String?,
    val avatarUrl: String?,
    val coverUrl: String?,
    val isLive: Boolean?,
  )

  private suspend fun fetchDouyuFollowInfo(roomId: String): FollowInfo = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) return@withContext FollowInfo(null, null, null, null, null, null)
    val url = "https://www.douyu.com/betard/$safeRoomId"
    val httpResp = client.get(url) {
      headers {
        append("Accept", "application/json, text/plain, */*")
        append("Accept-Language", "zh-CN,zh;q=0.9")
        append("Cache-Control", "no-cache")
        append("Pragma", "no-cache")
        append("Referer", "https://www.douyu.com/$safeRoomId")
        append(
          "User-Agent",
          "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36",
        )
      }
    }
    if (!httpResp.status.isSuccess()) return@withContext FollowInfo(null, null, null, null, null, null)
    val text = httpResp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull()
      ?: return@withContext FollowInfo(null, null, null, null, null, null)
    val dataObj = root["data"].asJsonObjectOrNull()
    val roomObj = dataObj?.get("room").asJsonObjectOrNull()
      ?: root["room"].asJsonObjectOrNull()
      ?: dataObj
      ?: root

    val title = roomObj["room_name"].asStringOrNull()?.trim()?.ifBlank { null }
    val name = roomObj["nickname"].asStringOrNull()?.trim()?.ifBlank { null }
    val avatar = normalizeHttpUrl(
      roomObj["avatar_mid"].asStringOrNull()
        ?: roomObj["avatarMid"].asStringOrNull()
        ?: roomObj["avatar"].asStringOrNull(),
    )

    fun normalizeDouyuCover(raw: String?): String? {
      val v = raw?.trim().orEmpty()
      if (v.isBlank()) return null
      return when {
        v.startsWith("http://") || v.startsWith("https://") -> v
        v.startsWith("//") -> "https:$v"
        v.startsWith("/") -> "https://rpic.douyucdn.cn$v"
        else -> "https://rpic.douyucdn.cn/$v"
      }
    }

    // `room_src` is often a relative path like `asrpic/...` which won't render if used directly.
    // Prefer absolute keys first (`coverSrc` / `room_pic`), then normalize `room_src` as rpic CDN path.
    val cover = normalizeDouyuCover(
      roomObj["coverSrc"].asStringOrNull()
        ?: roomObj["room_pic"].asStringOrNull()
        ?: roomObj["roomPic"].asStringOrNull()
        ?: roomObj["room_src"].asStringOrNull()
        ?: roomObj["roomSrc"].asStringOrNull()
        ?: roomObj["room_thumb"].asStringOrNull()
        ?: roomObj["roomThumb"].asStringOrNull(),
    )?.let(::normalizeHttpUrl)

    val showStatus = roomObj["show_status"].asIntOrNull()
    val videoLoop = roomObj["videoLoop"].asIntOrNull()
    val liveStatus: Boolean? = if (showStatus == 1) {
      when (videoLoop) {
        0 -> true
        1 -> false
        else -> null
      }
    } else if (showStatus == 2 || showStatus == 0) {
      false
    } else {
      null
    }
    val isLive = liveStatus ?: suspendRunCatching { douyuStreamResolver.isLive(safeRoomId) }.getOrNull()

    val online = (
      roomObj["iol"].asStringOrNull()
        ?: roomObj["ol"].asStringOrNull()
        ?: roomObj["online"].asStringOrNull()
        ?: roomObj["hn"].asStringOrNull()
    )?.trim()?.ifBlank { null }

    val hot = roomObj["room_biz_all"].asJsonObjectOrNull()?.get("hot").asStringOrNull()?.trim()?.ifBlank { null }
    val viewerText = when {
      online.isNullOrBlank() -> hot
      online == "0" && !hot.isNullOrBlank() -> hot
      else -> online
    }
    FollowInfo(
      name = name,
      title = title,
      viewerText = viewerText?.takeIf { it.isNotBlank() },
      avatarUrl = avatar,
      coverUrl = cover,
      isLive = isLive,
    )
  }

  private suspend fun fetchHuyaFollowInfo(roomId: String): FollowInfo = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) return@withContext FollowInfo(null, null, null, null, null, null)
    val httpResp = client.get("https://mp.huya.com/cache.php") {
      parameter("m", "Live")
      parameter("do", "profileRoom")
      parameter("roomid", safeRoomId)
      headers { append("User-Agent", "Mozilla/5.0") }
    }
    if (!httpResp.status.isSuccess()) return@withContext FollowInfo(null, null, null, null, null, null)
    val text = httpResp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull()
      ?: return@withContext FollowInfo(null, null, null, null, null, null)
    val data = root["data"].asJsonObjectOrNull()
      ?: return@withContext FollowInfo(null, null, null, null, null, null)

    val profile = data["profileInfo"].asJsonObjectOrNull()
    val liveData = data["liveData"].asJsonObjectOrNull()

    val name = profile?.get("nick").asStringOrNull()?.trim()?.ifBlank { null }
    val avatar = normalizeHttpUrl(profile?.get("avatar180").asStringOrNull() ?: liveData?.get("avatar180").asStringOrNull())
    val title = liveData?.get("introduction").asStringOrNull()?.trim()?.ifBlank { null }
    val cover = normalizeHttpUrl(liveData?.get("screenshot").asStringOrNull() ?: liveData?.get("sScreenshot").asStringOrNull())

    val liveStatus = data["liveStatus"].asStringOrNull()?.trim()?.uppercase()
    val isLive = when (liveStatus) {
      "ON" -> true
      "OFF" -> false
      else -> suspendRunCatching { huyaStreamResolver.isLive(safeRoomId) }.getOrNull()
    }

    val totalCount = liveData?.get("totalCount").asLongOrNull()?.toString()
    FollowInfo(
      name = name,
      title = title,
      viewerText = totalCount?.takeIf { it.isNotBlank() },
      avatarUrl = avatar,
      coverUrl = cover,
      isLive = isLive,
    )
  }

  private suspend fun fetchBilibiliFollowInfo(roomId: String): FollowInfo = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) return@withContext FollowInfo(null, null, null, null, null, null)
    val httpResp = client.get("https://api.live.bilibili.com/xlive/web-room/v1/index/getH5InfoByRoom") {
      parameter("room_id", safeRoomId)
      headers {
        append("User-Agent", "Mozilla/5.0")
        append("Referer", "https://live.bilibili.com/")
      }
    }
    if (!httpResp.status.isSuccess()) return@withContext FollowInfo(null, null, null, null, null, null)
    val text = httpResp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull()
      ?: return@withContext FollowInfo(null, null, null, null, null, null)
    val data = root["data"].asJsonObjectOrNull()
      ?: return@withContext FollowInfo(null, null, null, null, null, null)
    val roomInfo = data["room_info"].asJsonObjectOrNull()
    val anchorBase = data["anchor_info"].asJsonObjectOrNull()?.get("base_info").asJsonObjectOrNull()

    val title = roomInfo?.get("title").asStringOrNull()?.trim()?.ifBlank { null }
    val name = anchorBase?.get("uname").asStringOrNull()?.trim()?.ifBlank { null }
    val avatar = normalizeHttpUrl(anchorBase?.get("face").asStringOrNull())
    val cover = normalizeHttpUrl(
      roomInfo?.get("keyframe").asStringOrNull()
        ?: roomInfo?.get("cover").asStringOrNull()
        ?: roomInfo?.get("user_cover").asStringOrNull(),
    )

    val liveStatus = roomInfo?.get("live_status").asIntOrNull()
    val isLive = liveStatus?.let { it == 1 }
    val online = roomInfo?.get("online").asLongOrNull()?.toString()

    FollowInfo(
      name = name,
      title = title,
      viewerText = online?.takeIf { it.isNotBlank() },
      avatarUrl = avatar,
      coverUrl = cover,
      isLive = isLive,
    )
  }

  private suspend fun fetchBilibiliLiveStatus(roomId: String): Boolean = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) return@withContext false
    val httpResp = client.get("https://api.live.bilibili.com/room/v1/Room/get_info") {
      parameter("room_id", safeRoomId)
    }
    if (!httpResp.status.isSuccess()) return@withContext false
    val text = httpResp.bodyAsText()
    val obj = json.parseToJsonElement(text).asJsonObjectOrNull() ?: return@withContext false
    val data = obj["data"].asJsonObjectOrNull() ?: return@withContext false
    val status = data["live_status"].asIntOrNull() ?: 0
    status == 1
  }

  override suspend fun fetchHuyaCategories(): List<HuyaCate1> {
    cachedHuyaCategories?.takeIf { it.isNotEmpty() }?.let { return it }
    return withContext(Dispatchers.IO) {
      suspendRunCatching {
        val text = readAssetText("categories/huya_categories.json")
        val root = json.parseToJsonElement(text)
        val arr = root as? JsonArray ?: return@suspendRunCatching emptyList()
        arr.mapNotNull { c1El ->
          val obj = c1El.asJsonObjectOrNull() ?: return@mapNotNull null
          val name = obj["title"].asStringOrNull()?.trim().orEmpty()
          if (name.isBlank()) return@mapNotNull null
          val href = obj["href"].asStringOrNull()
          val sub = obj["subcategories"].asJsonArrayOrNull().orEmpty().mapNotNull { c2El ->
            val c2Obj = c2El.asJsonObjectOrNull() ?: return@mapNotNull null
            val gid = c2Obj["id"].asStringOrNull()?.trim().orEmpty()
            val c2Name = c2Obj["title"].asStringOrNull()?.trim().orEmpty()
            if (gid.isBlank() || c2Name.isBlank()) return@mapNotNull null
            HuyaCate2(
              gid = gid,
              name = c2Name,
              href = c2Obj["href"].asStringOrNull(),
            )
          }
          HuyaCate1(name = name, href = href, cate2List = sub)
        }.filter { it.cate2List.isNotEmpty() }
          .also { if (it.isNotEmpty()) cachedHuyaCategories = it }
      }.getOrElse { err ->
        AppLog.w("CatTV-Repo", "fetchHuyaCategories failed", err)
        emptyList()
      }
    }
  }

  override suspend fun fetchBilibiliCategories(): List<BilibiliCate1> {
    cachedBilibiliCategories?.takeIf { it.isNotEmpty() }?.let { return it }
    return withContext(Dispatchers.IO) {
      suspendRunCatching {
        val text = readAssetText("categories/bilibili_categories.json")
        val root = json.parseToJsonElement(text)
        val arr = root as? JsonArray ?: return@suspendRunCatching emptyList()

        val list = arr.mapNotNull { c1El ->
          val obj = c1El.asJsonObjectOrNull() ?: return@mapNotNull null
          val parentId = obj["id"].asIntOrNull() ?: return@mapNotNull null
          val name = obj["title"].asStringOrNull()?.trim().orEmpty()
          if (name.isBlank()) return@mapNotNull null
          val href = obj["href"].asStringOrNull()
          val sub = obj["subcategories"].asJsonArrayOrNull().orEmpty().mapNotNull { c2El ->
            val c2Obj = c2El.asJsonObjectOrNull() ?: return@mapNotNull null
            val areaId = c2Obj["id"].asIntOrNull() ?: return@mapNotNull null
            val c2Name = c2Obj["title"].asStringOrNull()?.trim().orEmpty()
            if (c2Name.isBlank()) return@mapNotNull null
            BilibiliCate2(
              areaId = areaId,
              parentAreaId = c2Obj["parent_id"].asIntOrNull() ?: parentId,
              name = c2Name,
              href = c2Obj["href"].asStringOrNull(),
            )
          }
          BilibiliCate1(parentAreaId = parentId, name = name, href = href, cate2List = sub)
        }.filter { it.cate2List.isNotEmpty() }
        if (list.isNotEmpty()) cachedBilibiliCategories = list
        list
      }.getOrElse { err ->
        AppLog.w("CatTV-Repo", "fetchBilibiliCategories failed", err)
        emptyList()
      }
    }
  }

  override suspend fun fetchDouyinCategories(): List<DouyinCate1> {
    cachedDouyinCategories?.takeIf { it.isNotEmpty() }?.let { return it }
    return withContext(Dispatchers.IO) {
      suspendRunCatching {
        val text = readAssetText("categories/douyin_categories.json")
        val root = json.parseToJsonElement(text)
        val arr = root as? JsonArray ?: return@suspendRunCatching emptyList()

        fun parseHrefToPartition(href: String): Pair<String, String>? {
          val parts = href.split("_")
          if (parts.size < 2) return null
          val partition = parts.last().trim()
          val partitionType = parts[parts.size - 2].trim()
          if (partition.isEmpty() || partitionType.isEmpty()) return null
          if (partition.toLongOrNull() == null || partitionType.toLongOrNull() == null) return null
          return partition to partitionType
        }

        arr.mapNotNull { c1El ->
          val obj = c1El.asJsonObjectOrNull() ?: return@mapNotNull null
          val name = obj["title"].asStringOrNull()?.trim().orEmpty()
          if (name.isBlank()) return@mapNotNull null
          val href = obj["href"].asStringOrNull()
          val sub = obj["subcategories"].asJsonArrayOrNull().orEmpty().mapNotNull { c2El ->
            val c2Obj = c2El.asJsonObjectOrNull() ?: return@mapNotNull null
            val c2Name = c2Obj["title"].asStringOrNull()?.trim().orEmpty()
            val c2Href = c2Obj["href"].asStringOrNull()?.trim().orEmpty()
            if (c2Name.isBlank() || c2Href.isBlank()) return@mapNotNull null
            val parsed = parseHrefToPartition(c2Href) ?: return@mapNotNull null
            DouyinCate2(
              partition = parsed.first,
              partitionType = parsed.second,
              name = c2Name,
              href = c2Href,
            )
          }
          DouyinCate1(name = name, href = href, cate2List = sub)
        }.filter { it.cate2List.isNotEmpty() }
          .also { if (it.isNotEmpty()) cachedDouyinCategories = it }
      }.getOrElse { err ->
        AppLog.w("CatTV-Repo", "fetchDouyinCategories failed", err)
        emptyList()
      }
    }
  }

  override suspend fun fetchDouyuCategories(): DouyuCategories {
    val now = SystemClock.elapsedRealtime()
    cachedDouyuCategories?.takeIf {
      it.categories.cate1List.isNotEmpty() && now - it.cachedAtElapsedMs <= DOUYU_CATE_CACHE_TTL_MS
    }?.let { return it.categories }

    return withContext(Dispatchers.IO) {
      douyuCateMutex.withLock {
        val currentNow = SystemClock.elapsedRealtime()
        cachedDouyuCategories?.takeIf {
          it.categories.cate1List.isNotEmpty() && currentNow - it.cachedAtElapsedMs <= DOUYU_CATE_CACHE_TTL_MS
        }?.let { return@withLock it.categories }

        suspendRunCatching {
          val resp = douyuCategoriesApi.fetchCateList()
          if (resp.code != 0) {
            AppLog.e("CatTV-Douyu", "fetchDouyuCategories bad code=${resp.code}")
            return@suspendRunCatching cachedDouyuCategories?.categories ?: DouyuCategories(emptyList())
          }
          val data = resp.data ?: run {
            AppLog.e("CatTV-Douyu", "fetchDouyuCategories missing data")
            return@suspendRunCatching cachedDouyuCategories?.categories ?: DouyuCategories(emptyList())
          }

          val cate2ByCate1 = data.cate2Info.groupBy { it.cate1Id }
          val cate1List = data.cate1Info.map { c1 ->
            val rawC2 = cate2ByCate1[c1.cate1Id].orEmpty()
            val c2List = rawC2.map { c2 ->
              DouyuCate2(
                id = c2.cate2Id.toString(),
                name = c2.cate2Name,
                shortName = c2.shortName,
                iconUrl = c2.icon,
              )
            }.toMutableList()

            // 与桌面端保持一致：娱乐天地(cate1Id=2) 下补充“一起看”（若服务端未返回 id=208）
            if (c1.cate1Id == 2 && c2List.none { it.id == "208" }) {
              c2List.add(
                DouyuCate2(
                  id = "208",
                  name = "一起看",
                  shortName = "yqk",
                  iconUrl = "https://sta-op.douyucdn.cn/dycatr/7c723d30bfb4399be7592c9fa12026e3.png",
                ),
              )
            }

            DouyuCate1(
              id = c1.cate1Id.toString(),
              name = c1.cate1Name,
              cate2List = c2List,
            )
          }

          DouyuCategories(cate1List = cate1List).also {
            if (it.cate1List.isNotEmpty()) {
              cachedDouyuCategories = CachedDouyuCategories(
                categories = it,
                cachedAtElapsedMs = SystemClock.elapsedRealtime(),
              )
            }
          }
        }.getOrElse { err ->
          AppLog.e("CatTV-Douyu", "fetchDouyuCategories failed", err)
          cachedDouyuCategories?.categories ?: DouyuCategories(emptyList())
        }
      }
    }
  }

  override suspend fun fetchDouyuThreeCate(cate2Id: String): List<DouyuCate3> {
    val key = cate2Id.trim()
    if (key.isEmpty()) return emptyList()
    val now = SystemClock.elapsedRealtime()
    cachedDouyuThreeCate[key]?.let { entry ->
      if (now - entry.cachedAtElapsedMs <= DOUYU_CATE3_CACHE_TTL_MS && entry.items.isNotEmpty()) {
        return entry.items
      }
      cachedDouyuThreeCate.remove(key, entry)
    }
    return withContext(Dispatchers.IO) {
      suspendRunCatching {
        val resp = douyuThreeCateApi.fetchThreeCate(key)
        if (resp.error != 0) return@suspendRunCatching emptyList()
        resp.data.orEmpty()
          .mapNotNull { raw ->
            val id = raw.id.trim()
            val name = raw.name.trim()
            if (id.isEmpty() || name.isEmpty()) return@mapNotNull null
            DouyuCate3(id = id, name = name, iconUrl = raw.iconResolved)
          }
          .also { items ->
            if (items.isNotEmpty()) {
              val savedAt = SystemClock.elapsedRealtime()
              if (cachedDouyuThreeCate.size >= DOUYU_CATE3_CACHE_MAX_ENTRIES && !cachedDouyuThreeCate.containsKey(key)) {
                cachedDouyuThreeCate.entries.removeIf { savedAt - it.value.cachedAtElapsedMs > DOUYU_CATE3_CACHE_TTL_MS }
                if (cachedDouyuThreeCate.size >= DOUYU_CATE3_CACHE_MAX_ENTRIES) {
                  val oldestKey = cachedDouyuThreeCate.entries.minByOrNull { it.value.cachedAtElapsedMs }?.key
                  if (oldestKey != null) cachedDouyuThreeCate.remove(oldestKey)
                }
              }
              cachedDouyuThreeCate[key] = CachedDouyuCate3(items = items, cachedAtElapsedMs = savedAt)
            }
          }
      }.getOrElse { err ->
        AppLog.w("CatTV-Douyu", "fetchDouyuThreeCate failed cate2Id=$key", err)
        emptyList()
      }
    }
  }

  override suspend fun fetchDouyuLiveListByCate2(cate2Id: String, offset: Int, limit: Int): PagedResult<Streamer> =
    withContext(Dispatchers.IO) {
      suspendRunCatching {
        val safeLimit = limit.coerceAtLeast(1)
        val page = (offset.coerceAtLeast(0) / safeLimit) + 1
        val resp = douyuCate2DirectoryApi.fetchMixListV1(cate2Id = cate2Id, page = page, limit = safeLimit)
        if (resp.code != 0) return@suspendRunCatching PagedResult(emptyList(), total = null)
        val data = resp.data ?: return@suspendRunCatching PagedResult(emptyList(), total = null)
        val items = data.rl.mapNotNull { s ->
          if (s.rid <= 0L) return@mapNotNull null
          Streamer(
            platform = Platform.Douyu,
            roomId = s.rid.toString(),
            name = s.nn,
            title = s.rn,
            viewerText = formatViewerCountWanIfNeeded(s.ol.toString()),
            avatarUrl = normalizeHttpUrl(s.av.ifBlank { null }),
            coverUrl = normalizeHttpUrl(s.rs16.ifBlank { null }),
            isLive = s.type?.let { it == 1 } ?: true,
          )
        }
        PagedResult(items = items, total = null)
      }.getOrElse { err ->
        AppLog.w("CatTV-Douyu", "fetchDouyuLiveListByCate2 failed cate2Id=$cate2Id offset=$offset", err)
        PagedResult(items = emptyList(), total = null)
      }
    }

  override suspend fun fetchDouyuLiveListByCate3(cate3Id: String, page: Int, limit: Int): PagedResult<Streamer> =
    withContext(Dispatchers.IO) {
      suspendRunCatching {
        val safeLimit = limit.coerceAtLeast(1)
        val resp = douyuCate3DirectoryApi.fetchMixListV1(cate3Id = cate3Id, page = page, limit = safeLimit)
        if (resp.code != 0) return@suspendRunCatching PagedResult(emptyList(), total = null)
        val data = resp.data ?: return@suspendRunCatching PagedResult(emptyList(), total = null)
        val items = data.rl.mapNotNull { s ->
          if (s.rid <= 0L) return@mapNotNull null
          Streamer(
            platform = Platform.Douyu,
            roomId = s.rid.toString(),
            name = s.nn,
            title = s.rn,
            viewerText = formatViewerCountWanIfNeeded(s.ol.toString()),
            avatarUrl = normalizeHttpUrl(s.av.ifBlank { null }),
            coverUrl = normalizeHttpUrl(s.rs16.ifBlank { null }),
            isLive = s.type?.let { it == 1 } ?: true,
          )
        }
        PagedResult(items = items, total = null)
      }.getOrElse { err ->
        AppLog.w("CatTV-Douyu", "fetchDouyuLiveListByCate3 failed cate3Id=$cate3Id page=$page", err)
        PagedResult(items = emptyList(), total = null)
      }
    }

  override suspend fun fetchDouyuPlayInfo(roomId: String): DouyuPlayInfo {
    return suspendRunCatching { douyuStreamResolver.fetchPlayInfo(roomId) }
      .onFailure { AppLog.e("CatTV-Douyu", "fetchPlayInfo failed roomId=$roomId", it) }
      .getOrThrow()
  }

  override suspend fun resolveDouyuStreamUrl(roomId: String, quality: String?, cdn: String?): String {
    return resolveDouyuStreamUrl(roomId = roomId, quality = quality, cdn = cdn, forceRefresh = false, preferHevc = true)
  }

  override suspend fun resolveDouyuStreamUrl(
    roomId: String,
    quality: String?,
    cdn: String?,
    forceRefresh: Boolean,
    preferHevc: Boolean,
  ): String {
    return suspendRunCatching {
      douyuStreamResolver.resolve(
        roomId = roomId,
        quality = quality,
        cdn = cdn,
        forceRefresh = forceRefresh,
        preferHevc = preferHevc,
      )
    }
      .onSuccess {
        AppLog.i(
          "CatTV-Douyu",
          "resolved stream url roomId=$roomId quality=$quality cdn=$cdn force=$forceRefresh hevc=$preferHevc url=${it.substringBefore('?')}",
        )
      }
      .onFailure { AppLog.e("CatTV-Douyu", "resolve stream url failed roomId=$roomId quality=$quality cdn=$cdn", it) }
      .getOrThrow()
  }

  override fun observeDouyuDanmaku(roomId: String): Flow<DanmakuMessage> {
    return douyuDanmakuClient.observe(roomId)
  }

  override fun observeHuyaDanmaku(roomId: String): Flow<DanmakuMessage> {
    return huyaDanmakuClient.observe(roomId)
  }

  override fun observeDouyinDanmaku(webRid: String): Flow<DanmakuMessage> {
    return douyinDanmakuClient.observe(webRid)
  }

  override suspend fun fetchHuyaLiveList(gid: String, page: Int, limit: Int): PagedResult<Streamer> {
    return suspendRunCatching {
      val items = huyaLiveListApi.fetchLiveList(gid = gid, page = page, pageSize = limit)
      PagedResult(items = items, total = null)
    }.getOrElse { err ->
      AppLog.w("CatTV-Huya", "fetchHuyaLiveList failed gid=$gid page=$page", err)
      PagedResult(items = emptyList(), total = null)
    }
  }

  override suspend fun resolveHuyaStreamUrl(roomId: String): String {
    return resolveHuyaStreamUrl(roomId = roomId, quality = null, cdn = null)
  }

  override suspend fun resolveHuyaStreamUrl(roomId: String, quality: String?, cdn: String?): String {
    return resolveHuyaStreamUrl(roomId = roomId, quality = quality, cdn = cdn, forceRefresh = false, preferHevc = true)
  }

  override suspend fun resolveHuyaStreamUrl(
    roomId: String,
    quality: String?,
    cdn: String?,
    forceRefresh: Boolean,
    preferHevc: Boolean,
  ): String {
    return suspendRunCatching {
      huyaStreamResolver.resolve(
        roomId = roomId,
        quality = quality,
        cdn = cdn,
        forceRefresh = forceRefresh,
        preferHevc = preferHevc,
      )
    }
      .onFailure { AppLog.e("CatTV-Huya", "resolve stream url failed roomId=$roomId quality=$quality cdn=$cdn", it) }
      .getOrThrow()
  }

  override suspend fun fetchHuyaPlayInfo(roomId: String): DouyuPlayInfo {
    return suspendRunCatching { huyaStreamResolver.fetchPlayInfo(roomId) }
      .onFailure { AppLog.e("CatTV-Huya", "fetchPlayInfo failed roomId=$roomId", it) }
      .getOrElse { DouyuPlayInfo(cdns = emptyList(), variants = emptyList()) }
  }

  override suspend fun fetchDouyinPartitionLiveList(
    partition: String,
    partitionType: String,
    offset: Int,
    limit: Int,
    msToken: String,
  ): PagedResult<Streamer> {
    return suspendRunCatching {
      AppLog.i("CatTV-Douyin", "fetch partition list partition=$partition type=$partitionType offset=$offset limit=$limit")
      val resp = douyinWebApi.fetchPartitionRooms(
        partition = partition,
        partitionType = partitionType,
        offset = offset,
        limit = limit,
        msToken = msToken,
      )
      val items = resp.rooms.map { r ->
        Streamer(
          platform = Platform.Douyin,
          roomId = r.webRid,
          name = r.ownerNickname,
          title = r.title,
          viewerText = formatViewerCountWanIfNeeded(r.userCountStr),
          avatarUrl = normalizeHttpUrl(r.avatarUrl),
          coverUrl = normalizeHttpUrl(r.coverUrl),
          isLive = true,
        )
      }
      AppLog.i("CatTV-Douyin", "fetch partition list ok partition=$partition offset=$offset got=${items.size} hasMore=${resp.hasMore}")
      PagedResult(items = items, total = null)
    }.getOrElse { err ->
      AppLog.e("CatTV-Douyin", "fetch partition live list failed partition=$partition type=$partitionType offset=$offset", err)
      PagedResult(items = emptyList(), total = null)
    }
  }

  override suspend fun resolveDouyinStreamUrl(webRid: String, desiredQuality: String?): String {
    return suspendRunCatching {
      val room = douyinWebApi.fetchRoomEnter(webRid)
      room.roomId?.takeIf { it.isNotBlank() }?.let { roomId ->
        douyinDanmakuClient.prime(webRid = webRid, roomId = roomId, msToken = room.msToken)
      }

      val qNorm = desiredQuality?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
      // Map UI quality codes to Douyin `live_core_sdk_data.stream_data` tier keys & pull_url_map keys
      val sdkPriorityOrder: List<String> = when (qNorm) {
        null, "ORIGIN", "原画" -> listOf("origin", "uhd", "hd", "sd", "ld")
        "FULL_HD1", "UHD", "超清" -> listOf("uhd", "origin", "hd", "sd", "ld")
        "HD1", "HD", "高清" -> listOf("hd", "uhd", "sd", "origin", "ld")
        "SD1", "SD", "标清" -> listOf("sd", "ld", "hd", "uhd", "origin")
        "SD2", "LD", "流畅" -> listOf("ld", "sd", "hd", "uhd", "origin")
        else -> listOf(qNorm.lowercase(), "origin", "uhd", "hd", "sd", "ld")
      }

      val mapPriorityOrder: List<String> = when (qNorm) {
        null, "ORIGIN", "原画" -> listOf("ORIGIN", "FULL_HD1", "HD1", "SD1", "SD2")
        "FULL_HD1", "UHD", "超清" -> listOf("FULL_HD1", "ORIGIN", "HD1", "SD1", "SD2")
        "HD1", "HD", "高清" -> listOf("HD1", "FULL_HD1", "SD1", "ORIGIN", "SD2")
        "SD1", "SD", "标清" -> listOf("SD1", "SD2", "HD1", "FULL_HD1", "ORIGIN")
        "SD2", "LD", "流畅" -> listOf("SD2", "SD1", "HD1", "FULL_HD1", "ORIGIN")
        else -> listOf(qNorm, "ORIGIN", "FULL_HD1", "HD1", "SD1", "SD2")
      }

      // 1. Prefer true `live_core_sdk_data.pull_data.stream_data` (contains real `origin` 1080p60/2K high-bitrate stream!).
      // Prefer HLS first (native Media3 H.265/H.264 support), then FLV (supported via HevcFlvExtractor).
      // On legacy devices without hardware HEVC, prefer H.264 variants first to keep 60fps smooth.
      val hwHevc = cattv.ui.system.DeviceMediaCapabilities.supportsHardwareHevc
      val sdkPasses = if (hwHevc) listOf(false) else listOf(true, false)
      for (skipHevc in sdkPasses) {
        for (tierKey in sdkPriorityOrder) {
          val v = room.sdkStreamVariants[tierKey] ?: continue
          val isHevcVariant = v.vCodec?.lowercase()?.let { "265" in it || "hevc" in it || "hvc" in it } == true
          if (skipHevc && isHevcVariant) continue
          val chosen = v.hlsUrl ?: v.flvUrl ?: v.backupHlsUrl ?: v.backupFlvUrl
          if (!chosen.isNullOrBlank()) {
            AppLog.i(
              "CatTV-Douyin",
              "selected sdk stream_data webRid=$webRid tier=$tierKey codec=${v.vCodec} bitrate=${v.bitrateBps} res=${v.resolution} url=${chosen.substringBefore('?').take(88)}",
            )
            return@suspendRunCatching chosen
          }
        }
      }

      // 2. Fallback to `hls_pull_url_map` and `flv_pull_url` in strict descending quality order (never arbitrary firstOrNull).
      for (key in mapPriorityOrder) {
        room.hlsPullUrlMap[key]?.takeIf { it.isNotBlank() }?.let { chosen ->
          AppLog.i("CatTV-Douyin", "selected hls_pull_url_map webRid=$webRid tier=$key url=${chosen.substringBefore('?').take(88)}")
          return@suspendRunCatching chosen
        }
      }
      for (key in mapPriorityOrder) {
        room.flvPullUrlMap[key]?.takeIf { it.isNotBlank() }?.let { chosen ->
          AppLog.i("CatTV-Douyin", "selected flv_pull_url webRid=$webRid tier=$key url=${chosen.substringBefore('?').take(88)}")
          return@suspendRunCatching chosen
        }
      }

      room.hlsPullUrlMap.values.firstOrNull()
        ?: room.flvPullUrlMap.values.firstOrNull()
        ?: error("未找到抖音播放地址")
    }
      .onFailure { AppLog.e("CatTV-Douyin", "resolve stream url failed webRid=$webRid", it) }
      .getOrThrow()
  }

  override suspend fun fetchBilibiliLiveList(parentAreaId: Int, areaId: Int, page: Int, pageSize: Int): PagedResult<Streamer> {
    return suspendRunCatching {
      val items = bilibiliLiveListApi.fetchLiveList(parentAreaId = parentAreaId, areaId = areaId, page = page, pageSize = pageSize)
      PagedResult(items = items, total = null)
    }.getOrElse { err ->
      AppLog.e("CatTV-Bilibili", "fetch live list failed parent=$parentAreaId area=$areaId page=$page", err)
      PagedResult(items = emptyList(), total = null)
    }
  }

  override suspend fun resolveBilibiliStreamUrl(roomId: String, qn: Int?, preferHevc: Boolean): String {
    return suspendRunCatching { bilibiliStreamResolver.resolve(roomId = roomId, qn = qn, preferHevc = preferHevc) }
      .onFailure { AppLog.e("CatTV-Bilibili", "resolve stream url failed roomId=$roomId", it) }
      .getOrThrow()
  }

  override fun observeBilibiliDanmaku(roomId: String): Flow<DanmakuMessage> = bilibiliDanmakuClient.observe(roomId)

  override suspend fun generateBilibiliQrCode(): BilibiliQrCode {
    return bilibiliAuthApi.generateQrCode()
  }

  override suspend fun pollBilibiliQrCode(qrcodeKey: String): BilibiliQrPollResult {
    return bilibiliAuthApi.pollQrCode(qrcodeKey)
  }

  override suspend fun getBilibiliCookie(): String? = withContext(Dispatchers.IO) {
    bilibiliCookieStore.getCookie()
  }

  override suspend fun isBilibiliLoggedIn(): Boolean = withContext(Dispatchers.IO) {
    bilibiliCookieStore.isLoggedIn()
  }

  override suspend fun mergeBilibiliCookie(cookieHeader: String) {
    withContext(Dispatchers.IO) {
      bilibiliCookieStore.mergeFromCookieHeader(cookieHeader)
    }
  }

  override suspend fun clearBilibiliCookie() {
    withContext(Dispatchers.IO) {
      bilibiliCookieStore.clear()
    }
  }

  override suspend fun generateDouyuQrCode(): DouyuQrCode {
    return douyuAuthApi.generateQrCode()
  }

  override suspend fun pollDouyuQrCode(code: String): DouyuQrPollResult {
    return douyuAuthApi.pollQrCode(code)
  }

  override suspend fun getDouyuCookie(): String? = withContext(Dispatchers.IO) {
    douyuCookieStore.getCookie()
  }

  override suspend fun isDouyuLoggedIn(): Boolean = withContext(Dispatchers.IO) {
    douyuCookieStore.isLoggedIn()
  }

  override suspend fun mergeDouyuCookie(cookieHeader: String) {
    withContext(Dispatchers.IO) {
      douyuCookieStore.mergeFromCookieHeader(cookieHeader)
      if (douyuStreamResolverLazy.isInitialized()) {
        douyuStreamResolver.clearSessionCache()
      }
    }
  }

  override suspend fun clearDouyuCookie() {
    withContext(Dispatchers.IO) {
      douyuCookieStore.clear()
      if (douyuStreamResolverLazy.isInitialized()) {
        douyuStreamResolver.clearSessionCache()
      }
    }
  }
}
