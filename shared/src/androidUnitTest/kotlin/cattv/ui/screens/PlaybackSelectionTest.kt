package cattv.ui.screens

import cattv.state.StreamPreference
import kotlin.test.*

class PlaybackSelectionTest {
  @Test fun onlyLatestRenderedChoiceIsSavedOnce() {
    val state = PlaybackSelection(null)
    assertNull(state.rendered())
    assertFalse(state.choose(StreamPreference()))
    state.choose(StreamPreference("720"))
    val desired = StreamPreference("1080", "a")
    state.choose(desired)
    assertEquals(desired, state.rendered())
    assertNull(state.rendered())
  }

  @Test fun failureRestoresKnownGoodChoiceOnce() {
    val original = StreamPreference("720", "a")
    val state = PlaybackSelection(original)
    state.rendered()
    state.choose(StreamPreference("1080", "b"))
    assertTrue(state.rollback())
    assertEquals(original, state.current)
    assertFalse(state.rollback())
    assertNull(state.rendered())
  }

  @Test fun selectingQualityAfterAutomaticFailoverKeepsPreferredLine() {
    val state = PlaybackSelection(StreamPreference("720", "a"))
    state.rotate("b")
    state.rendered()
    state.choose(state.current.copy(quality = "1080"))
    assertEquals(StreamPreference("1080", "a"), state.rendered())
    assertEquals("b", state.current.line)
  }

  @Test fun automaticLineChangesDoNotBecomeDefaults() {
    val state = PlaybackSelection(null)
    state.choose(StreamPreference("1080", "a"))
    state.rotate("b")
    assertNull(state.rendered())
  }
}
