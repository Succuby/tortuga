package tortuga.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.*
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinReg
import tortuga.common.*
import tortuga.sync.*
import tortuga.ui.*
import java.awt.Desktop
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo
import javax.swing.JFileChooser
import javax.swing.filechooser.FileSystemView
import kotlin.concurrent.thread
import kotlin.system.exitProcess

object Win : Platform {
    override val name = "Tortuga on " + (System.getenv("COMPUTERNAME") ?: "this PC")
    override val kind = "Windows laptop"
    override val dataDir = File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "Tortuga").also { it.mkdirs() }
    override fun openDb(f: File): Db = JdbcDb(f.also { it.parentFile.mkdirs() })

    /** Drives keyed by Volume GUID so E:\ becoming F:\ after a reboot changes nothing. */
    override fun volumes(): List<Pool> = File.listRoots().mapNotNull { r ->
        val type = Kernel32.INSTANCE.GetDriveType(r.path)
        if (type != 2 && type != 3) return@mapNotNull null // removable or fixed only
        val buf = CharArray(64)
        val guid = if (Kernel32.INSTANCE.GetVolumeNameForVolumeMountPoint(r.path, buf, buf.size)) String(buf).trimEnd('\u0000').substringAfter("Volume").trim('\\', '{', '}') else r.path
        val label = runCatching { FileSystemView.getFileSystemView().getSystemDisplayName(r) }.getOrNull()?.ifBlank { null } ?: r.path
        Pool(guid, label, r.path, r.totalSpace, r.usableSpace, removable = type == 2 || r.path.first().uppercaseChar() !in "C")
    }.filter { it.total > 0 }

    override fun defaultPool(): Pool {
        val v = volumes().filter { !it.path.startsWith("C", true) }.maxByOrNull { it.free }
        return if (v != null) Pool("", v.label, v.path + "Tortuga") else Pool("", "This PC", File(System.getProperty("user.home"), "Tortuga").path)
    }

    override fun eject(p: Pool): String {
        val letter = p.path.take(2)
        if (letter.startsWith("C", true)) return "Writes paused and flushed. This is the system drive, so it stays mounted."
        ps("\$d=(New-Object -comObject Shell.Application).Namespace(17).ParseName('$letter'); if(\$d){\$d.InvokeVerb('Eject')}")
        return "Safe to unplug ${p.label}."
    }

    override fun open(f: File, mime: String): String? = runCatching { Desktop.getDesktop().open(f); null }.getOrElse { "Can't open: ${it.message}" }
    override fun saveCopy(f: File, name: String, mime: String): String {
        val dir = File(System.getProperty("user.home"), if (mime.startsWith("image") || mime.startsWith("video")) "Pictures/Tortuga" else "Downloads/Tortuga").also { it.mkdirs() }
        val out = File(dir, name); f.copyTo(out, true); return "Saved to ${out.path}"
    }

    fun ps(cmd: String): Int {
        val enc = Base64.getEncoder().encodeToString(cmd.toByteArray(Charsets.UTF_16LE))
        val p = ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", enc).redirectErrorStream(true).start()
        p.inputStream.readAllBytes(); return p.waitFor()
    }
    fun elevated(cmdLine: String) = ps("Start-Process cmd -Verb RunAs -WindowStyle Hidden -Wait -ArgumentList '/c $cmdLine'")
}

@com.sun.jna.Structure.FieldOrder("ACLineStatus", "BatteryFlag", "BatteryLifePercent", "SystemStatusFlag", "BatteryLifeTime", "BatteryFullLifeTime")
class PowerStatus : com.sun.jna.Structure() {
    @JvmField var ACLineStatus: Byte = 0; @JvmField var BatteryFlag: Byte = 0; @JvmField var BatteryLifePercent: Byte = 0
    @JvmField var SystemStatusFlag: Byte = 0; @JvmField var BatteryLifeTime: Int = 0; @JvmField var BatteryFullLifeTime: Int = 0
}
interface K32 : com.sun.jna.Library {
    fun GetSystemPowerStatus(s: PowerStatus): Boolean
    companion object { val I: K32 = com.sun.jna.Native.load("kernel32", K32::class.java) }
}

