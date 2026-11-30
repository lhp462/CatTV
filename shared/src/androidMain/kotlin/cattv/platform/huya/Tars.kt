package cattv.platform.huya

import java.io.ByteArrayOutputStream

/**
 * Zero-copy bitwise TARS/JCE codec for Huya danmaku frames.
 * Uses pure bitwise big-endian integer reads (zero HeapByteBuffer allocations) and `[start, endExclusive)`
 * slice views so nested TARS payloads can be traversed in-place without `copyOfRange` heap churn.
 */
internal object Tars {
  private const val TYPE_BYTE = 0
  private const val TYPE_SHORT = 1
  private const val TYPE_INT = 2
  private const val TYPE_LONG = 3
  private const val TYPE_FLOAT = 4
  private const val TYPE_DOUBLE = 5
  private const val TYPE_STRING1 = 6
  private const val TYPE_STRING4 = 7
  private const val TYPE_MAP = 8
  private const val TYPE_LIST = 9
  private const val TYPE_STRUCT_BEGIN = 10
  private const val TYPE_STRUCT_END = 11
  private const val TYPE_ZERO_TAG = 12
  private const val TYPE_SIMPLE_LIST = 13

  class Output {
    private val out = ByteArrayOutputStream()

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun writeHead(type: Int, tag: Int) {
      require(tag >= 0) { "tag must be >= 0" }
      if (tag < 15) {
        out.write(((tag shl 4) or (type and 0x0f)) and 0xff)
      } else {
        out.write(((15 shl 4) or (type and 0x0f)) and 0xff)
        out.write(tag and 0xff)
      }
    }

    private fun writeI16(v: Short) {
      val iv = v.toInt()
      out.write((iv ushr 8) and 0xff)
      out.write(iv and 0xff)
    }

    private fun writeI32Raw(v: Int) {
      out.write((v ushr 24) and 0xff)
      out.write((v ushr 16) and 0xff)
      out.write((v ushr 8) and 0xff)
      out.write(v and 0xff)
    }

    private fun writeI64Raw(v: Long) {
      out.write(((v ushr 56) and 0xffL).toInt())
      out.write(((v ushr 48) and 0xffL).toInt())
      out.write(((v ushr 40) and 0xffL).toInt())
      out.write(((v ushr 32) and 0xffL).toInt())
      out.write(((v ushr 24) and 0xffL).toInt())
      out.write(((v ushr 16) and 0xffL).toInt())
      out.write(((v ushr 8) and 0xffL).toInt())
      out.write((v and 0xffL).toInt())
    }

    fun writeInt32(tag: Int, value: Int): Output {
      when {
        value == 0 -> writeHead(TYPE_ZERO_TAG, tag)
        value in -128..127 -> {
          writeHead(TYPE_BYTE, tag)
          out.write(value and 0xff)
        }
        value in -32768..32767 -> {
          writeHead(TYPE_SHORT, tag)
          writeI16(value.toShort())
        }
        else -> {
          writeHead(TYPE_INT, tag)
          writeI32Raw(value)
        }
      }
      return this
    }

    fun writeInt64(tag: Int, value: Long): Output {
      when {
        value == 0L -> writeHead(TYPE_ZERO_TAG, tag)
        value in -128L..127L -> {
          writeHead(TYPE_BYTE, tag)
          out.write(value.toInt() and 0xff)
        }
        value in -32768L..32767L -> {
          writeHead(TYPE_SHORT, tag)
          writeI16(value.toShort())
        }
        value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() -> {
          writeHead(TYPE_INT, tag)
          writeI32Raw(value.toInt())
        }
        else -> {
          writeHead(TYPE_LONG, tag)
          writeI64Raw(value)
        }
      }
      return this
    }

    fun writeString(tag: Int, value: String): Output {
      val bytes = value.toByteArray(Charsets.UTF_8)
      if (bytes.size < 255) {
        writeHead(TYPE_STRING1, tag)
        out.write(bytes.size and 0xff)
        out.write(bytes)
      } else {
        writeHead(TYPE_STRING4, tag)
        writeI32Raw(bytes.size)
        out.write(bytes)
      }
      return this
    }

    fun writeBytes(tag: Int, value: ByteArray): Output {
      writeHead(TYPE_SIMPLE_LIST, tag)
      writeHead(TYPE_BYTE, 0)
      writeInt32(0, value.size)
      out.write(value)
      return this
    }

    fun writeStringList(tag: Int, value: List<String>): Output {
      writeHead(TYPE_LIST, tag)
      writeInt32(0, value.size)
      for (s in value) {
        writeString(0, s)
      }
      return this
    }
  }

