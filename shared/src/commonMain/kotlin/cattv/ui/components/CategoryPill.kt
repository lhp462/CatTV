package cattv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cattv.theme.catTv
import cattv.ui.system.LocalIsTv

/**
 * Premium selectable chip used across catalogs, filters and settings.
 * - Idle: muted glass surface + hairline.
 * - Selected: soft accent tint + accent label.
 * - TV focus: bright "lift" fill with dark label (no extra ring needed, reads instantly from the couch).
 */
@Composable
fun CategoryPill(
  label: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  leadingIcon: ImageVector? = null,
  compact: Boolean = false,
) {
  val isTv = LocalIsTv
  val p = MaterialTheme.catTv
  var isFocused by remember { mutableStateOf(false) }

  val bg = when {
    isFocused -> p.focus
    selected -> p.accentSoft
    else -> p.surfaceMuted
  }
  val fg = when {
    isFocused -> p.onFocus
    selected -> p.accent
    else -> p.textSecondary
  }
  val border = when {
    isFocused -> null
    selected -> BorderStroke(1.dp, p.accent.copy(alpha = 0.42f))
    else -> BorderStroke(1.dp, p.hairline)
  }

  // Single RenderNode (the focus-scale layer): background/border are plain shape draws, no Surface/clip layers.
  Row(
    modifier = modifier
      .tvFocusRing(
        shape = CircleShape,
        focusedScale = if (isTv) 1.06f else 1.0f,
        selected = selected,
        drawRing = false,
        onFocusedChanged = { isFocused = it },
      )
      .background(bg, CircleShape)
      .then(if (border != null) Modifier.border(border, CircleShape) else Modifier)
      .tvAwareClickable(CircleShape, onClick)
      .padding(
        horizontal = when {
          compact -> if (isTv) 14.dp else 12.dp
          isTv -> 18.dp
          else -> 15.dp
        },
        vertical = when {
          compact -> if (isTv) 6.dp else 5.dp
          isTv -> 9.dp
          else -> 7.dp
        },
      ),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    if (leadingIcon != null) {
      Icon(
        imageVector = leadingIcon,
        contentDescription = null,
        tint = fg,
        modifier = Modifier.size(if (isTv) 17.dp else 15.dp),
      )
    }
    Text(
      text = label,
      style = (if (compact) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleSmall)
        .copy(fontWeight = if (selected || isFocused) FontWeight.SemiBold else FontWeight.Medium),
      color = fg,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

/** Small brand-tinted dot used next to platform names. */
@Composable
fun BrandDot(
  color: Color,
  modifier: Modifier = Modifier,
  size: Dp = 8.dp,
) {
  Box(
    modifier = modifier
      .size(size)
      .background(color, CircleShape),
  )
}
