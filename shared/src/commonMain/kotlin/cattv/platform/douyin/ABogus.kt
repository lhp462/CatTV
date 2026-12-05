package cattv.platform.douyin

import cattv.sync.currentEpochMillis
import kotlin.concurrent.Volatile
import kotlin.math.ceil
import kotlin.random.Random

private val ENCODING_TABLE_S0 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=".toCharArray()
private val ENCODING_TABLE_S1 = "Dkdpgh4ZKsQB80/Mfvw36XI1R25+WUAlEi7NLboqYTOPuzmFjJnryx9HVGcaStCe=".toCharArray()
private val ENCODING_TABLE_S2 = "Dkdpgh4ZKsQB80/Mfvw36XI1R25-WUAlEi7NLboqYTOPuzmFjJnryx9HVGcaStCe=".toCharArray()
private val ENCODING_TABLE_S3 = "ckdp1h4ZKsUB80/Mfvw36XIgR25+WQAlEi7NLboqYTOPuzmFjJnryx9HVGDaStCe".toCharArray()
private val ENCODING_TABLE_S4 = "Dkdpgh2ZmsQB80/MfvV36XI1R45-WUAlEixNLwoqYTOPuzKFjJnry79HbGcaStCe".toCharArray()

private val BASE64_MASKS = intArrayOf(0xFC0000, 0x3F000, 0xFC0, 0x3F)
private val BASE64_SHIFTS = intArrayOf(18, 12, 6, 0)
private val UA_RC4_KEY = charArrayOf(0.toChar(), 1.toChar(), 14.toChar())
private val BB_RC4_KEY = charArrayOf(121.toChar())
private const val WINDOW_ENV_STR = "1920|1080|1920|1040|0|30|0|0|1872|92|1920|1040|1857|92|1|24|Win32"

private val BB_INDICES = intArrayOf(
  18, 20, 52, 26, 30, 34, 58, 38, 40, 53, 42, 21,
  27, 54, 55, 31, 35, 57, 39, 41, 43, 22, 28, 32,
  60, 36, 23, 29, 33, 37, 44, 45, 59, 46, 47, 48,
  49, 50, 24, 25, 65, 66, 70, 71,
)

private val CUS_HASH: ByteArray by lazy {
  val sm3 = Sm3()
  sm3.sumBytes(sm3.sumBytes("cus".encodeToByteArray()))
}

private data class CachedUaHash(
  val userAgent: String,
  val hash: ByteArray,
)

@Volatile
private var cachedUaHash: CachedUaHash? = null

private fun resolveUaHash(sm3: Sm3, userAgent: String): ByteArray {
  val prev = cachedUaHash
  if (prev != null && prev.userAgent == userAgent) return prev.hash
  val computed = sm3.sumBytes(resultEncrypt(rc4Encrypt(userAgent, UA_RC4_KEY), "s3").encodeToByteArray())
  cachedUaHash = CachedUaHash(userAgent, computed)
  return computed
}

private fun generateRandomPrefix(random: Random = Random.Default): String {
  val out = CharArray(12)
  fun fillQuad(offset: Int, randomNum: Int, opt0: Int, opt1: Int) {
    val byte1 = randomNum and 0xFF
    val byte2 = (randomNum shr 8) and 0xFF
    out[offset] = ((byte1 and 170) or (opt0 and 85)).toChar()
    out[offset + 1] = ((byte1 and 85) or (opt0 and 170)).toChar()
    out[offset + 2] = ((byte2 and 170) or (opt1 and 85)).toChar()
    out[offset + 3] = ((byte2 and 85) or (opt1 and 170)).toChar()
  }
  fillQuad(0, random.nextInt(10_000), 3, 45)
  fillQuad(4, random.nextInt(10_000), 1, 0)
  fillQuad(8, random.nextInt(10_000), 1, 5)
  return out.concatToString()
}