  class Input(
    private val data: ByteArray,
    start: Int = 0,
    private val endExclusive: Int = data.size,
  ) {
    private var pos: Int = start

    private fun remaining(): Int = endExclusive - pos

    private fun readU8(): Int {
      if (pos >= endExclusive) error("TARS eof")
      return data[pos++].toInt() and 0xff
    }

    private fun readI16Raw(): Short {
      if (pos + 2 > endExclusive) error("TARS eof i16")
      val b0 = data[pos].toInt() and 0xff
      val b1 = data[pos + 1].toInt() and 0xff
      pos += 2
      return ((b0 shl 8) or b1).toShort()
    }

    private fun readI32Raw(): Int {
      if (pos + 4 > endExclusive) error("TARS eof i32")
      val b0 = data[pos].toInt() and 0xff
      val b1 = data[pos + 1].toInt() and 0xff
      val b2 = data[pos + 2].toInt() and 0xff
      val b3 = data[pos + 3].toInt() and 0xff
      pos += 4
      return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    private fun readI64Raw(): Long {
      val hi = readI32Raw().toLong() and 0xFFFFFFFFL
      val lo = readI32Raw().toLong() and 0xFFFFFFFFL
      return (hi shl 32) or lo
    }

    /**
     * Returns packed `(tag shl 8) or type`, or `-1` on EOF. Zero object allocation!
     */
    private fun peekPackedHead(): Int {
      if (remaining() <= 0) return -1
      val b = data[pos].toInt() and 0xff
      val type = b and 0x0f
      var tag = (b ushr 4) and 0x0f
      if (tag == 15) {
        if (pos + 1 >= endExclusive) return -1
        tag = data[pos + 1].toInt() and 0xff
      }
      return (tag shl 8) or type
    }

    private fun readPackedHead(): Int {
      val b = readU8()
      val type = b and 0x0f
      var tag = (b ushr 4) and 0x0f
      if (tag == 15) tag = readU8()
      return (tag shl 8) or type
    }

    private fun skipField(type: Int) {
      when (type) {
        TYPE_BYTE -> pos += 1
        TYPE_SHORT -> pos += 2
        TYPE_INT, TYPE_FLOAT -> pos += 4
        TYPE_LONG, TYPE_DOUBLE -> pos += 8
        TYPE_STRING1 -> {
          val len = readU8()
          pos += len
        }
        TYPE_STRING4 -> {
          val len = readI32Raw()
          pos += len
        }
        TYPE_MAP -> {
          val len = readInt32(0, required = true, defaultValue = 0)
          for (i in 0 until len) {
            val kh = readPackedHead()
            skipField(kh and 0xff)
            val vh = readPackedHead()
            skipField(vh and 0xff)
          }
        }
        TYPE_LIST -> {
          val len = readInt32(0, required = true, defaultValue = 0)
          for (i in 0 until len) {
            val h = readPackedHead()
            skipField(h and 0xff)
          }
        }
        TYPE_STRUCT_BEGIN -> {
          while (true) {
            val h = readPackedHead()
            val t = h and 0xff
            if (t == TYPE_STRUCT_END) break
            skipField(t)
          }
        }
        TYPE_ZERO_TAG -> Unit
        TYPE_SIMPLE_LIST -> {
          val elem = readPackedHead()
          require((elem and 0xff) == TYPE_BYTE) { "simple_list elem type must be BYTE" }
          val len = readInt32(0, required = true, defaultValue = 0)
          pos += len
        }
        else -> error("Unsupported TARS type: $type")
      }
      if (pos > endExclusive) error("TARS skip overflow")
    }

    private fun skipToTag(targetTag: Int): Int {
      while (true) {
        val packed = peekPackedHead()
        if (packed < 0) return -1
        val type = packed and 0xff
        if (type == TYPE_STRUCT_END) return -1
        val tag = packed ushr 8
        when {
          tag < targetTag -> {
            val h = readPackedHead()
            skipField(h and 0xff)
          }
          tag == targetTag -> {
            val h = readPackedHead()
            return h and 0xff
          }
          else -> return -1
        }
      }
    }

    fun readInt32(tag: Int, required: Boolean, defaultValue: Int): Int {
      val type = skipToTag(tag)
      if (type < 0) return if (required) error("Missing required tag=$tag") else defaultValue
      return when (type) {
        TYPE_ZERO_TAG -> 0
        TYPE_BYTE -> {
          if (pos >= endExclusive) error("TARS eof byte")
          data[pos++].toInt()
        }
        TYPE_SHORT -> readI16Raw().toInt()
        TYPE_INT -> readI32Raw()
        else -> error("Tag=$tag expected int32, got type=$type")
      }
    }

    fun readInt64(tag: Int, required: Boolean, defaultValue: Long): Long {
      val type = skipToTag(tag)
      if (type < 0) return if (required) error("Missing required tag=$tag") else defaultValue
      return when (type) {
        TYPE_ZERO_TAG -> 0L
        TYPE_BYTE -> {
          if (pos >= endExclusive) error("TARS eof byte")
          data[pos++].toLong()
        }
        TYPE_SHORT -> readI16Raw().toLong()
        TYPE_INT -> readI32Raw().toLong()
        TYPE_LONG -> readI64Raw()
        else -> error("Tag=$tag expected int64, got type=$type")
      }
    }

    /**
     * Returns packed `(offset.toLong() shl 32) or (len.toLong() and 0xFFFFFFFFL)` without copying, or `-1L` if missing.
     */
    fun readStringSliceRange(tag: Int): Long {
      val type = skipToTag(tag)
      if (type < 0) return -1L
      val len = when (type) {
        TYPE_STRING1 -> readU8()
        TYPE_STRING4 -> readI32Raw()
        else -> error("Tag=$tag expected string, got type=$type")
      }
      if (len < 0 || pos + len > endExclusive) error("TARS bad string len=$len")
      val start = pos
      pos += len
      return (start.toLong() shl 32) or (len.toLong() and 0xFFFFFFFFL)
    }

    /**
     * Returns packed `(offset.toLong() shl 32) or (len.toLong() and 0xFFFFFFFFL)` for a `SIMPLE_LIST` byte slice,
     * or `-1L` if missing / non-contiguous.
     */
    fun readSimpleBytesSliceRange(tag: Int): Long {
      val type = skipToTag(tag)
      if (type != TYPE_SIMPLE_LIST) return -1L
      val elem = readPackedHead()
      if ((elem and 0xff) != TYPE_BYTE) return -1L
      val len = readInt32(0, required = true, defaultValue = 0)
      if (len < 0 || pos + len > endExclusive) return -1L
      val start = pos
      pos += len
      return (start.toLong() shl 32) or (len.toLong() and 0xFFFFFFFFL)
    }

    fun readStringBytes(tag: Int, required: Boolean, defaultValue: ByteArray): ByteArray {
      val range = readStringSliceRange(tag)
      if (range < 0L) return if (required) error("Missing required tag=$tag") else defaultValue
      val s = (range ushr 32).toInt()
      val l = range.toInt()
      if (l == 0) return defaultValue
      return data.copyOfRange(s, s + l)
    }

    fun readBytes(tag: Int, required: Boolean, defaultValue: ByteArray): ByteArray {
      val type = skipToTag(tag)
      if (type < 0) return if (required) error("Missing required tag=$tag") else defaultValue
      return when (type) {
        TYPE_SIMPLE_LIST -> {
          val elem = readPackedHead()
          require((elem and 0xff) == TYPE_BYTE) { "simple_list elem type must be BYTE" }
          val len = readInt32(0, required = true, defaultValue = 0)
          if (len < 0 || pos + len > endExclusive) error("TARS bad bytes len=$len")
          val b = data.copyOfRange(pos, pos + len)
          pos += len
          b
        }
        TYPE_LIST -> {
          val len = readInt32(0, required = true, defaultValue = 0)
          val out = ByteArray(len)
          for (i in 0 until len) {
            val h = readPackedHead()
            require((h and 0xff) == TYPE_BYTE) { "byte list elem type must be BYTE" }
            out[i] = data[pos++]
          }
          out
        }
        else -> error("Tag=$tag expected bytes, got type=$type")
      }
    }

    fun <T> readStruct(tag: Int, required: Boolean, reader: (StructReader) -> T): T? {
      val type = skipToTag(tag)
      if (type < 0) return if (required) error("Missing required tag=$tag") else null
      if (type != TYPE_STRUCT_BEGIN) error("Tag=$tag expected struct_begin, got type=$type")
      val sr = StructReader(this)
      val res = reader(sr)
      sr.finish()
      return res
    }

    fun <T> readStructList(tag: Int, reader: (StructReader) -> T): List<T> {
      val type = skipToTag(tag)
      if (type != TYPE_LIST) return emptyList()
      val len = readInt32(0, required = true, defaultValue = 0)
      if (len <= 0) return emptyList()
      val out = ArrayList<T>(len.coerceAtMost(256))
      for (i in 0 until len) {
        val elemHead = readPackedHead()
        val elemType = elemHead and 0xff
        if (elemType == TYPE_STRUCT_BEGIN) {
          val sr = StructReader(this)
          out.add(reader(sr))
          sr.finish()
        } else {
          skipField(elemType)
        }
      }
      return out
    }

    class StructReader(private val input: Input) {
      fun readInt32(tag: Int, defaultValue: Int = 0): Int =
        input.readInt32(tag, required = false, defaultValue = defaultValue)

      fun readInt64(tag: Int, defaultValue: Long = 0L): Long =
        input.readInt64(tag, required = false, defaultValue = defaultValue)

      fun readSimpleBytesSliceRange(tag: Int): Long = input.readSimpleBytesSliceRange(tag)

      fun readStringSliceRange(tag: Int): Long = input.readStringSliceRange(tag)

      fun readStringBytes(tag: Int, defaultValue: ByteArray): ByteArray =
        input.readStringBytes(tag, required = false, defaultValue = defaultValue)

      fun finish() {
        while (true) {
          val h = input.readPackedHead()
          val t = h and 0xff
          if (t == TYPE_STRUCT_END) break
          input.skipField(t)
        }
      }
    }
  }
}
