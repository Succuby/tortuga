package tortuga.server

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.hardware.usb.UsbManager
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.os.storage.StorageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.delay
import tortuga.common.*
import tortuga.sync.*
import tortuga.ui.*
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

class AndroidDb(f: File) : Db {
    private val db = SQLiteDatabase.openOrCreateDatabase(f.also { it.parentFile?.mkdirs() }, null)
    @Synchronized override fun exec(sql: String, vararg a: Any?) {
        if (sql.startsWith("PRAGMA")) db.rawQuery(sql, null).use { it.moveToFirst() } else if (a.isEmpty()) db.execSQL(sql) else db.execSQL(sql, a.map { if (it is Boolean) (if (it) 1 else 0) else it }.toTypedArray())
    }
    @Synchronized override fun query(sql: String, vararg a: Any?): List<Array<Any?>> = db.rawQuery(sql, a.map { it.toString() }.toTypedArray()).use { c ->
        buildList { while (c.moveToNext()) add(Array(c.columnCount) { i -> when (c.getType(i)) { Cursor.FIELD_TYPE_INTEGER -> c.getLong(i); Cursor.FIELD_TYPE_NULL -> null; Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i); else -> c.getString(i) } }) }
    }
    @Synchronized override fun close() = db.close()
}

class Droid(private val ctx: Context) : Platform {
    override val name = "Tortuga on " + (Settings.Global.getString(ctx.contentResolver, "device_name") ?: Build.MODEL)
    override val kind = "Android phone"
    override val dataDir: File = ctx.filesDir
    override fun openDb(f: File): Db = AndroidDb(f)
    override fun volumes() = ctx.getSystemService(StorageManager::class.java).storageVolumes.mapNotNull { v ->
        val dir = v.directory ?: return@mapNotNull null
        Pool(v.uuid ?: "primary", v.getDescription(ctx), dir.path, dir.totalSpace, dir.usableSpace, removable = v.isRemovable)
    }
    override fun defaultPool() = Pool("", "Phone storage", Environment.getExternalStorageDirectory().path + "/Tortuga")
    override fun eject(p: Pool) = "Writes paused and flushed. Safe to unplug ${p.label}."
    override fun open(f: File, mime: String): String? = runCatching {
        val uri = FileProvider.getUriForFile(ctx, "quest.bootybay.tortuga.server.files", f)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)); null
    }.getOrElse { "No app can open this file" }
    override fun saveCopy(f: File, name: String, mime: String): String {
        val media = mime.startsWith("image") || mime.startsWith("video")
        val v = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime); put(MediaStore.MediaColumns.RELATIVE_PATH, if (media) "Pictures/Tortuga" else "Download/Tortuga") }
        val col = if (media) MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = ctx.contentResolver.insert(col, v) ?: return "Couldn't save"
        ctx.contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
        return "Saved to ${if (media) "Pictures" else "Download"}/Tortuga"
    }
}

object Hub {
    @Volatile private var s: TortugaServer? = null
    fun get(ctx: Context): TortugaServer = s ?: synchronized(this) { s ?: TortugaServer(Droid(ctx.applicationContext)).also { it.start(); s = it } }
}

class VaultService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var plugOff = false

    override fun onBind(i: Intent?) = null
    @SuppressLint("WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("vault", "Tortuga vault", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "vault").setSmallIcon(android.R.drawable.ic_menu_save).setContentTitle("Tortuga is guarding your backups")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tortuga:vault").apply { acquire() }
        wifi = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "tortuga").apply { acquire() }
        val srv = Hub.get(this)
        runCatching {
            getSystemService(NsdManager::class.java).registerService(NsdServiceInfo().apply { serviceName = "Tortuga-${srv.id.id}"; serviceType = "_tortuga._tcp"; port = API_PORT },
                NsdManager.PROTOCOL_DNS_SD, object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(p0: NsdServiceInfo?) {}; override fun onRegistrationFailed(p0: NsdServiceInfo?, p1: Int) {}
                    override fun onServiceUnregistered(p0: NsdServiceInfo?) {}; override fun onUnregistrationFailed(p0: NsdServiceInfo?, p1: Int) {}
                })
        }
        // USB hubs/drives coming and going
        val usb = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { srv.replugged() } }
        registerReceiver(usb, IntentFilter().apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }, RECEIVER_EXPORTED)
        registerReceiver(usb, IntentFilter().apply { addAction(Intent.ACTION_MEDIA_MOUNTED); addAction(Intent.ACTION_MEDIA_UNMOUNTED); addAction(Intent.ACTION_MEDIA_EJECT); addDataScheme("file") }, RECEIVER_EXPORTED)
        // Thermal guard + optional smart plug
        registerReceiver(object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = heat(srv, i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f) },
            IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        // Hubs often enumerate seconds after boot: retry with backoff
        thread(isDaemon = true) { var d = 2000L; repeat(7) { Thread.sleep(d); srv.replugged(); if (srv.pools().all { it.online }) return@thread; d *= 2 } }
    }

    private fun heat(srv: TortugaServer, t: Float) {
        val limit = srv.store.get("heat")?.toFloatOrNull() ?: 42f
        if (t >= limit) {
            srv.alert("heat", "Phone is hot (${t.toInt()} °C)" + if (srv.store.get("plugOff").isNullOrBlank()) " - unplug the charger for a while" else " - smart plug switched off")
            if (!plugOff) { plugOff = true; hook(srv.store.get("plugOff")) }
        } else if (t <= limit - 5) {
            srv.alert("heat", null)
            if (plugOff) { plugOff = false; hook(srv.store.get("plugOn")) }
        }
    }
    private fun hook(url: String?) { if (!url.isNullOrBlank()) thread { runCatching { (URL(url).openConnection().apply { connectTimeout = 5000 }).getInputStream().close() } } }
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY
    override fun onDestroy() { wake?.release(); wifi?.release(); super.onDestroy() }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        // LOCKED_BOOT_COMPLETED: storage is still locked; the vault starts at BOOT_COMPLETED right after first unlock.
        if (i.action != Intent.ACTION_LOCKED_BOOT_COMPLETED) c.startForegroundService(Intent(c, VaultService::class.java))
    }
}

