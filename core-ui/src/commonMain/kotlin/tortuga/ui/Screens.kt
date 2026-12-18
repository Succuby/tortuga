package tortuga.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import tortuga.common.*

sealed interface Screen {
    data object Home : Screen
    data class Gallery(val dev: String) : Screen
    data class Details(val dev: String) : Screen
    data class Viewer(val items: List<Item>, val index: Int) : Screen
    data class Messages(val item: Item) : Screen
}

/**
 * The whole Tortuga app: Devices Home -> Device Gallery -> More Details (2 steps max).
 * Servers and the partner app plug their own controls into [homeExtras] / [deviceExtras].
 */
@Composable fun TortugaApp(
    vault: Vault, homeExtras: @Composable ColumnScope.() -> Unit = {},
    deviceExtras: @Composable ColumnScope.(DeviceInfo) -> Unit = {}, overlay: @Composable BoxScope.() -> Unit = {}
) = TortugaTheme {
    var stack by remember { mutableStateOf(listOf<Screen>(Screen.Home)) }
    fun go(s: Screen) { stack = stack + s }
    fun back() { if (stack.size > 1) stack = stack.dropLast(1) }
    BackKey(stack.size > 1) { back() }
    val cat by vault.catalog.collectAsState()
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        when (val s = stack.last()) {
            Screen.Home -> Home(vault, cat, homeExtras) { go(Screen.Gallery(it)) }
            is Screen.Gallery -> cat?.devices?.find { it.id == s.dev }?.let { d ->
                Gallery(vault, d, cat!!.items.filter { it.device == d.id }, ::back, { go(Screen.Details(d.id)) }, { l, i -> go(Screen.Viewer(l, i)) }) { deviceExtras(d) }
            } ?: back()
            is Screen.Details -> Details(vault, cat?.items?.filter { it.device == s.dev } ?: emptyList(), ::back, { l, i -> go(Screen.Viewer(l, i)) }) { go(Screen.Messages(it)) }
            is Screen.Viewer -> Viewer(vault, s.items.map { o -> cat?.items?.find { it.id == o.id } ?: o }, s.index, ::back)
            is Screen.Messages -> Messages(vault, s.item, ::back)
        }
        overlay()
        ToastHost(Modifier.align(Alignment.BottomCenter))
    }
}

@Composable private fun Top(title: String, back: (() -> Unit)?, action: (@Composable () -> Unit)? = null) =
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) TextButton(back) { Text("‹", fontSize = 28.sp, color = Parchment) }
        Text(title, fontSize = 20.sp, modifier = Modifier.weight(1f).padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        action?.invoke()
    }

@Composable private fun Home(vault: Vault, cat: Catalog?, extras: @Composable ColumnScope.() -> Unit, open: (String) -> Unit) {
    val presence by vault.presence.collectAsState()
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Anchor(40); Spacer(Modifier.width(10.dp))
            Text("Tortuga", fontSize = 26.sp, modifier = Modifier.weight(1f))
            Box(Modifier.clickable { scope.launch { vault.refresh() } }) { Pill(presence.label, presenceColor(presence)) }
        }
        extras()
        Text("Devices", color = Stone, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
        val devs = cat?.devices ?: emptyList()
        if (devs.isEmpty()) Card { Text("No devices yet.", fontSize = 17.sp); Text("Tap + Add Device on Tortuga and scan the QR code with a phone or tablet.", color = Stone) }
        devs.forEach { d ->
            Card(onClick = { open(d.id) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DeviceArt(d); Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(d.name, fontSize = 19.sp)
                        val items = cat!!.items.count { it.device == d.id && it.deletedAt == 0L }
                        Text("$items files · ${fmtBytes(cat.items.filter { it.device == d.id && it.deletedAt == 0L }.sumOf { it.size })}", color = Stone, fontSize = 13.sp)
                        Text("Last seen ${ago(d.lastSeen)}", color = Stone, fontSize = 13.sp)
                        Pill(presence.label, presenceColor(presence))
                    }
                    Text("›", fontSize = 28.sp, color = Stone)
                }
            }
        }
        Spacer(Modifier.height(60.dp))
    }
}

