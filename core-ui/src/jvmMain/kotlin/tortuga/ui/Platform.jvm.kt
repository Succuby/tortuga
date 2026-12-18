package tortuga.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.jetbrains.skia.Image

actual fun decodeImage(b: ByteArray): ImageBitmap? = runCatching { Image.makeFromEncoded(b).toComposeImageBitmap() }.getOrNull()
actual fun qrMatrix(text: String): List<BooleanArray> = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0).let { m -> List(m.height) { y -> BooleanArray(m.width) { x -> m[x, y] } } }
actual fun nowMs() = System.currentTimeMillis()
@Composable actual fun BackKey(enabled: Boolean, onBack: () -> Unit) {}
