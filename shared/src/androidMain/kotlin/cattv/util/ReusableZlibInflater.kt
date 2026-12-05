package cattv.util

import java.io.Closeable
import java.util.zip.Inflater

/**
 * Thread-safe, reusable decompressor backed directly by Android Bionic's native C `libz.so` ([Inflater]).
 * Eliminates per-frame `GZIPInputStream` / `Inflater` / `ByteArrayOutputStream` native malloc/free & GC churn
 * while synchronizing decompression, consumer access to the shared buffer, and [close].
 */
internal class ReusableZlibInflater(
  private val nowrap: Boolean,
  initialCapacity: Int = 32 * 1024,
  maxCapacity: Int = 512 * 1024,
) : Closeable {
  private val safeMaxCapacity = maxCapacity.coerceAtLeast(1024)
  private val baseCapacity = initialCapacity.coerceIn(1024, safeMaxCapacity)
  private val lock = Any()
  private val inflater = Inflater(nowrap)
  private val overflowProbe = ByteArray(1)
  private var outputBuffer: ByteArray = ByteArray(baseCapacity)
  private var closed = false

  /**
   * Inflates raw zlib/deflate slice `[offset, offset + length)` and invokes [consumer] while holding
   * the internal lock so [outputBuffer] cannot be concurrently mutated or freed by [close].
   * Returns `null` if closed, malformed, truncated, or exceeding [maxCapacity].
   */
  fun <R> inflateZlib(
    input: ByteArray,
    offset: Int = 0,
    length: Int = input.size - offset,
    consumer: (ByteArray, Int) -> R,
  ): R? {
    if (offset < 0 || length <= 0 || length > input.size - offset) return null
    synchronized(lock) {
      if (closed) return null
      return try {
        val totalOut = inflateIntoBufferLocked(input, offset, length)
        if (totalOut < 0) return null
        consumer(outputBuffer, totalOut)
      } finally {
        maybeShrinkBufferLocked()
      }
    }
  }

  /**
   * Skips the RFC 1952 GZIP header in-place, inflates the DEFLATE body (requires `nowrap = true`),
   * and invokes [consumer] while holding the internal lock.
   * Returns `null` if closed, malformed, truncated, or exceeding [maxCapacity].
   */
  fun <R> inflateGzip(
    input: ByteArray,
    offset: Int = 0,
    length: Int = input.size - offset,
    consumer: (ByteArray, Int) -> R,
  ): R? {
    // Minimum valid GZIP frame is 10-byte header + 8-byte trailer = 18 bytes.
    if (!nowrap || offset < 0 || length < 18 || length > input.size - offset) return null
    val end = offset + length
    val id1 = input[offset].toInt() and 0xFF
    val id2 = input[offset + 1].toInt() and 0xFF
    val cm = input[offset + 2].toInt() and 0xFF
    if (id1 != 0x1F || id2 != 0x8B || cm != 8) return null

    val flg = input[offset + 3].toInt() and 0xFF
    var bodyStart = offset + 10

    // FEXTRA
    if ((flg and 0x04) != 0) {
      if (2 > end - bodyStart) return null
      val xlen = (input[bodyStart].toInt() and 0xFF) or ((input[bodyStart + 1].toInt() and 0xFF) shl 8)
      bodyStart += 2
      if (xlen > end - bodyStart) return null
      bodyStart += xlen
    }
    // FNAME (zero-terminated)
    if ((flg and 0x08) != 0) {
      while (bodyStart < end && input[bodyStart].toInt() != 0) bodyStart++
      if (bodyStart >= end) return null
      bodyStart++
    }
    // FCOMMENT (zero-terminated)
    if ((flg and 0x10) != 0) {
      while (bodyStart < end && input[bodyStart].toInt() != 0) bodyStart++
      if (bodyStart >= end) return null
      bodyStart++
    }
    // FHCRC
    if ((flg and 0x02) != 0) {
      if (2 > end - bodyStart) return null
      bodyStart += 2
    }

    val deflateEnd = end - 8
    val deflateLen = deflateEnd - bodyStart
    if (deflateLen <= 0) return null
    val expectedIsize = (input[end - 4].toInt() and 0xFF) or
      ((input[end - 3].toInt() and 0xFF) shl 8) or
      ((input[end - 2].toInt() and 0xFF) shl 16) or
      ((input[end - 1].toInt() and 0xFF) shl 24)
    synchronized(lock) {
      if (closed) return null
      return try {
        val totalOut = inflateIntoBufferLocked(input, bodyStart, deflateLen)
        if (totalOut < 0) return null
        // Verify RFC 1952 ISIZE (original size mod 2^32) in O(1) to catch truncated frames.
        if (totalOut != expectedIsize) return null
        consumer(outputBuffer, totalOut)
      } finally {
        maybeShrinkBufferLocked()
      }
    }
  }

  private fun inflateIntoBufferLocked(input: ByteArray, offset: Int, length: Int): Int {
    return try {
      inflater.reset()
      inflater.setInput(input, offset, length)
      var totalOut = 0
      while (!inflater.finished()) {
        if (totalOut == outputBuffer.size) {
          if (outputBuffer.size >= safeMaxCapacity) {
            val probe = inflater.inflate(overflowProbe, 0, 1)
            if (probe > 0) return -1
            if (inflater.finished()) break
            if (inflater.needsInput() || inflater.needsDictionary()) break
            return -1
          }
          val nextSize = (outputBuffer.size * 2).coerceAtMost(safeMaxCapacity)
          outputBuffer = outputBuffer.copyOf(nextSize)
        }
        val n = inflater.inflate(outputBuffer, totalOut, outputBuffer.size - totalOut)
        if (n > 0) {
          totalOut += n
        } else if (inflater.finished()) {
          break
        } else if (inflater.needsInput() || inflater.needsDictionary()) {
          break
        } else {
          break
        }
      }
      if (!inflater.finished()) return -1
      totalOut
    } catch (_: Exception) {
      -1
    } finally {
      // Clear reference to caller's WebSocket ByteArray so idle periods never pin large input buffers.
      runCatching { inflater.setInput(EMPTY_BYTES) }
    }
  }

  private fun maybeShrinkBufferLocked() {
    // Shrink oversized buffer after transient spikes to keep memory low on budget TV boxes.
    if (!closed && outputBuffer.size.toLong() > baseCapacity.toLong() * 4L) {
      outputBuffer = ByteArray(baseCapacity)
    }
  }

  override fun close() {
    synchronized(lock) {
      if (closed) return
      closed = true
      outputBuffer = EMPTY_BYTES
      runCatching { inflater.end() }
    }
  }

  private companion object {
    val EMPTY_BYTES = ByteArray(0)
  }
}