private fun rc4Encrypt(plaintext: CharSequence, key: CharArray): String {
  if (key.isEmpty()) return plaintext.toString()

  val s = IntArray(256) { it }
  var j = 0
  for (i in 0 until 256) {
    j = (j + s[i] + (key[i % key.size].code and 0xFF)) and 0xFF
    val tmp = s[i]
    s[i] = s[j]
    s[j] = tmp
  }

  var i = 0
  j = 0
  val len = plaintext.length
  val out = CharArray(len)
  for (idx in 0 until len) {
    i = (i + 1) and 0xFF
    j = (j + s[i]) and 0xFF
    val tmp = s[i]
    s[i] = s[j]
    s[j] = tmp
    val t = (s[i] + s[j]) and 0xFF
    val o = (plaintext[idx].code and 0xFF) xor s[t]
    out[idx] = (o and 0xFF).toChar()
  }
  return out.concatToString()
}

private fun leftRotate(x: Int, n: Int): Int {
  val r = n and 31
  if (r == 0) return x
  return (x shl r) or (x ushr (32 - r))
}

private fun getTJ(j: Int): Int = if (j < 16) 0x79CC4519 else 0x7A879D8A

private fun ffJ(j: Int, x: Int, y: Int, z: Int): Int =
  if (j < 16) x xor y xor z else (x and y) or (x and z) or (y and z)

private fun ggJ(j: Int, x: Int, y: Int, z: Int): Int =
  if (j < 16) x xor y xor z else (x and y) or (x.inv() and z)

/**
 * Zero-boxing primitive-array SM3 implementation.
 */
private class Sm3 {
  private val reg = IntArray(8)
  private val blockBuf = ByteArray(64)
  private val w = IntArray(132)
  private var bufLen = 0
  private var totalSize = 0L

  private fun reset() {
    reg[0] = 1937774191
    reg[1] = 1226093241
    reg[2] = 388252375
    reg[3] = -628488704
    reg[4] = -1452330820
    reg[5] = 372324522
    reg[6] = -477237683
    reg[7] = -1325724082
    bufLen = 0
    totalSize = 0L
  }

  private fun write(data: ByteArray) {
    totalSize += data.size.toLong()
    var offset = 0
    while (offset < data.size) {
      val needed = 64 - bufLen
      val take = minOf(needed, data.size - offset)
      data.copyInto(blockBuf, destinationOffset = bufLen, startIndex = offset, endIndex = offset + take)
      bufLen += take
      offset += take
      if (bufLen == 64) {
        compressBlock(blockBuf)
        bufLen = 0
      }
    }
  }

  private fun finishAndCompress() {
    val bitLength = totalSize * 8L
    blockBuf[bufLen++] = 0x80.toByte()
    if (bufLen > 56) {
      while (bufLen < 64) blockBuf[bufLen++] = 0
      compressBlock(blockBuf)
      bufLen = 0
    }
    while (bufLen < 56) blockBuf[bufLen++] = 0
    for (i in 0 until 8) {
      blockBuf[63 - i] = ((bitLength ushr (i * 8)) and 0xFF).toByte()
    }
    compressBlock(blockBuf)
    bufLen = 0
  }

