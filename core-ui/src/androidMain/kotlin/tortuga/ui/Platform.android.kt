package tortuga.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

actual fun decodeImage(b: ByteArray): ImageBitmap? = runCatching {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(b, 0, b.size, o)
    var s = 1; while (o.outWidth / s > 2560 || o.outHeight / s > 2560) s *= 2
    BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inSampleSize = s })?.asImageBitmap()
}.getOrNull()

actual fun qrMatrix(text: String): List<BooleanArray> = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0).let { m -> List(m.height) { y -> BooleanArray(m.width) { x -> m[x, y] } } }
actual fun nowMs() = System.currentTimeMillis()
@Composable actual fun BackKey(enabled: Boolean, onBack: () -> Unit) = BackHandler(enabled, onBack)
