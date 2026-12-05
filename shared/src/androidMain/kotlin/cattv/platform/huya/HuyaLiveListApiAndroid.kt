package cattv.platform.huya

import cattv.model.Platform
import cattv.model.Streamer
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import cattv.util.formatViewerCountWanIfNeeded
import cattv.util.normalizeHttpUrl
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class HuyaLiveListApiAndroid(
  private val client: HttpClient,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  suspend fun fetchLiveList(gid: String, page: Int, pageSize: Int): List<Streamer> = withContext(Dispatchers.IO) {
    val resp = client.get("https://live.huya.com/liveHttpUI/getLiveList") {
      parameter("iGid", gid)
      parameter("iPageNo", page)
      parameter("iPageSize", pageSize)
      headers { set("User-Agent", "Mozilla/5.0") }
    }
    if (!resp.status.isSuccess()) error("虎牙列表请求失败: HTTP ${resp.status.value}")
    val text = resp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull() ?: return@withContext emptyList()
    val vList = (root["vList"] ?: root["data"].asJsonObjectOrNull()?.get("vList")).asJsonArrayOrNull()
      ?: return@withContext emptyList()

    vList.mapNotNull { el ->
      val obj = el.asJsonObjectOrNull() ?: return@mapNotNull null
      val roomId = obj["lProfileRoom"].asLongOrNull()?.toString().orEmpty()
      if (roomId.isBlank()) return@mapNotNull null
      val nickname = obj["sNick"].asStringOrNull().orEmpty()
      val title = obj["sIntroduction"].asStringOrNull().orEmpty()
      val avatar = normalizeHttpUrl(obj["sAvatar180"].asStringOrNull())
      val cover = normalizeHttpUrl(obj["sScreenshot"].asStringOrNull())
      val userCount = obj["lUserCount"].asLongOrNull() ?: 0L
      val viewerStr = formatViewerCountWanIfNeeded(userCount.toString())

      Streamer(
        platform = Platform.Huya,
        roomId = roomId,
        name = nickname.ifBlank { "虎牙主播" },
        title = title.ifBlank { "直播中" },
        viewerText = viewerStr,
        avatarUrl = avatar,
        coverUrl = cover,
        isLive = true,
      )
    }
  }
}