@Composable private fun Gallery(vault: Vault, d: DeviceInfo, all: List<Item>, back: () -> Unit, details: () -> Unit, view: (List<Item>, Int) -> Unit, extras: @Composable ColumnScope.() -> Unit) {
    var tab by remember { mutableStateOf(0) }
    val live = all.filter { it.deletedAt == 0L }
    val list = when (tab) { 0 -> live.filter { it.cat == Cat.PHOTO }; 1 -> live.filter { it.cat == Cat.VIDEO }; else -> live.filter { it.fav && it.isMedia } }.sortedByDescending { it.taken }
    Column(Modifier.fillMaxSize()) {
        Top(d.name, back) { TextButton(details) { Text("More Details", color = Seafoam) } }
        Column(Modifier.padding(horizontal = 12.dp)) { extras() }
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Photos", "Videos", "Favorites").forEachIndexed { i, t -> Chip(t, tab == i) { tab = i } }
        }
        if (list.isEmpty()) Text("Nothing here yet.", color = Stone, modifier = Modifier.padding(24.dp))
        LazyVerticalGrid(GridCells.Adaptive(108.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            list.groupBy { monthLabel(it.taken) }.forEach { (month, items) ->
                item(span = { GridItemSpan(maxLineSpan) }) { Text(month, color = Stone, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)) }
                items(items, key = { it.id }) { it2 -> Thumb(vault, it2, Modifier.aspectRatio(1f).clickable { view(list, list.indexOf(it2)) }) }
            }
        }
    }
}

@Composable fun Chip(t: String, on: Boolean, onClick: () -> Unit) = Text(
    t, color = if (on) Abyss else Parchment, fontSize = 14.sp,
    modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) Seafoam else Hull).border(1.dp, Driftwood, RoundedCornerShape(50))
        .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp)
)

@Composable private fun Viewer(vault: Vault, items: List<Item>, start: Int, back: () -> Unit) {
    if (items.isEmpty()) { back(); return }
    val pager = rememberPagerState(start.coerceIn(0, items.lastIndex)) { items.size }
    val scope = rememberCoroutineScope()
    val item = items[pager.currentPage.coerceAtMost(items.lastIndex)]
    Column(Modifier.fillMaxSize().background(Abyss)) {
        Top("${dateLabel(item.taken)} · ${fmtBytes(item.size)}", back)
        HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth()) { ViewerPage(vault, items[it]) }
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            TextButton({ scope.launch { vault.setFav(item, !item.fav) } }) { Text(if (item.fav) "♥ Favorite" else "♡ Favorite", color = Clay) }
            TextButton({ scope.launch { Toast.say(vault.save(item)) } }) { Text(vault.saveLabel, color = Seafoam) }
            TextButton({ scope.launch { vault.delete(item); Toast.say("Moved to Recently Deleted (30 days)") } }) { Text("Delete", color = Rust) }
        }
    }
}