// ---------- laptop appliance guardrails ----------
object Appliance {
    private const val RUN = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private val exe: String? = System.getenv("TORTUGA_EXE")
    private val awake = Executors.newSingleThreadScheduledExecutor { Thread(it, "keep-awake").apply { isDaemon = true } }
    val autostart = mutableStateOf(runCatching { Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN, "Tortuga") }.getOrDefault(false))
    val keepAwake = mutableStateOf(true)
    val battery = mutableStateOf("")

    fun setAutostart(on: Boolean) {
        if (exe == null) { Toast.say("Auto-start works in the installed app."); return }
        if (on) Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, RUN, "Tortuga", "\"$exe\" --tray")
        else runCatching { Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, RUN, "Tortuga") }
        autostart.value = on
    }

    /** SetThreadExecutionState while on mains power: system stays up, the screen may still turn off. */
    fun start(server: TortugaServer) {
        if (exe != null && !autostart.value && server.store.get("autostartAsked") == null) { setAutostart(true); server.store.put("autostartAsked", "1") }
        awake.scheduleAtFixedRate({
            runCatching {
                val s = PowerStatus(); K32.I.GetSystemPowerStatus(s)
                val plugged = s.ACLineStatus.toInt() == 1; val pct = s.BatteryLifePercent.toInt() and 0xff
                val es = if (keepAwake.value && plugged) 0x80000000.toInt() or 0x1 else 0x80000000.toInt()
                Kernel32.INSTANCE.SetThreadExecutionState(es)
                battery.value = when {
                    pct == 255 -> "No battery - desktop mode"
                    !plugged -> "On battery ($pct%) - plug in the charger to keep Tortuga awake"
                    else -> "Plugged in ($pct%). Tip: a charge limit around 80% in your laptop's battery app protects it during 24/7 use."
                }
                server.alert("battery", if (!plugged && pct != 255) "Laptop is on battery ($pct%)" else null)
            }
        }, 0, 30, TimeUnit.SECONDS)
    }

    fun lidClosedOk(): String {
        val c = "powercfg /setacvalueindex SCHEME_CURRENT SUB_BUTTONS LIDACTION 0; powercfg /setactive SCHEME_CURRENT"
        return if (Win.ps(c) == 0) "Done: closing the lid while plugged in no longer sleeps the laptop." else { Win.elevated("powercfg /setacvalueindex SCHEME_CURRENT SUB_BUTTONS LIDACTION 0 & powercfg /setactive SCHEME_CURRENT"); "Lid setting applied." }
    }
    fun firewall(): String {
        Win.elevated("netsh advfirewall firewall delete rule name=Tortuga & netsh advfirewall firewall add rule name=Tortuga dir=in action=allow protocol=TCP localport=$API_PORT,$WEB_PORT profile=private,domain & netsh advfirewall firewall add rule name=Tortuga dir=in action=allow protocol=UDP localport=$BEACON_PORT profile=private,domain")
        return "Firewall rule added for your home network."
    }
    fun smb(server: TortugaServer): String {
        val p = server.pools().firstOrNull { it.online } ?: return "No drive online"
        Win.elevated("net share Tortuga=${p.path} /GRANT:Everyone,READ")
        return "Shared as \\\\${System.getenv("COMPUTERNAME")}\\Tortuga (read-only). Paths with spaces may need sharing from Explorer."
    }
}

@Composable fun WindowsExtras(server: TortugaServer) {
    var open by remember { mutableStateOf(server.store.get("setupDone") == null) }
    val bat by Appliance.battery
    Card {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Laptop appliance", fontSize = 17.sp, modifier = Modifier.weight(1f))
            TextButton({ open = !open }) { Text(if (open) "Hide" else "Settings", color = Seafoam) }
        }
        Text(bat, color = Stone, fontSize = 13.sp)
        if (open) {
            Toggle("Start with Windows (silently, in the tray)", Appliance.autostart.value) { Appliance.setAutostart(it) }
            Toggle("Keep awake while plugged in (screen can turn off)", Appliance.keepAwake.value) { Appliance.keepAwake.value = it }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ Toast.say(Appliance.firewall()) }) { Text("Allow on Wi-Fi", color = Seafoam) }
                TextButton({ Toast.say(Appliance.lidClosedOk()) }) { Text("Run with lid closed", color = Seafoam) }
                TextButton({ Toast.say(Appliance.smb(server)) }) { Text("Windows share", color = Clay) }
            }
            TextButton({ server.store.put("setupDone", "1"); open = false }) { Text("Done", color = Stone) }
        }
    }
}

@Composable private fun Toggle(t: String, v: Boolean, on: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Text(t, Modifier.weight(1f), fontSize = 14.sp)
    Switch(v, on, colors = SwitchDefaults.colors(checkedTrackColor = Seafoam, checkedThumbColor = Abyss))
}

fun main(args: Array<String>) {
    val lock = RandomAccessFile(File(Win.dataDir, "lock"), "rw").channel.tryLock()
    if (lock == null) exitProcess(0) // already running
    val server = TortugaServer(Win)
    try { server.start() } catch (e: Exception) { System.err.println("Tortuga failed to start: ${e.message}"); exitProcess(3) }
    Appliance.start(server)
    thread(isDaemon = true, name = "mdns") {
        runCatching { localIps().first.forEach { ip -> JmDNS.create(InetAddress.getByName(ip)).registerService(ServiceInfo.create("_tortuga._tcp.local.", "Tortuga-${server.id.id}", API_PORT, "id=${server.id.id}")) } }
    }
    thread(isDaemon = true, name = "hotplug") {
        var last = Win.volumes().map { it.id }.toSet()
        while (true) { Thread.sleep(8000); val now = Win.volumes().map { it.id }.toSet(); if (now != last) { last = now; server.replugged() } }
    }
    application {
        var visible by remember { mutableStateOf("--tray" !in args) }
        Tray(AnchorPainter(Abyss), tooltip = "Tortuga - home vault", onAction = { visible = true }, menu = {
            Item("Open Tortuga", onClick = { visible = true })
            Item("Quit", onClick = { server.stop(); exitProcess(0) })
        })
        Window({ visible = false }, rememberWindowState(width = 480.dp, height = 880.dp), visible, "Tortuga", AnchorPainter(Abyss)) {
            TortugaApp(server.vault, homeExtras = {
                ServerPanel(server, server.vault) { JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }.let { if (it.showOpenDialog(null) == 0) it.selectedFile.path else null } }
                WindowsExtras(server)
            }, deviceExtras = { ServerDeviceExtras(server, it) })
        }
    }
}
