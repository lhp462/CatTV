package cattv.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppUpdaterVersionTest {
  @Test
  fun comparesSemverAndPreReleaseCorrectly() {
    assertTrue(isRemoteVersionNewer("1.0.9", "1.0.10"))
    assertTrue(isRemoteVersionNewer("1.4.0", "v1.4.1"))
    assertTrue(isRemoteVersionNewer("1.4.0-beta.1", "1.4.0"))
    assertTrue(isRemoteVersionNewer("1.4.0-beta.2", "1.4.0-beta.10"))

    assertFalse(isRemoteVersionNewer("1.4.0", "v1.4.0"))
    assertFalse(isRemoteVersionNewer("1.4.0", "1.3.9"))
    assertFalse(isRemoteVersionNewer("1.4.0", "1.4.0-rc.1"))
    assertFalse(isRemoteVersionNewer("1.4.0", ""))
  }

  @Test
  fun extractsSha256FromReleaseNotes() {
    val hash = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    val notes = "更新日志\nSHA-256：`${hash.uppercase()}`"
    assertEquals(hash, extractSha256FromNotes(notes))
    assertNull(extractSha256FromNotes("SHA-256: too_short"))
  }
}
