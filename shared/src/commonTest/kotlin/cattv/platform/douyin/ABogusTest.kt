package cattv.platform.douyin

import kotlin.test.Test
import kotlin.test.assertTrue

class ABogusTest {
  @Test
  fun generatesValidNonDeterministicTokens() {
    val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0.0.0 Safari/537.36"
    val query = "aid=6383&app_name=douyin_web&web_rid=123456"
    val tokens = (1..6).map { generateABogus(query, ua) }

    for (token in tokens) {
      assertTrue(token.endsWith("="), "a_bogus should end with '='")
      assertTrue(token.length >= 120, "a_bogus length unexpectedly short: ${token.length}")
    }
    // Randomized prefix + jittered endTime should produce distinct tokens across calls.
    assertTrue(tokens.toSet().size > 1, "expected randomized a_bogus tokens across invocations")
  }
}
