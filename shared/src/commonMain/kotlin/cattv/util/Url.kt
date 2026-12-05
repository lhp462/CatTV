package cattv.util

fun normalizeHttpUrl(raw: String?): String? {
  val value = raw?.trim().orEmpty()
  if (value.isEmpty()) return null
  if (value.any { it.code < 0x20 || it.code == 0x7F }) return null
  val normalized = if (value.startsWith("//")) "https:$value" else value
  val schemeLen = when {
    normalized.startsWith("https://", ignoreCase = true) -> 8
    normalized.startsWith("http://", ignoreCase = true) -> 7
    else -> return null
  }
  val rest = normalized.substring(schemeLen)
  if (rest.isBlank() || rest.startsWith("/")) return null
  return normalized
}

