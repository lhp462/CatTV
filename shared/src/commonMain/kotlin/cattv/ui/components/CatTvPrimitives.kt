package cattv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cattv.model.Platform
import cattv.theme.catTv
import cattv.theme.platformBrandColor
import cattv.ui.system.LocalIsTv

/** Red "直播" pill for live content. Static (no infinite animation) to stay GPU-free on TV boxes. */
@Composable
fun LiveBadge(
  modifier: Modifier = Modifier,
  text: String = "直播",
) {
  val p = MaterialTheme.catTv
  Row(
    modifier = modifier
      .background(p.live, RoundedCornerShape(6.dp))
      .padding(horizontal = 6.dp, vertical = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Box(
      modifier = Modifier
        .size(5.dp)
        .background(Color.White, CircleShape),
    )
    Text(
      text = text,
      fontSize = 10.sp,
      fontWeight = FontWeight.Bold,
      color = Color.White,
      maxLines = 1,
    )
  }
}

/** Glass pill drawn over imagery (viewer counts, platform tags). */
@Composable
fun GlassTag(
  text: String,
  modifier: Modifier = Modifier,
  icon: ImageVector? = null,
  dotColor: Color? = null,
) {
  Row(
    modifier = modifier
      .background(Color(0x99000000), RoundedCornerShape(6.dp))
      .padding(horizontal = 6.dp, vertical = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    if (dotColor != null) {
      Box(
        modifier = Modifier
          .size(6.dp)
          .background(dotColor, CircleShape),
      )
    }
    if (icon != null) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = Color.White.copy(alpha = 0.9f),
        modifier = Modifier.size(11.dp),
      )
    }
    Text(
      text = text,
      fontSize = 10.sp,
      fontWeight = FontWeight.SemiBold,
      color = Color.White,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
fun ViewerTag(text: String, modifier: Modifier = Modifier) {
  GlassTag(text = text, icon = Icons.Default.Visibility, modifier = modifier)
}

@Composable
fun PlatformTag(platform: Platform, modifier: Modifier = Modifier) {
  GlassTag(text = platform.title, dotColor = platformBrandColor(platform), modifier = modifier)
}

/**
 * Consistent screen header: large title, optional brand dot, secondary breadcrumb/subtitle, and trailing actions.
 */
@Composable
fun ScreenHeader(
  title: String,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  brandColor: Color? = null,
  trailing: @Composable () -> Unit = {},
) {
  val p = MaterialTheme.catTv
  Row(
    modifier = modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween,
  ) {
    Row(
      modifier = Modifier.weight(1f, fill = false),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      if (brandColor != null) {
        Box(
          modifier = Modifier
            .size(width = 4.dp, height = 24.dp)
            .background(brandColor, RoundedCornerShape(2.dp)),
        )
      }
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = title,
          style = MaterialTheme.typography.headlineSmall,
          color = p.textPrimary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        if (!subtitle.isNullOrBlank()) {
          Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = p.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
    Row(
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      trailing()
    }
  }
}

/** Section divider label inside grids: dot + title + count. */
@Composable
fun SectionLabel(
  title: String,
  modifier: Modifier = Modifier,
  count: Int? = null,
  dotColor: Color? = null,
) {
  val p = MaterialTheme.catTv
  Row(
    modifier = modifier
      .fillMaxWidth()
      .padding(top = 6.dp, bottom = 2.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    if (dotColor != null) {
      Box(
        modifier = Modifier
          .size(7.dp)
          .background(dotColor, CircleShape),
      )
    }
    Text(
      text = title,
      style = MaterialTheme.typography.titleSmall,
      color = p.textPrimary.copy(alpha = 0.92f),
    )
    if (count != null) {
      Text(
        text = count.toString(),
        style = MaterialTheme.typography.labelMedium,
        color = p.textTertiary,
      )
    }
    Spacer(modifier = Modifier.width(4.dp))
    Box(
      modifier = Modifier
        .weight(1f)
        .height(1.dp)
        .background(p.hairline),
    )
  }
}

/** Ghost action button with leading icon for headers (刷新 / 置顶管理 / 登录 …). */
@Composable
fun HeaderAction(
  label: String,
  icon: ImageVector,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  emphasized: Boolean = false,
) {
  val isTv = LocalIsTv
  val p = MaterialTheme.catTv
  var focused by remember { mutableStateOf(false) }
  val bg = when {
    focused -> p.focus
    emphasized -> p.accentSoft
    else -> Color.Transparent
  }
  val fg = when {
    focused -> p.onFocus
    emphasized -> p.accent
    else -> p.textSecondary
  }
  Row(
    modifier = modifier
      .tvFocusRing(
        shape = CircleShape,
        focusedScale = if (isTv) 1.05f else 1f,
        drawRing = false,
        onFocusedChanged = { focused = it },
      )
      .background(bg, CircleShape)
      .then(
        if (focused) Modifier else Modifier.border(
          BorderStroke(1.dp, if (emphasized) p.accent.copy(alpha = 0.35f) else p.hairlineStrong),
          CircleShape,
        ),
      )
      .tvAwareClickable(CircleShape, onClick)
      .padding(horizontal = if (isTv) 16.dp else 12.dp, vertical = if (isTv) 8.dp else 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Icon(imageVector = icon, contentDescription = null, tint = fg, modifier = Modifier.size(if (isTv) 17.dp else 15.dp))
    Text(
      text = label,
      style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
      color = fg,
      maxLines = 1,
    )
  }
}

/**
 * Text tab row for top-level categories (clear hierarchy above chip rows):
 * selected tab = bright label + accent underline, TV focus = lift pill.
 */
@Composable
fun CatTvTabRow(
  options: List<CatalogPillOption>,
  selectedKey: String?,
  onSelect: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  LazyRow(
    modifier = modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(4.dp),
    contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
  ) {
    items(options, key = { it.key }) { opt ->
      CatTvTab(
        label = opt.label,
        selected = opt.key == selectedKey,
        onClick = { onSelect(opt.key) },
      )
    }
  }
}

@Composable
private fun CatTvTab(
  label: String,
  selected: Boolean,
  onClick: () -> Unit,
) {
  val isTv = LocalIsTv
  val p = MaterialTheme.catTv
  var focused by remember { mutableStateOf(false) }
  val shape = RoundedCornerShape(12.dp)
  Column(
    modifier = Modifier
      .tvFocusRing(
        shape = shape,
        focusedScale = if (isTv) 1.04f else 1f,
        drawRing = false,
        onFocusedChanged = { focused = it },
      )
      .background(if (focused) p.focus else Color.Transparent, shape)
      .tvAwareClickable(shape, onClick)
      .padding(horizontal = if (isTv) 14.dp else 12.dp, vertical = if (isTv) 7.dp else 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.titleMedium.copy(
        fontWeight = if (selected || focused) FontWeight.Bold else FontWeight.Medium,
      ),
      color = when {
        focused -> p.onFocus
        selected -> p.textPrimary
        else -> p.textSecondary
      },
      maxLines = 1,
    )
    Spacer(modifier = Modifier.height(5.dp))
    Box(
      modifier = Modifier
        .size(width = 18.dp, height = 3.dp)
        .background(if (selected && !focused) p.accent else Color.Transparent, RoundedCornerShape(2.dp)),
    )
  }
}

/** Subtle remote-key hint line (e.g. "长按 OK · 菜单键：置顶 / 取关"). */
@Composable
fun KeyHint(text: String, modifier: Modifier = Modifier) {
  Text(
    text = text,
    style = MaterialTheme.typography.labelMedium,
    color = MaterialTheme.catTv.textTertiary,
    modifier = modifier,
    maxLines = 1,
    overflow = TextOverflow.Ellipsis,
  )
}

/** Unified dialog card: calm raised surface, hairline border, generous radius. */
@Composable
fun CatTvDialogCard(
  modifier: Modifier = Modifier,
  content: @Composable () -> Unit,
) {
  val p = MaterialTheme.catTv
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(24.dp),
    color = if (p.isDark) Color(0xFF121722) else p.surface,
    contentColor = p.textPrimary,
    border = BorderStroke(1.dp, p.hairlineStrong),
    tonalElevation = 0.dp,
    shadowElevation = if (p.isDark) 0.dp else 12.dp,
  ) {
    content()
  }
}

/**
 * Full-width menu row for quick-action dialogs.
 * TV focus = bright lift fill; highlighted = accent tint (primary action); danger = red label.
 */
@Composable
fun CatTvMenuItem(
  label: String,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  icon: ImageVector? = null,
  highlighted: Boolean = false,
  danger: Boolean = false,
  supporting: String? = null,
) {
  val p = MaterialTheme.catTv
  var focused by remember { mutableStateOf(false) }
  val shape = RoundedCornerShape(14.dp)
  val bg = when {
    focused -> p.focus
    highlighted -> p.accentSoft
    else -> p.surfaceMuted
  }
  val fg = when {
    focused -> if (danger) p.live else p.onFocus
    danger -> p.live
    highlighted -> p.accent
    else -> p.textPrimary
  }
  Row(
    modifier = modifier
      .fillMaxWidth()
      .tvFocusRing(shape, focusedScale = 1.02f, drawRing = false, onFocusedChanged = { focused = it })
      .background(bg, shape)
      .tvAwareClickable(shape, onClick)
      .padding(horizontal = 16.dp, vertical = 13.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    if (icon != null) {
      Icon(imageVector = icon, contentDescription = null, tint = fg, modifier = Modifier.size(19.dp))
    }
    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
      Text(
        text = label,
        style = MaterialTheme.typography.titleSmall,
        color = fg,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      if (!supporting.isNullOrBlank()) {
        Text(
          text = supporting,
          style = MaterialTheme.typography.labelMedium,
          color = if (focused) p.onFocus.copy(alpha = 0.65f) else p.textTertiary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}
