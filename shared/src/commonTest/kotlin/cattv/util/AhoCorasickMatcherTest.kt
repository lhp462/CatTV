package cattv.util

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AhoCorasickMatcherTest {
  @Test
  fun emptyKeywordsReturnsEmptyMatcher() {
    val matcher = AhoCorasickMatcher.compile(listOf("", "   "))
    assertTrue(matcher.isEmpty)
    assertFalse(matcher.containsAnyIgnoreCase("hello world"))
  }

  @Test
  fun matchesAsciiAndCjkCaseInsensitively() {
    val matcher = AhoCorasickMatcher.compile(listOf("SpamBot", "广告", "加微"))
    assertFalse(matcher.isEmpty)
    assertTrue(matcher.containsAnyIgnoreCase("welcome to SPAMBOT channel"))
    assertTrue(matcher.containsAnyIgnoreCase("纯文字含广告屏蔽"))
    assertTrue(matcher.containsAnyIgnoreCase("欢迎加微领取福利"))
    assertFalse(matcher.containsAnyIgnoreCase("正常弹幕 66666"))
  }

  @Test
  fun handlesOverlappingFailureLinks() {
    val matcher = AhoCorasickMatcher.compile(listOf("he", "she", "hers", "his"))
    assertTrue(matcher.containsAnyIgnoreCase("ushers"))
    assertTrue(matcher.containsAnyIgnoreCase("THIS IS FINE"))
    assertFalse(matcher.containsAnyIgnoreCase("cat tv live"))
  }
}
