package cattv.platform.douyin

import cattv.repo.DanmakuMessage
import java.io.ByteArrayOutputStream

/**
 * Zero-copy slice-based Protobuf wire decoder for Douyin Webcast frames.
 * Skips ~90% of non-chat messages (`WebcastGiftMessage`, `WebcastLikeMessage`, `WebcastMemberMessage`, etc.)
 * via direct byte comparison without allocating intermediate Strings or ByteArrays.
 */
internal object DouyinProtoLite {
  private const val WIRE_VARINT = 0
  private const val WIRE_I64 = 1
  private const val WIRE_LEN = 2
  private const val WIRE_I32 = 5

  private val PAYLOAD_TYPE_MSG = "msg".encodeToByteArray()
  private val METHOD_CHAT_MESSAGE = "WebcastChatMessage".encodeToByteArray()

  internal class PushFrameSliceResult {
    var logId: Long = 0L
    var isMsgPayload: Boolean = false
    var payloadOffset: Int = 0
    var payloadLength: Int = 0
  }

  private fun equalsBytes(
    buf: ByteArray,
    offset: Int,
    length: Int,
    expected: ByteArray,
  ): Boolean {
    if (length != expected.size) return false
    for (i in 0 until length) {
      if (buf[offset + i] != expected[i]) return false
    }
    return true
  }

  private class SliceReader(
    val data: ByteArray,
    var pos: Int,
    val end: Int,
  ) {
    fun isEof(): Boolean = pos >= end

    private fun readByte(): Int {
      if (pos >= end) error("protobuf eof")
      return data[pos++].toInt() and 0xFF
    }

    fun readVarint(): Long {
      var shift = 0
      var out = 0L
      while (shift < 64) {
        val b = readByte()
        out = out or ((b and 0x7F).toLong() shl shift)
        if ((b and 0x80) == 0) return out
        shift += 7
      }
      error("bad varint")
    }

    /**
     * Returns packed `(fieldNumber shl 3) or wireType`, or `-1` on EOF.
     */
    fun readKeyOrEof(): Int {
      if (pos >= end) return -1
      return readVarint().toInt()
    }

    /**
     * Reads a length-delimited field's bounds without copying, returning packed `(start.toLong() shl 32) or (len.toLong() and 0xFFFFFFFFL)`.
     */
    fun readSliceRange(): Long {
      val rawLen = readVarint()
      if (rawLen < 0L || rawLen > (end - pos).toLong()) error("bad len=$rawLen")
      val len = rawLen.toInt()
      val start = pos
      pos += len
      return (start.toLong() shl 32) or (len.toLong() and 0xFFFFFFFFL)
    }

    fun readString(): String {
      val range = readSliceRange()
      val start = (range ushr 32).toInt()
      val len = range.toInt()
      if (len == 0) return ""
      return String(data, start, len, Charsets.UTF_8)
    }

    fun skip(wire: Int) {
      when (wire) {
        WIRE_VARINT -> readVarint()
        WIRE_I64 -> {
          if (8 > end - pos) error("bad skip i64")
          pos += 8
        }
        WIRE_LEN -> {
          val rawLen = readVarint()
          if (rawLen < 0L || rawLen > (end - pos).toLong()) error("bad skip len=$rawLen")
          pos += rawLen.toInt()
        }
        WIRE_I32 -> {
          if (4 > end - pos) error("bad skip i32")
          pos += 4
        }
        else -> error("unsupported wire=$wire")
      }
    }
  }

