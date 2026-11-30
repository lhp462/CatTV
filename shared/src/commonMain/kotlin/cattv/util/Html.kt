package cattv.util

fun decodeHtmlEntities(input: String): String {
  if ('&' !in input) return input
  // Unescape `&amp;` last so double-encoded entities like `&amp;lt;` are not over-decoded.
  return input
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&#39;", "'")
    .replace("&apos;", "'")
    .replace("&amp;", "&")
}


