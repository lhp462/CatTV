package cattv.platform.huya

import cattv.model.Platform
import cattv.model.Streamer
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asJsonPrimitiveOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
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
import kotlinx.serialization.json.booleanOrNull

class HuyaSearchApiAndroid(
  private val client: HttpClient,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  suspend fun searchAnchors(keyword: String, page: Int = 1): List<Streamer> = withContext(Dispatchers.IO) {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty()) return@withContext emptyList()

    val start = ((page - 1).coerceAtLeast(0) * 20).toString()
    val resp = client.get("https://search.cdn.huya.com/") {
      parameter("m", "Search")
      parameter("do", "getSearchContent")
      parameter("q", trimmed)
      parameter("uid", "0")
      parameter("v", "1")
      parameter("typ", "-5")
      parameter("livestate", "0")
      parameter("rows", "20")
      parameter("start", start)
      headers {
        set("User-Agent", "Mozilla/5.0")
        append("Referer", "https://www.huya.com/search/")
        append("Origin", "https://www.huya.com")
        append("Accept", "*/*")
      }
    }
    if (!resp.status.isSuccess()) return@withContext emptyList()
    val text = resp.bodyAsText()

    val root = runCatching { json.parseToJsonElement(text).asJsonObjectOrNull() }.getOrNull()
      ?: return@withContext emptyList()
    val docs = root["response"].asJsonObjectOrNull()
      ?.get("1").asJsonObjectOrNull()
      ?.get("docs").asJsonArrayOrNull()
      ?: return@withContext emptyList()

    docs.mapNotNull { el ->
      val obj = el.asJsonObjectOrNull() ?: return@mapNotNull null
      val roomId = (obj["room_id"].asLongOrNull() ?: obj["room_id"].asStringOrNull()?.toLongOrNull())?.toString().orEmpty()
      if (roomId.isBlank() || roomId == "0") return@mapNotNull null
      val avatar = normalizeHttpUrl(obj["game_avatarUrl180"].asStringOrNull())
      val name = obj["game_nick"].asStringOrNull().orEmpty()
      val title = obj["live_intro"].asStringOrNull().orEmpty()
      val livePrim = obj["gameLiveOn"].asJsonPrimitiveOrNull()
      val live = livePrim?.content?.toBooleanStrictOrNull() ?: livePrim?.booleanOrNull ?: false

      Streamer(
        platform = Platform.Huya,
        roomId = roomId,
        name = name.ifBlank { "虎牙主播" },
        title = title.ifBlank { "暂无标题" },
        viewerText = "",
        avatarUrl = avatar,
        coverUrl = null,
        isLive = live,
      )
    }
  }
}
