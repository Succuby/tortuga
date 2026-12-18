package tortuga.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tortuga.common.*

// Tortuga AMOLED palette (PRD §3)
val Abyss = Color(0xFF000000); val Hull = Color(0xFF0D0E0C); val Driftwood = Color(0xFF2A2620); val Seafoam = Color(0xFF6F8F76)
val Clay = Color(0xFF8C7258); val Parchment = Color(0xFFDDD6C7); val Stone = Color(0xFF7A766E); val Rust = Color(0xFFB55D45)

expect fun decodeImage(b: ByteArray): ImageBitmap?
expect fun qrMatrix(text: String): List<BooleanArray>
expect fun nowMs(): Long
@Composable expect fun BackKey(enabled: Boolean, onBack: () -> Unit)

/** One-line messages shown at the bottom of any screen. */
object Toast { val msg = mutableStateOf<String?>(null); fun say(s: String?) { if (!s.isNullOrBlank()) msg.value = s } }

@Composable fun TortugaTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = darkColorScheme(
        background = Abyss, surface = Hull, surfaceVariant = Hull, primary = Seafoam, onPrimary = Abyss, secondary = Clay,
        onBackground = Parchment, onSurface = Parchment, onSurfaceVariant = Stone, outline = Driftwood, error = Rust, surfaceContainer = Hull,
        surfaceContainerHigh = Hull, surfaceContainerHighest = Driftwood
    )
) { Surface(color = Abyss, contentColor = Parchment, modifier = Modifier.fillMaxSize()) { content() } }

fun DrawScope.drawAnchor(c: Color = Seafoam, accent: Color = Clay) {
    val s = size.minDimension / 80f
    val o = Offset((size.width - 80 * s) / 2, (size.height - 80 * s) / 2)
    fun p(x: Float, y: Float) = Offset(o.x + x * s, o.y + y * s)
    val w = 3.6f * s
    drawCircle(c, 6f * s, p(40f, 13f), style = Stroke(3.2f * s))
    drawLine(c, p(40f, 19f), p(40f, 68f), w, StrokeCap.Round)
    drawLine(accent, p(27f, 28f), p(53f, 28f), w, StrokeCap.Round)
    drawPath(Path().apply { moveTo(p(14f, 46f).x, p(14f, 46f).y); cubicTo(p(16f, 60f).x, p(16f, 60f).y, p(27f, 69f).x, p(27f, 69f).y, p(40f, 69f).x, p(40f, 69f).y)
        cubicTo(p(53f, 69f).x, p(53f, 69f).y, p(64f, 60f).x, p(64f, 60f).y, p(66f, 46f).x, p(66f, 46f).y) }, c, style = Stroke(w, cap = StrokeCap.Round))
    for (t in listOf(listOf(9f, 50f, 14f, 42f, 20f, 49f), listOf(71f, 50f, 66f, 42f, 60f, 49f)))
        drawPath(Path().apply { moveTo(p(t[0], t[1]).x, p(t[0], t[1]).y); lineTo(p(t[2], t[3]).x, p(t[2], t[3]).y); lineTo(p(t[4], t[5]).x, p(t[4], t[5]).y); close() }, c)
}

class AnchorPainter(private val bg: Color? = null) : Painter() {
    override val intrinsicSize = Size(64f, 64f)
    override fun DrawScope.onDraw() { bg?.let { drawRoundRect(it, cornerRadius = CornerRadius(size.width / 5)) }; drawAnchor() }
}

@Composable fun Anchor(size: Int = 36) = Canvas(Modifier.size(size.dp)) { drawAnchor() }

/** Illustrated device: phone, tablet or foldable, drawn from its kind and model name. */
@Composable fun DeviceArt(d: DeviceInfo, modifier: Modifier = Modifier.size(64.dp, 92.dp)) = Canvas(modifier) {
    val fold = d.name.contains("Fold", true) || d.model.contains("F9", true)
    val tablet = d.kind == "tablet" || d.name.contains("Tab", true) || d.name.contains("iPad", true)
    val h = size.height * 0.94f
    val w = when { tablet -> h * 0.72f; fold -> h * 0.74f; else -> h * 0.5f }.coerceAtMost(size.width * 0.98f)
    val tl = Offset((size.width - w) / 2, (size.height - h) / 2)
    val r = CornerRadius(w * 0.12f)
    drawRoundRect(Hull, tl, Size(w, h), r); drawRoundRect(Seafoam, tl, Size(w, h), r, style = Stroke(2.dp.toPx()))
    val m = w * 0.08f
    drawRoundRect(Color(0xFF151713), tl + Offset(m, m * 1.4f), Size(w - 2 * m, h - m * 2.8f), CornerRadius(w * 0.05f))
    if (fold) drawLine(Clay, tl + Offset(w / 2, m), tl + Offset(w / 2, h - m), 1.5.dp.toPx())
    drawCircle(Clay, w * 0.035f, tl + Offset(if (fold) w * 0.75f else w / 2, m * 0.75f))
    drawLine(Driftwood, tl + Offset(w * 0.35f, h - m * 0.7f), tl + Offset(w * 0.65f, h - m * 0.7f), 2.dp.toPx(), StrokeCap.Round)
}

