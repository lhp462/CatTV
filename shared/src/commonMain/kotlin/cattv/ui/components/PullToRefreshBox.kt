package cattv.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import cattv.theme.catTv
import kotlinx.coroutines.yield

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun PullToRefreshBox(
  refreshing: Boolean,
  onRefresh: () -> Unit,
  modifier: Modifier = Modifier,
  content: @Composable BoxScope.() -> Unit,
) {
  val state = rememberPullToRefreshState()
  val latestOnRefresh by rememberUpdatedState(onRefresh)
  val latestRefreshing by rememberUpdatedState(refreshing)

  LaunchedEffect(state.isRefreshing) {
    if (state.isRefreshing && !latestRefreshing) {
      latestOnRefresh()
      // Yield once so snapshot notifications & launched coroutines from onRefresh apply before checking the next frame.
      yield()
      withFrameNanos { }
      if (!latestRefreshing) {
        state.endRefresh()
      }
    }
  }
  LaunchedEffect(refreshing) {
    if (refreshing) {
      if (!state.isRefreshing) state.startRefresh()
    } else {
      if (state.isRefreshing) state.endRefresh()
    }
  }

  val showIndicator by remember(state) {
    derivedStateOf { state.isRefreshing || state.verticalOffset > 0.5f }
  }

  val p = MaterialTheme.catTv
  Box(modifier = modifier.nestedScroll(state.nestedScrollConnection)) {
    content()
    if (showIndicator) {
      PullToRefreshContainer(
        state = state,
        containerColor = p.surfaceRaised,
        contentColor = p.accent,
        modifier = Modifier.align(Alignment.TopCenter),
      )
    }
  }
}
