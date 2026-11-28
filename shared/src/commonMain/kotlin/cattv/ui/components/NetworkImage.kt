package cattv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale

/**
 * @param circleCrop crop the decoded bitmap to a circle (cheaper than a clip layer for small avatars).
 */
@Composable
expect fun NetworkImage(
  url: String?,
  contentDescription: String?,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  circleCrop: Boolean = false,
)
