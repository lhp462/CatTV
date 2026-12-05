package cattv.platform.douyu

import cattv.util.sanitizeRoomIdSegment
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.URLBuilder
import io.ktor.http.isSuccess

class DouyuCate2DirectoryApi(
  private val client: HttpClient,
) {
  suspend fun fetchMixListV1(
    cate2Id: String,
    page: Int,
    limit: Int,
  ): DouyuMixListV1Response {
    val safeCate2Id = sanitizeRoomIdSegment(cate2Id)
    if (safeCate2Id.isEmpty()) return DouyuMixListV1Response()
    val currentPage = if (page <= 0) 1 else page
    val path = "https://www.douyu.com/gapi/rkc/directory/mixListV1/2_${safeCate2Id}/$currentPage"
    val url = URLBuilder(path).apply { parameters.append("limit", limit.coerceAtLeast(1).toString()) }.buildString()
    val resp = client.get(url)
    if (!resp.status.isSuccess()) return DouyuMixListV1Response(code = resp.status.value)
    return resp.body()
  }
}


