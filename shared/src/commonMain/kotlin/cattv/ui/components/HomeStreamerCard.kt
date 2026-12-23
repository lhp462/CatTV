package cattv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cattv.model.Streamer
import cattv.theme.catTv
import cattv.ui.system.LocalIsTv
import cattv.util.formatViewerCountWanIfNeeded
import cattv.util.normalizeHttpUrl

private val HOME_CARD_SCRIM = Brush.verticalGradient(
  colors = listOf(Color.Transparent, Color(0xA6000000)),
)
private val HOME_OFFLINE_OVERLAY = Color(0x599CA3AF)

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun HomeStreamerCard(
  streamer: Streamer,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  followed: Boolean = false,
  historical: Boolean = false,
  onToggleFollow: (() -> Unit)? = null,
  onMenuAction: (() -> Unit)? = null,
) {
  val isTv = LocalIsTv
  if (isTv) {
    StreamerCard(
      streamer = streamer,
      onClick = onClick,
      modifier = modifier,
      followed = followed,
      onToggleFollow = onToggleFollow,
      onMenuAction = onMenuAction,
      showPlatformBadge = true,
      historical = historical,
    )
    return
  }

  val p = MaterialTheme.catTv
  val isDark = p.isDark
  val bg = p.surface
  val border = p.hairline
  val accent = MaterialTheme.colorScheme.primary
  val cover = remember(streamer.coverUrl, streamer.avatarUrl) {
    normalizeHttpUrl(streamer.coverUrl) ?: normalizeHttpUrl(streamer.avatarUrl)
  }
  val avatar = remember(streamer.avatarUrl) { normalizeHttpUrl(streamer.avatarUrl) }
  val formattedViewer = remember(streamer.viewerText) {
    streamer.viewerText.takeIf { it.isNotBlank() }?.let(::formatViewerCountWanIfNeeded)
  }
  val offline = !streamer.isLive
  val focusShape = RoundedCornerShape(22.dp)

  Column(
    modifier = modifier
      .fillMaxWidth()
      .tvFocusRing(focusShape)
      .combinedClickable(onLongClick = onMenuAction, onClick = onClick),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    Box(modifier = Modifier.fillMaxWidth()) {
      val mediaShape = RoundedCornerShape(18.dp)
      Surface(
        modifier = Modifier
          .fillMaxWidth()
          .aspectRatio(16f / 9f)
          .clip(mediaShape),
        shape = mediaShape,
        color = bg,
        tonalElevation = 0.dp,
        shadowElevation = if (isDark) 0.dp else 2.dp,
        border = BorderStroke(1.dp, border),
      ) {
        Box(modifier = Modifier.matchParentSize()) {
          Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
            Text(text = streamer.name.take(1), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
          }
          if (cover != null) {
            NetworkImage(url = cover, liveCover = !offline && !streamer.coverUrl.isNullOrBlank(), contentDescription = streamer.title, modifier = Modifier.matchParentSize())
            if (offline) {
              Box(modifier = Modifier.matchParentSize().background(HOME_OFFLINE_OVERLAY))
            }
          }
          Box(
            modifier = Modifier
              .matchParentSize()
              .background(HOME_CARD_SCRIM),
          )
        }
      }

      // Platform & Live Status Badge at Top-Left
      Surface(
        modifier = Modifier
          .align(Alignment.TopStart)
          .padding(start = 10.dp, top = 10.dp),
        shape = RoundedCornerShape(9.dp),
        color = Color(0x8A000000),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
      ) {
        Row(
          modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Box(
            modifier = Modifier
              .size(6.dp)
              .clip(CircleShape)
              .background(if (streamer.isLive) accent else Color(0xFF94A3B8)),
          )
          Text(
            text = if (historical) "${streamer.platform.title} · 上次观看" else streamer.platform.title,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp),
            color = Color.White,
            maxLines = 1,
          )
        }
      }

      if (formattedViewer != null) {
        Surface(
          modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(end = 10.dp, top = 10.dp),
          shape = RoundedCornerShape(9.dp),
          color = Color(0x7A000000),
          border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
          tonalElevation = 0.dp,
          shadowElevation = 0.dp,
        ) {
          Text(
            text = formattedViewer,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Black, fontSize = 10.sp),
            color = Color.White,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }

    Box(modifier = Modifier.fillMaxWidth()) {
      Box(
        modifier = Modifier
          .padding(start = 14.dp)
          .offset(y = (-20).dp)
          .size(44.dp),
      ) {
        Surface(
          modifier = Modifier
            .matchParentSize()
            .clip(RoundedCornerShape(18.dp)),
          shape = RoundedCornerShape(18.dp),
          color = MaterialTheme.colorScheme.background,
          tonalElevation = 0.dp,
          shadowElevation = 0.dp,
          border = BorderStroke(1.dp, Color.White.copy(alpha = if (isDark) 0.10f else 0.05f)),
        ) {
          if (avatar != null) {
            NetworkImage(url = avatar, contentDescription = streamer.name, modifier = Modifier.matchParentSize())
            if (offline) {
              Box(modifier = Modifier.matchParentSize().background(HOME_OFFLINE_OVERLAY))
            }
          } else {
            Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
              Text(text = streamer.name.take(1), style = MaterialTheme.typography.titleSmall)
            }
          }
        }

        Box(
          modifier = Modifier
            .align(Alignment.BottomEnd)
            .offset(x = 1.dp, y = 1.dp)
            .size(12.dp)
            .clip(CircleShape)
            .background(if (streamer.isLive) accent else Color(0xFF9CA3AF))
            .border(width = 2.dp, color = MaterialTheme.colorScheme.background, shape = CircleShape),
        )
      }

      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(start = 70.dp, top = 0.dp)
          .offset(y = (-2).dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = streamer.name,
            style = MaterialTheme.typography.labelLarge.copy(
              fontWeight = FontWeight.SemiBold,
            ),
            color = p.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Text(
          text = streamer.title.ifBlank { "${streamer.name} 的直播间" },
          style = MaterialTheme.typography.labelMedium,
          color = p.textSecondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}
