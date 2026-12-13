package cattv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale

/**
 * @param liveCover use a short-lived cache key only for changing live thumbnails.
 */
@Composable
expect fun NetworkImage(
  url: String?,
  contentDescription: String?,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  circleCrop: Boolean = false,
  liveCover: Boolean = false,
)

@Composable
expect fun rememberImageCacheClearer(): suspend () -> Boolean

@Composable
internal expect fun PrefetchCovers(
  grid: androidx.compose.foundation.lazy.grid.LazyGridState,
  rooms: List<cattv.model.Streamer>,
)
