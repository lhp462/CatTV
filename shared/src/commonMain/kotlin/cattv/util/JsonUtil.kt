package cattv.util

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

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