  private fun compressBlock(block: ByteArray) {
    for (t in 0 until 16) {
      val i = t shl 2
      w[t] =
        ((block[i].toInt() and 0xFF) shl 24) or
          ((block[i + 1].toInt() and 0xFF) shl 16) or
          ((block[i + 2].toInt() and 0xFF) shl 8) or
          (block[i + 3].toInt() and 0xFF)
    }
    for (j in 16 until 68) {
      var a = w[j - 16] xor w[j - 9] xor leftRotate(w[j - 3], 15)
      a = a xor leftRotate(a, 15) xor leftRotate(a, 23)
      w[j] = a xor leftRotate(w[j - 13], 7) xor w[j - 6]
    }
    for (j in 0 until 64) {
      w[j + 68] = w[j] xor w[j + 4]
    }

    var a = reg[0]
    var b = reg[1]
    var c = reg[2]
    var d = reg[3]
    var e = reg[4]
    var f = reg[5]
    var g = reg[6]
    var h = reg[7]

    for (j in 0 until 64) {
      val ss1 = leftRotate(leftRotate(a, 12) + e + leftRotate(getTJ(j), j), 7)
      val ss2 = ss1 xor leftRotate(a, 12)
      val tt1 = ffJ(j, a, b, c) + d + ss2 + w[j + 68]
      val tt2 = ggJ(j, e, f, g) + h + ss1 + w[j]

      d = c
      c = leftRotate(b, 9)
      b = a
      a = tt1
      h = g
      g = leftRotate(f, 19)
      f = e
      e = tt2 xor leftRotate(tt2, 9) xor leftRotate(tt2, 17)
    }

    reg[0] = reg[0] xor a
    reg[1] = reg[1] xor b
    reg[2] = reg[2] xor c
    reg[3] = reg[3] xor d
    reg[4] = reg[4] xor e
    reg[5] = reg[5] xor f
    reg[6] = reg[6] xor g
    reg[7] = reg[7] xor h
  }

  fun sumBytes(data: ByteArray): ByteArray {
    reset()
    write(data)
    finishAndCompress()
    val out = ByteArray(32)
    var offset = 0
    for (i in 0 until 8) {
      val c = reg[i]
      out[offset++] = ((c ushr 24) and 0xFF).toByte()
      out[offset++] = ((c ushr 16) and 0xFF).toByte()
      out[offset++] = ((c ushr 8) and 0xFF).toByte()
      out[offset++] = (c and 0xFF).toByte()
    }
    return out
  }
}

private fun getLongInt(roundNum: Int, longStr: String): Int {
  val i = roundNum * 3
  val len = longStr.length
  val b1 = if (i < len) longStr[i].code else 0
  val b2 = if (i + 1 < len) longStr[i + 1].code else 0
  val b3 = if (i + 2 < len) longStr[i + 2].code else 0
  return (b1 shl 16) or (b2 shl 8) or b3
}

private fun resultEncrypt(longStr: String, tableNum: String): String {
  val table = when (tableNum) {
    "s1" -> ENCODING_TABLE_S1
    "s2" -> ENCODING_TABLE_S2
    "s3" -> ENCODING_TABLE_S3
    "s4" -> ENCODING_TABLE_S4
    else -> ENCODING_TABLE_S0
  }

  val charLen = longStr.length
  var roundNum = 0
  var longInt = getLongInt(0, longStr)
  val totalChars = ceil((charLen / 3.0) * 4.0).toInt()
  val out = CharArray(totalChars)
  for (i in 0 until totalChars) {
    val nextRound = i ushr 2
    if (nextRound != roundNum) {
      roundNum = nextRound
      longInt = getLongInt(roundNum, longStr)
    }
    val idx = i and 3
    val charIndex = ((longInt and BASE64_MASKS[idx]) ushr BASE64_SHIFTS[idx]) and 0x3F
    out[i] = table[charIndex]
  }
  return out.concatToString()
}

