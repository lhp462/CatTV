package cattv.platform.douyu

import cattv.util.sanitizeRoomIdSegment
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class DouyuCate3DirectoryApi(
  private val client: HttpClient,
) {
  suspend fun fetchMixListV1(
    cate3Id: String,
    page: Int,
    limit: Int,
  ): DouyuMixListV1Response {
    val safeCate3Id = sanitizeRoomIdSegment(cate3Id)
    if (safeCate3Id.isEmpty()) return DouyuMixListV1Response()
    val currentPage = if (page <= 0) 1 else page
    val path = "https://www.douyu.com/gapi/rkc/directory/mixListV1/3_${safeCate3Id}/$currentPage"
    val url = URLBuilder(path).apply { parameters.append("limit", limit.coerceAtLeast(1).toString()) }.buildString()
    val resp = client.get(url)
    if (!resp.status.isSuccess()) return DouyuMixListV1Response(code = resp.status.value)
    return resp.body()
  }
}

@Serializable
data class DouyuMixListV1Response(
  val code: Int = -1,
  val msg: String? = null,
  val data: DouyuMixListV1Data? = null,
)

@Serializable
data class DouyuMixListV1Data(
  @SerialName("rl") val rl: List<DouyuMixListV1Streamer> = emptyList(),
)

@Serializable
data class DouyuMixListV1Streamer(
  val rid: Long = 0L,
  @SerialName("rn") val rn: String = "",
  @SerialName("nn") val nn: String = "",
  @SerialName("av") val av: String = "",
  @SerialName("ol") val ol: Long = 0,
  @SerialName("rs16") val rs16: String = "",
  @SerialName("type") val type: Int? = null,
)


