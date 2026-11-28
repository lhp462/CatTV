package cattv.util

import java.io.Closeable
import java.util.zip.Inflater

/**
 * Reusable zero-allocation decompressor backed directly by Android Bionic's native C `libz.so` ([Inflater]).
 * Eliminates per-frame `GZIPInputStream` / `Inflater` / `ByteArrayOutputStream` native malloc/free & GC churn.
 */
internal class ReusableZlibInflater(
  private val nowrap: Boolean,
  initialCapacity: Int = 32 * 1024,
  private val maxCapacity: Int = 512 * 1024,
) : Closeable {
  private val inflater = Inflater(nowrap)
  var outputBuffer: ByteArray = ByteArray(initialCapacity)
    private set

  /**
   * Inflates raw zlib/deflate slice `[offset, offset + length)` into [outputBuffer], returning decompressed byte count
   * or `-1` if malformed / exceeds [maxCapacity].
   */
  fun inflateZlibSlice(input: ByteArray, offset: Int, length: Int): Int {
    if (length <= 0 || offset < 0 || offset + length > input.size) return -1
    return try {
      inflater.reset()
      inflater.setInput(input, offset, length)
      var totalOut = 0
      while (!inflater.finished()) {
        if (totalOut == outputBuffer.size) {
          if (outputBuffer.size >= maxCapacity) return -1
          val nextSize = (outputBuffer.size * 2).coerceAtMost(maxCapacity)
          outputBuffer = outputBuffer.copyOf(nextSize)
        }
        val n = inflater.inflate(outputBuffer, totalOut, outputBuffer.size - totalOut)
        if (n > 0) {
          totalOut += n
        } else if (inflater.needsInput() || inflater.needsDictionary()) {
          break
        } else {
          break
        }
      }
      totalOut
    } catch (_: Throwable) {
      -1
    }
  }

  /**
   * Skips the RFC 1952 GZIP header in-place and inflates the DEFLATE body into [outputBuffer] (requires `nowrap = true`).
   */
  fun inflateGzipSlice(input: ByteArray, offset: Int, length: Int): Int {
    val end = offset + length
    // Minimum valid GZIP frame is 10-byte header + 8-byte trailer = 18 bytes.
    if (!nowrap || length < 18 || offset < 0 || end > input.size) return -1
    val id1 = input[offset].toInt() and 0xFF
    val id2 = input[offset + 1].toInt() and 0xFF
    val cm = input[offset + 2].toInt() and 0xFF
    if (id1 != 0x1F || id2 != 0x8B || cm != 8) return -1

    val flg = input[offset + 3].toInt() and 0xFF
    var bodyStart = offset + 10

    // FEXTRA
    if ((flg and 0x04) != 0) {
      if (bodyStart + 2 > end) return -1
      val xlen = (input[bodyStart].toInt() and 0xFF) or ((input[bodyStart + 1].toInt() and 0xFF) shl 8)
      bodyStart += 2 + xlen
    }
    // FNAME (zero-terminated)
    if ((flg and 0x08) != 0) {
      while (bodyStart < end && input[bodyStart].toInt() != 0) bodyStart++
      bodyStart++
    }
    // FCOMMENT (zero-terminated)
    if ((flg and 0x10) != 0) {
      while (bodyStart < end && input[bodyStart].toInt() != 0) bodyStart++
      bodyStart++
    }
    // FHCRC
    if ((flg and 0x02) != 0) {
      bodyStart += 2
    }

    val deflateEnd = end - 8
    val deflateLen = deflateEnd - bodyStart
    if (deflateLen <= 0) return -1
    return inflateZlibSlice(input, bodyStart, deflateLen)
  }

  override fun close() {
    runCatching { inflater.end() }
  }
}