private fun generateRc4BbStr(
  sm3: Sm3,
  urlSearchParams: String,
  userAgent: String,
  windowEnvStr: String,
  suffix: String,
  arg0: Int,
  arg1: Int,
  arg2: Int,
): String {
  val startTime = currentEpochMillis()
  val urlList = sm3.sumBytes(sm3.sumBytes((urlSearchParams + suffix).encodeToByteArray()))
  val cus = if (suffix == "cus") CUS_HASH else sm3.sumBytes(sm3.sumBytes(suffix.encodeToByteArray()))
  val ua = resolveUaHash(sm3, userAgent)
  val endTime = startTime + Random.nextLong(50L, 180L)

  val b = LongArray(80)
  b[8] = 3L
  b[10] = endTime
  b[16] = startTime
  b[18] = 44L

  b[20] = (startTime shr 24) and 255L
  b[21] = (startTime shr 16) and 255L
  b[22] = (startTime shr 8) and 255L
  b[23] = startTime and 255L
  b[24] = (startTime / 4294967296L) and 255L
  b[25] = (startTime / 1099511627776L) and 255L

  val a0 = arg0.toLong()
  b[26] = (a0 shr 24) and 255L
  b[27] = (a0 shr 16) and 255L
  b[28] = (a0 shr 8) and 255L
  b[29] = a0 and 255L

  b[30] = (arg1 / 256).toLong() and 255L
  b[31] = (arg1 % 256).toLong() and 255L

  val a1 = arg1.toLong()
  b[32] = (a1 shr 24) and 255L
  b[33] = (a1 shr 16) and 255L

  val a2 = arg2.toLong()
  b[34] = (a2 shr 24) and 255L
  b[35] = (a2 shr 16) and 255L
  b[36] = (a2 shr 8) and 255L
  b[37] = a2 and 255L

  b[38] = (urlList[21].toInt() and 0xFF).toLong()
  b[39] = (urlList[22].toInt() and 0xFF).toLong()
  b[40] = (cus[21].toInt() and 0xFF).toLong()
  b[41] = (cus[22].toInt() and 0xFF).toLong()
  b[42] = (ua[23].toInt() and 0xFF).toLong()
  b[43] = (ua[24].toInt() and 0xFF).toLong()

  b[44] = (endTime shr 24) and 255L
  b[45] = (endTime shr 16) and 255L
  b[46] = (endTime shr 8) and 255L
  b[47] = endTime and 255L
  b[48] = b[8]
  b[49] = (endTime / 4294967296L) and 255L
  b[50] = (endTime / 1099511627776L) and 255L

  val pageId = 110624L
  b[51] = pageId
  b[52] = (pageId shr 24) and 255L
  b[53] = (pageId shr 16) and 255L
  b[54] = (pageId shr 8) and 255L
  b[55] = pageId and 255L

  val aid = 6383L
  b[56] = aid
  b[57] = aid and 255L
  b[58] = (aid shr 8) and 255L
  b[59] = (aid shr 16) and 255L
  b[60] = (aid shr 24) and 255L

  val envLen = windowEnvStr.length.toLong()
  b[64] = envLen
  b[65] = envLen and 255L
  b[66] = (envLen shr 8) and 255L
  b[69] = 0L
  b[70] = 0L
  b[71] = 0L

  val checksum =
    b[18] xor b[20] xor b[26] xor b[30] xor b[38] xor b[40] xor b[42] xor b[21] xor b[27] xor b[31] xor b[35] xor
      b[39] xor b[41] xor b[43] xor b[22] xor b[28] xor b[32] xor b[36] xor b[23] xor b[29] xor b[33] xor b[37] xor
      b[44] xor b[45] xor b[46] xor b[47] xor b[48] xor b[49] xor b[50] xor b[24] xor b[25] xor b[52] xor b[53] xor
      b[54] xor b[55] xor b[57] xor b[58] xor b[59] xor b[60] xor b[65] xor b[66] xor b[70] xor b[71]
  b[72] = checksum

  val totalPlainLen = BB_INDICES.size + windowEnvStr.length + 1
  val plainChars = CharArray(totalPlainLen)
  var pos = 0
  for (idx in BB_INDICES) {
    plainChars[pos++] = (b[idx].toInt() and 0xFF).toChar()
  }
  for (i in 0 until windowEnvStr.length) {
    plainChars[pos++] = (windowEnvStr[i].code and 0xFF).toChar()
  }
  plainChars[pos] = (checksum.toInt() and 0xFF).toChar()

  return rc4Encrypt(plainChars.concatToString(), BB_RC4_KEY)
}

fun generateABogus(query: String, userAgent: String): String {
  val sm3 = Sm3()
  val bb = generateRc4BbStr(
    sm3 = sm3,
    urlSearchParams = query,
    userAgent = userAgent,
    windowEnvStr = WINDOW_ENV_STR,
    suffix = "cus",
    arg0 = 0,
    arg1 = 1,
    arg2 = 14,
  )
  return resultEncrypt(generateRandomPrefix() + bb, "s4") + "="
}