class MainActivity : ComponentActivity() {
    private val kiosk = mutableStateOf(false)
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        startForegroundService(Intent(this, VaultService::class.java))
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val srv = Hub.get(this)
        setContent {
            TortugaApp(srv.vault, homeExtras = { PhoneCards(srv); ServerPanel(srv, srv.vault) }, deviceExtras = { ServerDeviceExtras(srv, it) }) { if (kiosk.value) Kiosk(srv) }
        }
    }

    private fun setKiosk(on: Boolean) {
        kiosk.value = on
        window.attributes = window.attributes.apply { screenBrightness = if (on) 0.02f else -1f }
        if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** AMOLED kiosk: black screen, tiny status that drifts every minute (burn-in safe). */
    @Composable private fun Kiosk(srv: TortugaServer) {
        var pos by remember { mutableStateOf(IntOffset(40, 200)) }
        val p by srv.vault.progress.collectAsState()
        LaunchedEffect(Unit) { while (true) { delay(60_000); pos = IntOffset((20..260).random(), (80..900).random()) } }
        Box(Modifier.fillMaxSize().background(Abyss).clickable { setKiosk(false) }) {
            Column(Modifier.offset { pos }) { Anchor(28); Text(if (p.active) "Receiving backups" else "Tortuga · ${p.note}", color = Stone, fontSize = 13.sp) }
        }
    }

    @Composable private fun PhoneCards(srv: TortugaServer) {
        var tick by remember { mutableStateOf(0) }
        LaunchedEffect(Unit) { while (true) { delay(3000); tick++ } }
        tick.let { }
        val pm = getSystemService(PowerManager::class.java)
        if (!Environment.isExternalStorageManager()) Card {
            Text("Allow storage access", fontSize = 17.sp); Text("Tortuga needs \"All files access\" to keep backups on this phone and on USB drives.", color = Stone, fontSize = 13.sp)
            Btn("Allow") { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
        }
        if (!pm.isIgnoringBatteryOptimizations(packageName)) Card {
            Text("Keep Alive", fontSize = 17.sp)
            Text("Let Tortuga run 24/7. On Samsung/Xiaomi also remove it from \"sleeping apps\" in battery settings.", color = Stone, fontSize = 13.sp)
            @SuppressLint("BatteryLife")
            fun ask() = startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            Btn("Keep Alive") { ask() }
        }
        var open by remember { mutableStateOf(false) }
        Card {
            Row { Text("Phone server", fontSize = 17.sp, modifier = Modifier.weight(1f)); TextButton({ open = !open }) { Text(if (open) "Hide" else "Settings", color = Seafoam) } }
            if (open) {
                var heat by remember { mutableStateOf(srv.store.get("heat") ?: "42") }
                var off by remember { mutableStateOf(srv.store.get("plugOff") ?: "") }
                var on by remember { mutableStateOf(srv.store.get("plugOn") ?: "") }
                OutlinedTextField(heat, { heat = it; srv.store.put("heat", it) }, label = { Text("Heat alert at °C") }, singleLine = true)
                OutlinedTextField(off, { off = it; srv.store.put("plugOff", it) }, label = { Text("Smart plug OFF url (Shelly/Tasmota, optional)") }, singleLine = true)
                OutlinedTextField(on, { on = it; srv.store.put("plugOn", it) }, label = { Text("Smart plug ON url") }, singleLine = true)
                Btn("Night screen", primary = false) { setKiosk(true) }
            }
        }
    }
}
