package cattv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import cattv.theme.catTv
import cattv.ui.system.LocalIsTv

@Composable
fun StreamerCardSkeleton(
  modifier: Modifier = Modifier,
) {
  val isTv = LocalIsTv
  val p = MaterialTheme.catTv
  val shape = RoundedCornerShape(if (isTv) 16.dp else 14.dp)
  // Static low-cost placeholder avoids running 8 simultaneous infinite shimmer shaders on TV GPUs while loading feeds.
  val placeholder = p.placeholder

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .clip(shape),
    shape = shape,
    color = p.surface,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
    border = BorderStroke(1.dp, p.hairline),
  ) {
    Column {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .aspectRatio(16f / 9f)
          .background(placeholder),
      )

      Column(
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth(0.82f)
            .height(13.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(placeholder),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Box(
            modifier = Modifier
              .size(20.dp)
              .clip(CircleShape)
              .background(placeholder),
          )
          Box(
            modifier = Modifier
              .fillMaxWidth(0.45f)
              .height(11.dp)
              .clip(RoundedCornerShape(6.dp))
              .background(placeholder),
          )
        }
      }
    }
  }
}
