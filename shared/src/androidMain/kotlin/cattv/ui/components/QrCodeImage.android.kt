package cattv.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
actual fun QrCodeImage(
  data: String,
  modifier: Modifier,
) {
  val matrix by produceState<BitMatrix?>(initialValue = null, key1 = data) {
    value = if (data.isBlank()) {
      null
    } else {
      withContext(Dispatchers.Default) { encodeQrBitMatrix(data) }
    }
  }
  val bitMatrix = matrix ?: return
  Canvas(
    modifier = modifier.semantics { contentDescription = "QR" },
  ) {
    drawRect(color = Color.White)
    val cols = bitMatrix.width
    val rows = bitMatrix.height
    if (cols <= 0 || rows <= 0) return@Canvas
    val side = minOf(size.width, size.height)
    val cellSize = side / maxOf(cols, rows).toFloat()
    val offsetX = (size.width - cellSize * cols) * 0.5f
    val offsetY = (size.height - cellSize * rows) * 0.5f
    val drawH = cellSize + 0.5f
    val singleModuleSize = Size(cellSize + 0.5f, drawH)

    for (y in 0 until rows) {
      val top = offsetY + y * cellSize
      var x = 0
      while (x < cols) {
        if (!bitMatrix.get(x, y)) {
          x += 1
          continue
        }
        val runStart = x
        while (x < cols && bitMatrix.get(x, y)) {
          x += 1
        }
        val runLen = x - runStart
        drawRect(
          color = Color.Black,
          topLeft = Offset(offsetX + runStart * cellSize, top),
          size = if (runLen == 1) singleModuleSize else Size(runLen * cellSize + 0.5f, drawH),
        )
      }
    }
  }
}

private fun encodeQrBitMatrix(data: String): BitMatrix? {
  if (data.isBlank()) return null
  val hints = mapOf(
    EncodeHintType.CHARACTER_SET to "UTF-8",
    EncodeHintType.MARGIN to 1,
  )
  return runCatching {
    QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 0, 0, hints)
  }.getOrNull()
}
