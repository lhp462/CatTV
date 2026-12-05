package cattv.ui.components

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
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
) {
  val context = LocalContext.current
  val isTv = LocalIsTv
  // Use GPU clip(CircleShape) instead of Coil's CircleCropTransformation so avatars retain
  // HARDWARE bitmap format and share a single memory-cache entry across cards/headers/dialogs.
  val request = remember(context, url, isTv) {
    ImageRequest.Builder(context)
      .data(url)
      .crossfade(!isTv)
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