  private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
    var v = value
    while (true) {
      val b = (v and 0x7F).toInt()
      v = v ushr 7
      if (v == 0L) {
        out.write(b)
        return
      }
      out.write(b or 0x80)
    }
  }

  private fun writeKey(out: ByteArrayOutputStream, fieldNumber: Int, wireType: Int) {
    writeVarint(out, ((fieldNumber shl 3) or wireType).toLong())
  }

  private fun writeLenField(out: ByteArrayOutputStream, fieldNumber: Int, bytes: ByteArray, offset: Int = 0, len: Int = bytes.size) {
    writeKey(out, fieldNumber, WIRE_LEN)
    writeVarint(out, len.toLong())
    out.write(bytes, offset, len)
  }

  private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    writeLenField(out, fieldNumber, bytes)
  }

  private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
    writeKey(out, fieldNumber, WIRE_VARINT)
    writeVarint(out, value)
  }

  internal fun encodePushFrame(
    payloadType: String,
    logId: Long,
    payload: ByteArray,
    payloadOffset: Int = 0,
    payloadLength: Int = payload.size,
  ): ByteArray {
    val out = ByteArrayOutputStream(32 + payloadLength)
    writeVarintField(out, 2, logId)
    writeStringField(out, 7, payloadType)
    if (payloadLength > 0) {
      writeLenField(out, 8, payload, payloadOffset, payloadLength)
    }
    return out.toByteArray()
  }

  internal fun decodePushFrameInPlace(data: ByteArray, outResult: PushFrameSliceResult): Boolean {
    return try {
      val r = SliceReader(data, 0, data.size)
      var logId = 0L
      var isMsg = false
      var pOff = 0
      var pLen = 0

      while (!r.isEof()) {
        val key = r.readKeyOrEof()
        if (key < 0) break
        val field = key ushr 3
        val wire = key and 0x07
        when (field) {
          2 -> if (wire == WIRE_VARINT) logId = r.readVarint() else r.skip(wire)
          7 -> if (wire == WIRE_LEN) {
            val range = r.readSliceRange()
            val s = (range ushr 32).toInt()
            val l = range.toInt()
            isMsg = equalsBytes(data, s, l, PAYLOAD_TYPE_MSG)
          } else {
            r.skip(wire)
          }
          8 -> if (wire == WIRE_LEN) {
            val range = r.readSliceRange()
            pOff = (range ushr 32).toInt()
            pLen = range.toInt()
          } else {
            r.skip(wire)
          }
          else -> r.skip(wire)
        }
      }
      outResult.logId = logId
      outResult.isMsgPayload = isMsg
      outResult.payloadOffset = pOff
      outResult.payloadLength = pLen
      isMsg && pLen > 0
    } catch (_: Throwable) {
      false
    }
  }

  internal fun processDecompressedResponse(
    data: ByteArray,
    length: Int,
    roomId: String,
    onAckNeeded: (extOffset: Int, extLength: Int) -> Unit,
    onChat: (DanmakuMessage) -> Unit,
  ) {
    var needAck = false
    var extOff = 0
    var extLen = 0
    try {
      val r = SliceReader(data, 0, length)
      while (!r.isEof()) {
        val key = r.readKeyOrEof()
        if (key < 0) break
        val field = key ushr 3
        val wire = key and 0x07
        when (field) {
          1 -> if (wire == WIRE_LEN) {
            val msgRange = r.readSliceRange()
            val msgStart = (msgRange ushr 32).toInt()
            val msgLen = msgRange.toInt()
            // Isolate per-message decoding so one malformed item never aborts the rest of the batch or skips ack.
            try {
              decodeMessageIfChat(data, msgStart, msgStart + msgLen, roomId, onChat)
            } catch (_: Exception) {
              // Skip single corrupted sub-message
            }
          } else {
            r.skip(wire)
          }
          5 -> if (wire == WIRE_LEN) {
            val extRange = r.readSliceRange()
            extOff = (extRange ushr 32).toInt()
            extLen = extRange.toInt()
          } else {
            r.skip(wire)
          }
          9 -> if (wire == WIRE_VARINT) needAck = r.readVarint() != 0L else r.skip(wire)
          else -> r.skip(wire)
        }
      }
    } catch (_: Exception) {
      // Ignore malformed outer wire packet without crashing WS loop
    }

    if (needAck) {
      onAckNeeded(extOff, extLen)
    }
  }

  private inline fun decodeMessageIfChat(
    data: ByteArray,
    start: Int,
    end: Int,
    roomId: String,
    onChat: (DanmakuMessage) -> Unit,
  ) {
    val r = SliceReader(data, start, end)
    var isChatMethod = false
    var payloadStart = 0
    var payloadLen = 0

    while (!r.isEof()) {
      val key = r.readKeyOrEof()
      if (key < 0) break
      val field = key ushr 3
      val wire = key and 0x07
      when (field) {
        1 -> if (wire == WIRE_LEN) {
          val range = r.readSliceRange()
          val mStart = (range ushr 32).toInt()
          val mLen = range.toInt()
          isChatMethod = equalsBytes(data, mStart, mLen, METHOD_CHAT_MESSAGE)
          if (!isChatMethod) return
        } else {
          r.skip(wire)
        }
        2 -> if (wire == WIRE_LEN) {
          val range = r.readSliceRange()
          payloadStart = (range ushr 32).toInt()
          payloadLen = range.toInt()
        } else {
          r.skip(wire)
        }
        else -> r.skip(wire)
      }
    }

    if (isChatMethod && payloadLen > 0) {
      decodeChatSlice(data, payloadStart, payloadStart + payloadLen, roomId)?.let(onChat)
    }
  }

  private fun decodeChatSlice(data: ByteArray, start: Int, end: Int, roomId: String): DanmakuMessage? {
    val r = SliceReader(data, start, end)
    var content = ""
    var nick = ""
    var userLevel = 0
    var fansClubLevel = 0

    while (!r.isEof()) {
      val key = r.readKeyOrEof()
      if (key < 0) break
      val field = key ushr 3
      val wire = key and 0x07
      when (field) {
        2 -> if (wire == WIRE_LEN) {
          val uRange = r.readSliceRange()
          val uStart = (uRange ushr 32).toInt()
          val uLen = uRange.toInt()
          val uReader = SliceReader(data, uStart, uStart + uLen)
          while (!uReader.isEof()) {
            val uk = uReader.readKeyOrEof()
            if (uk < 0) break
            val uf = uk ushr 3
            val uw = uk and 0x07
            when (uf) {
              3 -> if (uw == WIRE_LEN) nick = uReader.readString() else uReader.skip(uw)
              23 -> if (uw == WIRE_LEN) {
                val pgRange = uReader.readSliceRange()
                val pgStart = (pgRange ushr 32).toInt()
                userLevel = decodePayGradeLevelSlice(data, pgStart, pgStart + pgRange.toInt())
              } else {
                uReader.skip(uw)
              }
              24 -> if (uw == WIRE_LEN) {
                val fcRange = uReader.readSliceRange()
                val fcStart = (fcRange ushr 32).toInt()
                fansClubLevel = decodeFansClubLevelSlice(data, fcStart, fcStart + fcRange.toInt())
              } else {
                uReader.skip(uw)
              }
              else -> uReader.skip(uw)
            }
          }
        } else {
          r.skip(wire)
        }
        3 -> if (wire == WIRE_LEN) content = r.readString() else r.skip(wire)
        else -> r.skip(wire)
      }
    }

    if (content.isBlank()) return null
    return DanmakuMessage(
      roomId = roomId,
      user = nick.ifBlank { "匿名" },
      content = content,
      userLevel = userLevel,
      fansClubLevel = fansClubLevel,
    )
  }

  private fun decodePayGradeLevelSlice(data: ByteArray, start: Int, end: Int): Int {
    val r = SliceReader(data, start, end)
    while (!r.isEof()) {
      val key = r.readKeyOrEof()
      if (key < 0) break
      val field = key ushr 3
      val wire = key and 0x07
      if (field == 6) {
        return if (wire == WIRE_VARINT) r.readVarint().toInt() else { r.skip(wire); 0 }
      }
      r.skip(wire)
    }
    return 0
  }

  private fun decodeFansClubLevelSlice(data: ByteArray, start: Int, end: Int): Int {
    val r = SliceReader(data, start, end)
    while (!r.isEof()) {
      val key = r.readKeyOrEof()
      if (key < 0) break
      val field = key ushr 3
      val wire = key and 0x07
      if (field == 1 && wire == WIRE_LEN) {
        val sub = r.readSliceRange()
        val sStart = (sub ushr 32).toInt()
        val sr = SliceReader(data, sStart, sStart + sub.toInt())
        while (!sr.isEof()) {
          val sk = sr.readKeyOrEof()
          if (sk < 0) break
          val sf = sk ushr 3
          val sw = sk and 0x07
          if (sf == 2) {
            return if (sw == WIRE_VARINT) sr.readVarint().toInt() else { sr.skip(sw); 0 }
          }
          sr.skip(sw)
        }
        return 0
      }
      r.skip(wire)
    }
    return 0
  }
}
