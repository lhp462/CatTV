package cattv.ui.player

import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.StateFlow

/** A flow rather than composition-only state: STOP must cancel sockets even if frames are paused. */
@Composable
internal expect fun rememberPlaybackLifecycle(): StateFlow<Boolean>
