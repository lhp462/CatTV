package cattv.platform.douyin

import cattv.repo.DanmakuMessage
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DouyinProtoLiteTest {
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

  private fun writeLen(out: ByteArrayOutputStream, field: Int, bytes: ByteArray) {
    writeVarint(out, ((field shl 3) or 2).toLong())
    writeVarint(out, bytes.size.toLong())
    out.write(bytes)
  }

  private fun writeStr(out: ByteArrayOutputStream, field: Int, s: String) {
    writeLen(out, field, s.toByteArray(Charsets.UTF_8))
  }

  private fun writeVarintField(out: ByteArrayOutputStream, field: Int, v: Long) {
    writeVarint(out, ((field shl 3) or 0).toLong())
    writeVarint(out, v)
  }

  private fun buildChatMessageEntry(nick: String, content: String): ByteArray {
    val user = ByteArrayOutputStream().apply { writeStr(this, 3, nick) }.toByteArray()
    val chatPayload = ByteArrayOutputStream().apply {
      writeLen(this, 2, user)
      writeStr(this, 3, content)
    }.toByteArray()
    return ByteArrayOutputStream().apply {
      writeStr(this, 1, "WebcastChatMessage")
      writeLen(this, 2, chatPayload)
    }.toByteArray()
  }

  @Test
  fun isolatedCorruptedMessageDoesNotDropSiblingsOrAck() {
    val good1 = buildChatMessageEntry("小明", "第一条弹幕")
    // Malformed inner message declaring impossible length
    val bad = byteArrayOf(
      ((1 shl 3) or 2).toByte(),
      18,
      *"WebcastChatMessage".toByteArray(),
      ((2 shl 3) or 2).toByte(),
      0x7F, // declares 127 bytes but ends immediately
    )
    val good2 = buildChatMessageEntry("小红", "第二条弹幕")

    val response = ByteArrayOutputStream().apply {
      writeLen(this, 1, good1)
      writeLen(this, 1, bad)
      writeLen(this, 1, good2)
      writeStr(this, 5, "internal-ext-token")
      writeVarintField(this, 9, 1L)
    }.toByteArray()

    val chats = ArrayList<DanmakuMessage>()
    var ackExt: String? = null
    DouyinProtoLite.processDecompressedResponse(
      data = response,
      length = response.size,
      roomId = "room1",
      onAckNeeded = { off, len -> ackExt = String(response, off, len, Charsets.UTF_8) },
      onChat = { chats.add(it) },
    )

    assertEquals(2, chats.size)
    assertEquals("小明", chats[0].user)
    assertEquals("第一条弹幕", chats[0].content)
    assertEquals("小红", chats[1].user)
    assertEquals("第二条弹幕", chats[1].content)
    assertTrue(ackExt == "internal-ext-token")
  }
}
