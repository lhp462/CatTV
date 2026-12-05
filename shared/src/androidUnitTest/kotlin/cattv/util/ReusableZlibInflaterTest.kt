package cattv.util

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReusableZlibInflaterTest {
  private fun compressZlib(input: ByteArray): ByteArray {
    val deflater = Deflater()
    deflater.setInput(input)
    deflater.finish()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(1024)
    while (!deflater.finished()) {
      val n = deflater.deflate(buf)
      if (n > 0) out.write(buf, 0, n)
    }
    deflater.end()
    return out.toByteArray()
  }

  private fun compressGzip(input: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(input) }
    return out.toByteArray()
  }

  @Test
  fun zlibAndGzipRoundtripAndPostCloseSafety() {
    val payload = "CatTV弹幕测试消息1234567890".repeat(40).toByteArray(Charsets.UTF_8)

    ReusableZlibInflater(nowrap = false, initialCapacity = 1024, maxCapacity = 8192).use { inf ->
      val zlib = compressZlib(payload)
      val decoded = inf.inflateZlib(zlib) { buf, len -> String(buf, 0, len, Charsets.UTF_8) }
      assertEquals(String(payload, Charsets.UTF_8), decoded)
      inf.close()
      assertNull(inf.inflateZlib(zlib) { _, len -> len })
    }

    ReusableZlibInflater(nowrap = true, initialCapacity = 1024, maxCapacity = 8192).use { inf ->
      val gzip = compressGzip(payload)
      val decoded = inf.inflateGzip(gzip) { buf, len -> String(buf, 0, len, Charsets.UTF_8) }
      assertEquals(String(payload, Charsets.UTF_8), decoded)

      // Corrupt GZIP trailer ISIZE -> must reject.
      val badIsize = gzip.copyOf()
      badIsize[badIsize.size - 1] = (badIsize[badIsize.size - 1].toInt() xor 0xFF).toByte()
      assertNull(inf.inflateGzip(badIsize) { _, len -> len })
    }
  }

  @Test
  fun enforcesExactMaxCapacityBoundary() {
    val exact = ByteArray(2048) { (it and 0x7F).toByte() }
    val tooBig = ByteArray(2049) { (it and 0x7F).toByte() }

    ReusableZlibInflater(nowrap = false, initialCapacity = 1024, maxCapacity = 2048).use { inf ->
      val okLen = inf.inflateZlib(compressZlib(exact)) { _, len -> len }
      assertEquals(2048, okLen)

      val rejected = inf.inflateZlib(compressZlib(tooBig)) { _, len -> len }
      assertNull(rejected)
    }
  }

  @Test
  fun deliversPayloadLargerThanFourTimesInitialCapacityAndShrinksAfterConsumer() {
    val largePayload = ByteArray(5000) { i -> ((i * 31 + 7) and 0xFF).toByte() }
    val smallPayload = "small-after-spike".toByteArray(Charsets.UTF_8)

    ReusableZlibInflater(nowrap = false, initialCapacity = 1024, maxCapacity = 8192).use { inf ->
      var seenLargeBufSize = 0
      val decodedLarge = inf.inflateZlib(compressZlib(largePayload)) { buf, len ->
        seenLargeBufSize = buf.size
        assertEquals(largePayload.size, len)
        buf.copyOf(len)
      }
      assertTrue("expected expanded buffer during consumer, got $seenLargeBufSize", seenLargeBufSize >= largePayload.size)
      assertArrayEquals(largePayload, decodedLarge)

      var seenShrunkBufSize = 0
      val decodedSmall = inf.inflateZlib(compressZlib(smallPayload)) { buf, len ->
        seenShrunkBufSize = buf.size
        buf.copyOf(len)
      }
      assertEquals(1024, seenShrunkBufSize)
      assertArrayEquals(smallPayload, decodedSmall)
    }

    ReusableZlibInflater(nowrap = true, initialCapacity = 1024, maxCapacity = 8192).use { inf ->
      var seenLargeBufSize = 0
      val decodedLarge = inf.inflateGzip(compressGzip(largePayload)) { buf, len ->
        seenLargeBufSize = buf.size
        assertEquals(largePayload.size, len)
        buf.copyOf(len)
      }
      assertTrue("expected expanded buffer during consumer, got $seenLargeBufSize", seenLargeBufSize >= largePayload.size)
      assertArrayEquals(largePayload, decodedLarge)

      var seenShrunkBufSize = 0
      val decodedSmall = inf.inflateGzip(compressGzip(smallPayload)) { buf, len ->
        seenShrunkBufSize = buf.size
        buf.copyOf(len)
      }
      assertEquals(1024, seenShrunkBufSize)
      assertArrayEquals(smallPayload, decodedSmall)
    }
  }
}