@Composable fun Pill(text: String, color: Color = Seafoam) = Text(
    text, color = color, fontSize = 12.sp,
    modifier = Modifier.border(1.dp, color.copy(alpha = .6f), RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 3.dp)
)

fun presenceColor(p: Presence) = when (p) { Presence.HOME, Presence.LOCAL -> Seafoam; Presence.REMOTE -> Clay; Presence.OFFLINE -> Stone }

fun ago(t: Long): String {
    if (t <= 0) return "never"
    val m = (nowMs() - t) / 60_000
    return when { m < 2 -> "just now"; m < 60 -> "$m min ago"; m < 48 * 60 -> "${m / 60} h ago"; else -> "${m / 1440} days ago" }
}

@Composable fun Card(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) = Column(
    modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Hull).border(1.dp, Driftwood, RoundedCornerShape(18.dp))
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(16.dp), content = content
)

@Composable fun Btn(text: String, primary: Boolean = true, color: Color = Seafoam, onClick: () -> Unit) =
    if (primary) Button(onClick, colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Abyss), shape = RoundedCornerShape(14.dp)) { Text(text, fontWeight = FontWeight.Medium) }
    else OutlinedButton(onClick, shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, Driftwood), colors = ButtonDefaults.outlinedButtonColors(contentColor = color)) { Text(text) }

/** Compact circular progress ring (FR-1). */
@Composable fun ProgressRing(p: Progress, sub: String = "Tap to Sync Now", onClick: () -> Unit = {}) = Card(onClick = onClick) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val st = Stroke(8.dp.toPx(), cap = StrokeCap.Round); val inset = 4.dp.toPx()
                val tl = Offset(inset, inset); val sz = Size(size.width - 2 * inset, size.height - 2 * inset)
                drawArc(Driftwood, 0f, 360f, false, tl, sz, style = Stroke(8.dp.toPx()))
                drawArc(Seafoam, -90f, 360f * p.pct / 100f, false, tl, sz, style = st)
            }
            Text("${p.pct}%", fontSize = 18.sp)
        }
        Spacer(Modifier.width(16.dp))
        Column {
            Text(if (p.active) "Backing up" else "Up to date", fontSize = 18.sp)
            if (p.total > 0) Text("${p.done} / ${p.total} items" + if (p.active) " · ${p.mode}" else "", color = Stone, fontSize = 13.sp)
            Text(if (p.active) p.note else "Last backup ${ago(p.lastRun)}", color = Stone, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = Seafoam, fontSize = 13.sp)
        }
    }
}

@Composable fun QrView(text: String, modifier: Modifier = Modifier.size(260.dp)) {
    val m = remember(text) { qrMatrix(text) }
    Canvas(modifier.background(Parchment).padding(10.dp)) {
        val n = m.size; val c = size.minDimension / n
        for (y in 0 until n) for (x in 0 until n) if (m[y][x]) drawRect(Abyss, Offset(x * c, y * c), Size(c + .5f, c + .5f))
    }
}

@Composable fun Thumb(vault: Vault, item: Item, modifier: Modifier) {
    val img by produceState<ImageBitmap?>(null, item.sha) { value = vault.thumb(item)?.let(::decodeImage) }
    Box(modifier.clip(RoundedCornerShape(6.dp)).background(Hull)) {
        img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (item.cat == Cat.VIDEO) Text("▶", color = Parchment, modifier = Modifier.align(Alignment.Center))
        if (item.fav) Text("♥", color = Clay, fontSize = 12.sp, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
    }
}

@Composable fun ToastHost(modifier: Modifier) {
    val m by Toast.msg
    LaunchedEffect(m) { if (m != null) { kotlinx.coroutines.delay(3500); Toast.msg.value = null } }
    m?.let { Text(it, color = Parchment, modifier = modifier.padding(16.dp).clip(RoundedCornerShape(12.dp)).background(Driftwood).padding(14.dp)) }
}
