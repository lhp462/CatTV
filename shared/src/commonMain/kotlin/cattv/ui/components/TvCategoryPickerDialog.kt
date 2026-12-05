package cattv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cattv.theme.catTv
import cattv.ui.system.LocalIsTv

@Composable
fun TvCategoryPickerDialog(
  title: String,
  items: List<CatalogPillOption>,
  selectedKey: String?,
  onSelect: (String) -> Unit,
  onDismissRequest: () -> Unit,
) {
  val isTv = LocalIsTv
  val selectedIndex = remember(items, selectedKey) {
    items.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
  }
  val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = (selectedIndex - 4).coerceAtLeast(0))
  val firstVisibleIndex by remember { derivedStateOf { gridState.firstVisibleItemIndex } }
  val targetFocusRequester = remember { FocusRequester() }
  val fallbackFocusRequester = remember { FocusRequester() }
  var dialogHasFocus by remember { mutableStateOf(false) }

  LaunchedEffect(items, selectedIndex) {
    if (items.isEmpty()) return@LaunchedEffect
    runCatching {
      gridState.scrollToItem((selectedIndex - 4).coerceAtLeast(0))
    }
    requestFocusWithRetry(
      primary = targetFocusRequester,
      fallback = fallbackFocusRequester,
      hasFocus = { dialogHasFocus },
      maxAttempts = 14,
    )
  }

  Dialog(
    onDismissRequest = onDismissRequest,
    properties = DialogProperties(usePlatformDefaultWidth = false),
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .pointerInput(onDismissRequest) {
          detectTapGestures(onTap = { onDismissRequest() })
        }
        .padding(
          horizontal = if (isTv) 48.dp else 20.dp,
          vertical = if (isTv) 36.dp else 28.dp,
        ),
      contentAlignment = Alignment.Center,
    ) {
      Surface(
        modifier = Modifier
          .widthIn(max = 920.dp)
          .fillMaxWidth()
          .fillMaxHeight(if (isTv) 0.72f else 0.58f)
          .onFocusChanged { dialogHasFocus = it.hasFocus }
          .pointerInput(Unit) {
            detectTapGestures(onTap = { /* consume touch inside dialog card */ })
          },
        shape = RoundedCornerShape(24.dp),
        color = if (MaterialTheme.catTv.isDark) Color(0xFF121722) else MaterialTheme.catTv.surface,
        contentColor = MaterialTheme.catTv.textPrimary,
        border = BorderStroke(1.dp, MaterialTheme.catTv.hairlineStrong),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
      ) {
        Column(modifier = Modifier.fillMaxSize()) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = title,
              style = MaterialTheme.typography.titleLarge,
              color = MaterialTheme.catTv.textPrimary,
            )
            Text(
              text = if (isTv) "共 ${items.size} 个 · 方向键选择 · 返回键关闭" else "点击选择 (${items.size})",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.catTv.textTertiary,
            )
          }

          LazyVerticalGrid(
            modifier = Modifier.fillMaxSize(),
            state = gridState,
            columns = GridCells.Adaptive(if (isTv) 156.dp else 124.dp),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 22.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            itemsIndexed(items, key = { _, it -> it.key }) { index, item ->
              val focusMod = when {
                index == selectedIndex -> Modifier.focusRequester(targetFocusRequester)
                index == firstVisibleIndex -> Modifier.focusRequester(fallbackFocusRequester)
                else -> Modifier
              }
              CategoryPill(
                label = item.label,
                selected = item.key == selectedKey,
                onClick = { onSelect(item.key) },
                modifier = Modifier
                  .fillMaxWidth()
                  .then(focusMod),
              )
            }
          }
        }
      }
    }
  }
}
