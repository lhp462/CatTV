package cattv.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

fun jsonElementToString(value: JsonElement?): String? {
  return when (value) {
    null, is JsonNull -> null
    is JsonPrimitive -> value.content
    else -> value.toString()
  }
}

fun jsonElementToInt(value: JsonElement?): Int? {
  return when (value) {
    null, is JsonNull -> null
    is JsonPrimitive -> value.content.toIntOrNull()
    else -> value.toString().toIntOrNull()
  }
}

fun JsonElement?.asJsonObjectOrNull(): JsonObject? = this as? JsonObject

fun JsonElement?.asJsonArrayOrNull(): JsonArray? = this as? JsonArray

fun JsonElement?.asJsonPrimitiveOrNull(): JsonPrimitive? =
  if (this is JsonPrimitive && this !is JsonNull) this else null

fun JsonElement?.asStringOrNull(): String? = asJsonPrimitiveOrNull()?.content

fun JsonElement?.asIntOrNull(): Int? = asJsonPrimitiveOrNull()?.intOrNull

fun JsonElement?.asLongOrNull(): Long? = asJsonPrimitiveOrNull()?.longOrNull

/**
 * Sanitizes a user/imported room ID for safe URL path/query inclusion (rejects path traversal & query delimiters).
 */
fun sanitizeRoomIdSegment(raw: String): String {
  val cleaned = raw.trim().filter { ch -> ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.' }
  if (cleaned == "." || cleaned == ".." || cleaned.contains("..")) return ""
  return cleaned
}
