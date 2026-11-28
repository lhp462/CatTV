package cattv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import coil.transform.CircleCropTransformation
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
  val request = remember(context, url, isTv, circleCrop) {
    ImageRequest.Builder(context)
      .data(url)
      .crossfade(!isTv)
      .precision(Precision.INEXACT)
      .apply { if (circleCrop) transformations(CircleCropTransformation()) }
      .build()
  }
  AsyncImage(
    model = request,
    contentDescription = contentDescription,
    modifier = modifier,
    contentScale = contentScale,
  )
}
