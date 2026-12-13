package cattv.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cattv.model.Platform
import cattv.state.Screen
import cattv.theme.catTv
import cattv.ui.components.tvFocusRing

private val BOTTOM_BAR_PLATFORMS: List<Platform> = Platform.entries.filter { it != Platform.Custom }

/** Mobile glass bottom navigation: hairline top edge, soft accent pill for the active destination. */
@Composable
fun PlatformBottomBar(
  selectedScreen: Screen,
  selectedPlatform: Platform,
  onHomeClick: () -> Unit,
  onPlatformClick: (Platform) -> Unit,
  requestHomeFocusSignal: Int = 0,
  onDockFocusChanged: (Boolean) -> Unit = {},
) {
  val p = MaterialTheme.catTv
  val containerColor = if (p.isDark) Color(0xF20B0E15) else Color(0xF7FFFFFF)
  val barShape = RoundedCornerShape(0.dp)

  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .clip(barShape),
    shape = barShape,
    color = containerColor,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
    border = BorderStroke(1.dp, p.hairline),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .navigationBarsPadding()
        .padding(vertical = 4.dp),
      horizontalArrangement = Arrangement.SpaceAround,
    ) {
      val homeFocusRequester = remember { FocusRequester() }
      LaunchedEffect(requestHomeFocusSignal) {
        if (requestHomeFocusSignal > 0) {
          runCatching { homeFocusRequester.requestFocus() }
        }
      }
      val homeSelected = selectedScreen == Screen.Home
      DockItem(
        selected = homeSelected,
        label = "关注",
        onClick = onHomeClick,
        focusRequester = homeFocusRequester,
        onFocusChanged = onDockFocusChanged,
      ) {
        Icon(
          imageVector = Icons.Default.Favorite,
          contentDescription = null,
          tint = if (homeSelected) p.accent else p.textTertiary,
        )
      }

      BOTTOM_BAR_PLATFORMS.forEach { platform ->
        val isSelected = selectedScreen == Screen.Platform && platform == selectedPlatform
        DockItem(
          selected = isSelected,
          label = platform.title,
          onClick = { onPlatformClick(platform) },
          onFocusChanged = onDockFocusChanged,
        ) {
          val icon = when (platform) {
            Platform.Douyu -> Icons.Default.WaterDrop
            Platform.Huya -> Icons.Default.Pets
            Platform.Douyin -> Icons.Default.MusicNote
            Platform.Bilibili -> Icons.Default.LiveTv
            Platform.Custom -> Icons.Default.LiveTv
          }
          Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isSelected) p.accent else p.textTertiary,
          )
        }
      }
    }
  }
}

@Composable
private fun RowScope.DockItem(
  selected: Boolean,
  label: String,
  onClick: () -> Unit,
  focusRequester: FocusRequester? = null,
  onFocusChanged: (Boolean) -> Unit = {},
  icon: @Composable () -> Unit,
) {
  val p = MaterialTheme.catTv
  val scaleState = animateFloatAsState(targetValue = if (selected) 1.06f else 1.0f, label = "dockScale")
  val bgAlphaState = animateFloatAsState(targetValue = if (selected) 1.0f else 0.0f, label = "dockBgAlpha")
  val accentSoft = p.accentSoft

  Column(
    modifier = Modifier
      .weight(1f)
      .semantics {
        this.role = Role.Tab
        this.selected = selected
      }
      .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
      .onFocusChanged { onFocusChanged(it.isFocused || it.hasFocus) }
      .tvFocusRing(RoundedCornerShape(16.dp))
      .semantics { this.selected = selected }
      .clickable { onClick() }
      .defaultMinSize(minHeight = 58.dp)
      .padding(vertical = 3.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(3.dp),
  ) {
    // Defer animation reads to draw/layer phases so switching tabs produces zero per-frame recompositions.
    Box(
      modifier = Modifier
        .drawBehind {
          val a = bgAlphaState.value
          if (a > 0.005f) {
            val radius = 14.dp.toPx()
            drawRoundRect(
              color = accentSoft.copy(alpha = accentSoft.alpha * a),
              cornerRadius = CornerRadius(radius, radius),
            )
          }
        }
        .padding(horizontal = 14.dp, vertical = 4.dp),
    ) {
      Box(
        modifier = Modifier.graphicsLayer {
          val s = scaleState.value
          scaleX = s
          scaleY = s
        },
      ) {
        icon()
      }
    }

    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
      color = if (selected) p.textPrimary else p.textTertiary,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
