package cattv.ui.components

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.lazy.grid.LazyGridState
import cattv.model.Streamer
import cattv.util.normalizeHttpUrl
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import cattv.ui.system.LocalIsTv

@Composable
actual fun NetworkImage(
  url: String?,
  contentDescription: String?,
  modifier: Modifier,
  contentScale: ContentScale,
  circleCrop: Boolean,
  liveCover: Boolean,
) {
  val context = LocalContext.current
  val isTv = LocalIsTv
  // Use GPU clip(CircleShape) instead of Coil's CircleCropTransformation so avatars retain
  // HARDWARE bitmap format and share a single memory-cache entry across cards/headers/dialogs.
  // Rotate live covers independently from long-lived avatar keys without changing signed URLs.
  val bucket = if (!liveCover) null else System.currentTimeMillis() / 300_000L
  val animate = cattv.ui.system.LocalDeviceProfile.current.preferences.animations
  val request = remember(context, url, isTv, bucket, animate) {
    ImageRequest.Builder(context)
      .data(url)
      .apply { if (bucket != null && url != null) diskCacheKey("cover:$bucket:$url").memoryCacheKey("cover:$bucket:$url") }
      .crossfade(!isTv && animate)
      .precision(Precision.INEXACT)
      .build()
  }
  AsyncImage(
    model = request,
    contentDescription = contentDescription,
    modifier = if (circleCrop) modifier.clip(CircleShape) else modifier,
    contentScale = contentScale,
  )
}

@OptIn(coil.annotation.ExperimentalCoilApi::class)
@Composable
actual fun rememberImageCacheClearer(): suspend () -> Boolean {
  val context = LocalContext.current.applicationContext
  return remember(context) {
    suspend {
      kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        cattv.util.suspendRunCatching {
          val loader = coil.Coil.imageLoader(context)
          loader.memoryCache?.clear()
          loader.diskCache?.clear()
        }.isSuccess
      }
    }
  }
}

@Composable
internal actual fun PrefetchCovers(grid: LazyGridState, rooms: List<Streamer>) {
  val device = cattv.ui.system.LocalDeviceProfile.current
  if (!device.isTv || device.lightweight || device.isLowSpecDevice || rooms.isEmpty()) return
  val context = LocalContext.current.applicationContext
  LaunchedEffect(grid, rooms, context) {
    snapshotFlow {
      val visible = grid.layoutInfo.visibleItemsInfo
      val last = visible.lastOrNull()
      if (grid.isScrollInProgress || last == null) null
      else Triple(last.index + 1, last.size.width, visible.count { it.row == last.row })
    }.collectLatest { row ->
      val (start, width, count) = row ?: return@collectLatest
      if (width < 32 || start >= rooms.size) return@collectLatest
      delay(250)
      val loader = coil.Coil.imageLoader(context)
      // Only one speculative request in flight, cancelled immediately on further scrolling.
      for (index in start until minOf(rooms.size, start + minOf(count, 6))) {
        val room = rooms[index]
        if (!room.isLive) continue
        val url = normalizeHttpUrl(room.coverUrl) ?: continue
        val key = "cover:${System.currentTimeMillis() / 300_000L}:$url"
        loader.execute(ImageRequest.Builder(context).data(url).diskCacheKey(key).memoryCacheKey(key)
          .size(width, width * 9 / 16).precision(Precision.INEXACT).build())
      }
    }
  }
}
