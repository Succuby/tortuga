package tortuga.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tortuga.common.*

/** Server home controls: Add Device, Share on Wi-Fi, Guest Drop, drives with Safe Eject, alerts. */
@Composable fun ServerPanel(ctrl: ServerControl, vault: Vault, pickFolder: (() -> String?)? = null) {
    val status by ctrl.status.collectAsState()
    val share by ctrl.shareOn.collectAsState()
    val prog by vault.progress.collectAsState()
    var qr by remember { mutableStateOf<Pair<String, String>?>(null) }
    var addDrive by remember { mutableStateOf(false) }

    ProgressRing(prog, "Vault ${status?.name ?: ""} · ${status?.platform ?: ""}")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn("+ Add Device") { qr = "Add a phone or tablet" to ctrl.pairPayload() }
        Btn("Guest Drop", primary = false) { qr = "Guest Drop (24 h)" to ctrl.guestDropUrl() }
    }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text("Share on Wi-Fi", fontSize = 17.sp); Text("Browse from a laptop or TV on this Wi-Fi", color = Stone, fontSize = 13.sp) }
            Switch(share, { ctrl.share(it) }, colors = SwitchDefaults.colors(checkedTrackColor = Seafoam, checkedThumbColor = Abyss))
        }
        if (share) SelectionContainer { Text(ctrl.shareInfo(), color = Clay, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp)) }
    }
    status?.alerts?.forEach { a -> Text("⚠ $a", color = Parchment, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Rust.copy(alpha = .35f)).padding(12.dp)) }
    if (status?.mesh?.isNotEmpty() == true) Text("Remote Vault on: ${status!!.mesh.joinToString()} (Tailscale)", color = Stone, fontSize = 13.sp)

    Text("Storage", color = Stone, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
    val pools = status?.pools ?: emptyList()
    pools.forEach { p -> DriveCard(ctrl, p, pools) }
    Btn("+ Add Drive or Folder", primary = false) { addDrive = true }

    qr?.let { (title, payload) ->
        AlertDialog({ qr = null }, confirmButton = { TextButton({ qr = null }) { Text("Done", color = Seafoam) } }, containerColor = Hull,
            title = { Text(title) }, text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    QrView(payload)
                    Text(if (payload.startsWith("tortuga:")) "On the phone, open Tortuga Remote and tap Scan. Valid 10 minutes." else "Guests scan this with their camera to send you files.\n$payload",
                        color = Stone, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
                }
            })
    }
    if (addDrive) AlertDialog({ addDrive = false }, confirmButton = {
        if (pickFolder != null) TextButton({ pickFolder()?.let { ctrl.addPool(Pool("", "", it)) }; addDrive = false }) { Text("Choose a folder...", color = Seafoam) }
    }, dismissButton = { TextButton({ addDrive = false }) { Text("Close", color = Stone) } }, containerColor = Hull, title = { Text("Add storage") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val vols = remember { ctrl.volumes() }
            if (vols.isEmpty()) Text("No drives found. Plug in a USB drive or hub.", color = Stone)
            vols.forEach { v ->
                Card(onClick = { ctrl.addPool(Pool("", v.label, v.path + (if (v.path.endsWith("/") || v.path.endsWith("\\")) "" else "/") + "Tortuga")); addDrive = false }) {
                    Text(v.label); Text("${v.path} · ${fmtBytes(v.free)} free of ${fmtBytes(v.total)}", color = Stone, fontSize = 13.sp)
                }
            }
        }
    })
}

@Composable private fun DriveCard(ctrl: ServerControl, p: Pool, all: List<Pool>) = Card {
    var msg by remember { mutableStateOf<String?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (p.removable) "⛁" else "▣", color = Clay, fontSize = 22.sp); Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(p.label, fontSize = 17.sp)
            Text(if (!p.online) (if (p.ejected) "Safe to unplug" else "Not connected") else p.path, color = Stone, fontSize = 12.sp)
        }
        if (p.health != "ok") Pill("Check drive", Rust) else if (p.mirrorOf != null) Pill("Mirror", Clay)
    }
    if (p.online) {
        Box(Modifier.padding(vertical = 8.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Driftwood)) {
            Box(Modifier.fillMaxWidth(p.usedPct / 100f).fillMaxHeight().background(if (p.usedPct >= 90) Rust else Clay))
        }
        Text("${fmtBytes(p.free)} free of ${fmtBytes(p.total)}" + if (p.usedPct >= 90) " · overflowing to next drive" else "", color = Stone, fontSize = 12.sp)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (p.online) TextButton({ msg = ctrl.eject(p.id) }) { Text("Safe Eject", color = Seafoam) }
        val others = all.filter { it.id != p.id && it.mirrorOf == null }
        if (others.isNotEmpty()) TextButton({
            val i = others.indexOfFirst { it.id == p.mirrorOf }
            ctrl.setMirror(p.id, if (i + 1 < others.size) others[i + 1].id else null)
        }) { Text(p.mirrorOf?.let { m -> "Mirrors ${all.find { it.id == m }?.label ?: "?"}" } ?: "Make mirror", color = Clay) }
        if (all.size > 1) TextButton({ ctrl.removePool(p.id) }) { Text("Remove", color = Stone) }
    }
    msg?.let { Text(it, color = Seafoam, fontSize = 13.sp) }
}

/** Server-only controls on a device's gallery: which drive it lives on, unpair. */
@Composable fun ServerDeviceExtras(ctrl: ServerControl, d: DeviceInfo) {
    val status by ctrl.status.collectAsState()
    val pools = status?.pools?.filter { it.mirrorOf == null } ?: emptyList()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Stored on:", color = Stone, fontSize = 13.sp)
        TextButton({
            val i = pools.indexOfFirst { it.id == d.pool }
            ctrl.pin(d.id, if (i + 1 < pools.size) pools[i + 1].id else ""); Toast.say("New backups from ${d.name} go to ${if (i + 1 < pools.size) pools[i + 1].label else "any drive"}")
        }) { Text(pools.find { it.id == d.pool }?.label ?: "Auto (any drive)", color = Clay) }
        Spacer(Modifier.weight(1f))
        TextButton({ ctrl.forget(d.id); Toast.say("${d.name} unpaired. Its backups stay here.") }) { Text("Unpair", color = Stone) }
    }
}
