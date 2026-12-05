package cattv.ui.components

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter

@Composable
fun LazyGridLoadMoreEffect(
  gridState: LazyGridState,
  enabled: Boolean,
  itemCount: Int,
  buffer: Int = 4,
  onLoadMore: suspend () -> Unit,
) {
  val enabledState = rememberUpdatedState(enabled)
  val itemCountState = rememberUpdatedState(itemCount)
  val bufferState = rememberUpdatedState(buffer)
  val onLoadMoreState = rememberUpdatedState(onLoadMore)

  LaunchedEffect(gridState) {
    snapshotFlow {
      val count = itemCountState.value
      if (!enabledState.value || count <= 0) {
        0
      } else {
        val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
        val canScrollForward = gridState.canScrollForward
        val threshold = (count - bufferState.value).coerceAtLeast(0)
        if ((lastVisible >= threshold) || !canScrollForward) count else 0
      }
    }
      .distinctUntilChanged()
      .filter { it > 0 }
      .collect {
        if (enabledState.value) onLoadMoreState.value()
      }
  }
}