@Composable private fun ViewerPage(vault: Vault, item: Item) {
    val scope = rememberCoroutineScope()
    var thumb by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
    var full by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
    var waking by remember(item.id) { mutableStateOf(false) }
    var job by remember(item.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    LaunchedEffect(item.id) {
        thumb = vault.thumb(item)?.let(::decodeImage)
        if (item.cat == Cat.PHOTO) job = scope.launch { full = vault.full(item) { waking = it }?.let { withContext(Dispatchers.Default) { decodeImage(it) } } }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        (full ?: thumb)?.let { Image(it, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        if (item.cat != Cat.PHOTO) Btn(if (item.cat == Cat.VIDEO) "▶  Play" else "Open") { scope.launch { Toast.say(vault.open(item)) } }
        if (waking) Card(Modifier.padding(40.dp).width(240.dp)) {
            Text("Waking Drive...", fontSize = 17.sp); Text("The storage drive is spinning up.", color = Stone, fontSize = 13.sp)
            TextButton({ job?.cancel(); waking = false }) { Text("Cancel", color = Rust) }
        }
    }
}

private val folders = listOf(
    "Photos & Videos" to setOf(Cat.PHOTO, Cat.VIDEO), "Messages" to setOf(Cat.SMS),
    "Documents & Downloads" to setOf(Cat.DOC, Cat.DOWNLOAD, Cat.OTHER), "Voice Notes" to setOf(Cat.VOICE), "Recently Deleted" to emptySet()
)

@Composable private fun Details(vault: Vault, all: List<Item>, back: () -> Unit, view: (List<Item>, Int) -> Unit, sms: (Item) -> Unit) {
    var folder by remember { mutableStateOf(0) }
    var q by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val trash = folder == folders.lastIndex
    val list = all.filter { if (trash) it.deletedAt > 0 else it.deletedAt == 0L && it.cat in folders[folder].second }
        .filter { q.isBlank() || it.path.contains(q, true) }.sortedByDescending { it.taken }
    Column(Modifier.fillMaxSize()) {
        Top("More Details", back)
        OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp), placeholder = { Text("Search files") }, singleLine = true, shape = RoundedCornerShape(14.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            folders.forEachIndexed { i, (n, cats) ->
                val c = if (i == folders.lastIndex) all.count { it.deletedAt > 0 } else all.count { it.deletedAt == 0L && it.cat in cats }
                Chip("$n  $c", folder == i) { folder = i }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(list, key = { it.id }) { it2 ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Hull).clickable {
                    when {
                        trash -> {}
                        it2.cat == Cat.SMS -> sms(it2)
                        it2.isMedia -> list.filter { it.isMedia }.let { m -> view(m, m.indexOf(it2)) }
                        else -> scope.launch { Toast.say(vault.open(it2)) }
                    }
                }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (it2.isMedia) Thumb(vault, it2, Modifier.size(44.dp)) else Text(icon(it2.cat), fontSize = 22.sp, modifier = Modifier.width(44.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(it2.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (trash) "${TRASH_DAYS - ((nowMs() - it2.deletedAt) / 86_400_000L)} days left · ${fmtBytes(it2.size)}" else "${dateLabel(it2.taken)} · ${fmtBytes(it2.size)}",
                            color = Stone, fontSize = 12.sp)
                    }
                    if (trash) TextButton({ scope.launch { vault.undelete(it2); Toast.say("Restored") } }) { Text("Restore", color = Seafoam) }
                }
            }
        }
    }
}

private fun icon(cat: String) = when (cat) { Cat.SMS -> "✉"; Cat.VOICE -> "🎙"; Cat.DOWNLOAD -> "⬇"; else -> "📄" }

@Composable private fun Messages(vault: Vault, item: Item, back: () -> Unit) {
    val msgs by produceState<List<Sms>?>(null, item.id) {
        value = vault.full(item) {}?.let { b -> runCatching { JSON.decodeFromString(ListSerializer(Sms.serializer()), b.decodeToString()) }.getOrNull() } ?: emptyList()
    }
    Column(Modifier.fillMaxSize()) {
        Top("Messages · ${item.name.removeSuffix(".json")}", back)
        when {
            msgs == null -> Text("Loading...", color = Stone, modifier = Modifier.padding(16.dp))
            msgs!!.isEmpty() -> Text("Messages open when you're home or on Tailscale.", color = Stone, modifier = Modifier.padding(16.dp))
            else -> LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(msgs!!.sortedBy { it.d }) { m ->
                    val mine = m.t == 2
                    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
                        Column(Modifier.fillMaxWidth(.82f).clip(RoundedCornerShape(14.dp)).background(if (mine) Driftwood else Hull).padding(10.dp)) {
                            Text(m.a + " · " + dateLabel(m.d), color = Stone, fontSize = 11.sp); Text(m.b)
                        }
                    }
                }
            }
        }
    }
}
