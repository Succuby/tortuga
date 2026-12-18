package tortuga.client

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.*
import android.net.wifi.WifiManager
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.work.*
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import tortuga.common.*
import tortuga.sync.*
import tortuga.ui.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

object Hub {
    @Volatile private var v: RemoteVault? = null
    private fun cfgFile(c: Context) = File(c.filesDir, "server.json")
    fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("tortuga", Context.MODE_PRIVATE)
    fun save(c: Context, cfg: ServerCfg) = cfgFile(c).writeText(JSON.encodeToString(ServerCfg.serializer(), cfg))

    fun get(c: Context): RemoteVault? = v ?: synchronized(this) {
        v ?: runCatching { JSON.decodeFromString(ServerCfg.serializer(), cfgFile(c).readText()) }.getOrNull()?.let { cfg ->
            val app = c.applicationContext
            RemoteVault(cfg, File(app.filesDir, "vault"), { save(app, it) },
                { app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered },
                { url, mime -> runCatching { app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), mime).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null }.getOrElse { "No app on this phone can open it" } },
                { name, mime, write -> saveToPhone(app, name, mime, write) }).also { v = it }
        }
    }

    fun pair(c: Context, payload: String) {
        val me = PairReq("", Settings.Global.getString(c.contentResolver, "device_name") ?: Build.MODEL,
            Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, Build.MODEL,
            Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID) ?: Build.MODEL,
            if (c.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone")
        save(c, Pairing.pair(payload, me)); v = null
    }

    fun saveToPhone(c: Context, name: String, mime: String, write: (java.io.OutputStream) -> Unit): String {
        val media = mime.startsWith("image") || mime.startsWith("video")
        val col = if (media) MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = c.contentResolver.insert(col, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, if (media) "Pictures/Tortuga" else "Download/Tortuga"); put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: return "Couldn't save"
        c.contentResolver.openOutputStream(uri)!!.use(write)
        c.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return "Saved to ${if (media) "Pictures" else "Download"}/Tortuga"
    }

    fun schedule(c: Context) = WorkManager.getInstance(c).enqueueUniquePeriodicWork("backup", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<BackupWorker>(15, TimeUnit.MINUTES).setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED)).build())
    fun now(c: Context, manual: Boolean = false) = WorkManager.getInstance(c).enqueueUniqueWork("now", ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<BackupWorker>().setInputData(workDataOf("manual" to manual)).build())
}

/** What's on this phone: camera roll, documents/downloads/voice notes, and SMS/MMS by month. */
object Scan {
    class Media(val lf: LocalFile, val uri: Uri)
    private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun media(c: Context): List<Media> {
        val out = mutableListOf<Media>(); val cr = c.contentResolver
        val proj = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.Files.FileColumns.MEDIA_TYPE)
        cr.query(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), proj, "media_type IN (1,3) AND _size > 0", null, "date_modified DESC")?.use { q ->
            while (q.moveToNext()) {
                val video = q.getInt(6) == 3
                val uri = ContentUris.withAppendedId(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, q.getLong(0))
                val mod = q.getLong(4) * 1000
                val meta = FileMeta((q.getString(1) ?: "") + q.getString(2), q.getLong(3), mod, if (video) Cat.VIDEO else Cat.PHOTO, q.getLong(5).takeIf { it > 0 } ?: mod)
                out += Media(LocalFile(meta, { cr.openInputStream(uri)!! }, {
                    runCatching { ByteArrayOutputStream().also { cr.loadThumbnail(uri, Size(320, 320), null).compress(Bitmap.CompressFormat.JPEG, 72, it) }.toByteArray() }.getOrNull()
                }), uri)
            }
        }
        return out
    }

    private fun files(): List<LocalFile> {
        if (!Environment.isExternalStorageManager()) return emptyList()
        val base = Environment.getExternalStorageDirectory()
        return listOf("Download" to Cat.DOWNLOAD, "Documents" to Cat.DOC, "Recordings" to Cat.VOICE, "Music/Recordings" to Cat.VOICE,
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes" to Cat.VOICE).flatMap { (d, cat) ->
            File(base, d).walk().maxDepth(6).filter { it.isFile && it.length() > 0 && !it.name.startsWith(".") }.map { f ->
                LocalFile(FileMeta(f.relativeTo(base).invariantSeparatorsPath, f.length(), f.lastModified(), cat, f.lastModified()), { f.inputStream() }, { null })
            }.toList()
        }
    }

    private fun sms(c: Context): List<LocalFile> {
        if (!granted(c, Manifest.permission.READ_SMS)) return emptyList()
        val all = mutableListOf<Sms>(); val cr = c.contentResolver
        cr.query(Telephony.Sms.CONTENT_URI, arrayOf("address", "body", "date", "type"), null, null, "date ASC")?.use { q ->
            while (q.moveToNext()) all += Sms(q.getString(0) ?: "", q.getString(1) ?: "", q.getLong(2), q.getInt(3))
        }
        cr.query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "date", "msg_box"), null, null, null)?.use { q ->
            while (q.moveToNext()) {
                val id = q.getLong(0)
                val text = cr.query(Uri.parse("content://mms/part"), arrayOf("text"), "mid=? AND ct='text/plain'", arrayOf("$id"), null)?.use { p -> buildString { while (p.moveToNext()) append(p.getString(0) ?: "") } } ?: ""
                all += Sms("MMS", text.ifEmpty { "[picture message]" }, q.getLong(1) * 1000, q.getInt(2))
            }
        }
        return all.groupBy { ymd(it.d).let { (y, m, _) -> "%04d-%02d".format(y, m) } }.map { (month, list) ->
            val bytes = JSON.encodeToString(ListSerializer(Sms.serializer()), list.sortedBy { it.d }).toByteArray()
            LocalFile(FileMeta("sms/$month.json", bytes.size.toLong(), list.maxOf { it.d }, Cat.SMS, list.minOf { it.d }), { bytes.inputStream() }, { null })
        }
    }

    fun all(c: Context) = media(c).map { it.lf } + sms(c) + files()
}

class BackupWorker(private val c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val v = Hub.get(c) ?: return@withContext Result.success()
        val manual = inputData.getBoolean("manual", false)
        val lock = c.getSystemService(WifiManager::class.java).createMulticastLock("tortuga").apply { setReferenceCounted(false); acquire() }
        try {
            val where = v.connect()
            if (where == Presence.OFFLINE) return@withContext Result.success()
            runCatching { v.pullCatalog() }
            val metered = c.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
            val netOk = (where == Presence.HOME && !metered) || v.cfg.cellular || (manual && where == Presence.HOME)
            val powerOk = manual || !Hub.prefs(c).getBoolean("chargingOnly", false) || c.getSystemService(BatteryManager::class.java).isCharging
            if (netOk && powerOk) {
                runCatching { setForeground(info()) }
                v.backup(Scan.all(c)) { isStopped }
                runCatching { v.pullCatalog() }
            }
            v.prefetchThumbs()
            Result.success()
        } catch (e: Exception) { Result.retry() } finally { lock.release() }
    }

    private fun info(): ForegroundInfo {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("sync", "Backups", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(c, "sync").setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("Backing up to Tortuga").setOngoing(true).build()
        return ForegroundInfo(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) { Hub.schedule(c); Hub.now(c) }
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Hub.schedule(this)
        // Walking into Wi-Fi range starts a backup straight away.
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            object : ConnectivityManager.NetworkCallback() { override fun onAvailable(n: Network) { Hub.now(this@App) } })
    }
}

class MainActivity : ComponentActivity() {
    private val paired = mutableStateOf(false)
    private val pairing = mutableStateOf<String?>(null)
    private val perms = arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO,
        Manifest.permission.READ_SMS, Manifest.permission.POST_NOTIFICATIONS)
    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (!Environment.isExternalStorageManager()) startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        Hub.now(this, true)
    }
    private val freeLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        Toast.say(if (r.resultCode == RESULT_OK) "Space freed. Your copies stay safe in Tortuga." else "Nothing deleted")
    }
    private val scan = registerForActivityResult(ScanContract()) { r -> r.contents?.let(::pairWith) }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); i.dataString?.takeIf { it.startsWith("tortuga://pair") }?.let(::pairWith) }

    private fun pairWith(text: String) {
        pairing.value = "Pairing..."
        Thread {
            pairing.value = runCatching { Hub.pair(this, text); null }.getOrElse { it.message ?: "Pairing failed" }
            if (pairing.value == null) runOnUiThread { paired.value = false; paired.value = true; askPerms.launch(perms) }
        }.start()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        paired.value = Hub.get(this) != null
        intent?.dataString?.takeIf { it.startsWith("tortuga://pair") }?.let(::pairWith)
        setContent {
            if (!paired.value) PairScreen() else {
                val v = remember(pairing.value) { Hub.get(this)!! }
                LaunchedEffect(Unit) { v.refresh() }
                TortugaApp(v, homeExtras = { Extras(v) }, deviceExtras = { RestoreAll(v) })
            }
        }
    }

    @Composable private fun PairScreen() = TortugaTheme {
        Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Anchor(110); Spacer(Modifier.height(16.dp))
            Text("Tortuga Remote", fontSize = 28.sp)
            Text("Back up this phone to your Tortuga vault at home, and see your backups from anywhere.", color = Stone, textAlign = TextAlign.Center, modifier = Modifier.padding(16.dp))
            Btn("Scan Tortuga QR") {
                scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Scan the QR shown by + Add Device on Tortuga").setBeepEnabled(false).setOrientationLocked(false))
            }
            pairing.value?.let { Text(it, color = Clay, modifier = Modifier.padding(16.dp), textAlign = TextAlign.Center) }
        }
    }

    private fun needsAccess() = perms.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED } || !Environment.isExternalStorageManager()

    @Composable private fun Extras(v: RemoteVault) {
        val p by v.progress.collectAsState()
        val presence by v.presence.collectAsState()
        val scope = rememberCoroutineScope()
        ProgressRing(p, if (presence == Presence.HOME) "Tap to Sync Now" else "Backs up automatically at home") { Hub.now(this, true); Toast.say("Syncing now"); scope.launch { kotlinx.coroutines.delay(5000); v.refresh() } }
        if (needsAccess()) Card {
            Text("Allow access", fontSize = 17.sp); Text("Photos, videos, messages and files need permission to be backed up.", color = Stone, fontSize = 13.sp)
            Btn("Allow") { askPerms.launch(perms) }
        }
        var free by remember { mutableStateOf<Pair<List<Uri>, Long>?>(null) }
        var settings by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("Free Space", primary = false) {
                scope.launch {
                    val own = v.catalog.value?.items?.filter { it.deletedAt == 0L }?.map { it.path to it.size }?.toSet() ?: emptySet()
                    free = withContext(Dispatchers.IO) { Scan.media(this@MainActivity).filter { (it.lf.meta.path to it.lf.meta.size) in own } }.let { l -> l.map { it.uri } to l.sumOf { it.lf.meta.size } }
                }
            }
            Btn(if (settings) "Close settings" else "Settings", primary = false, color = Stone) { settings = !settings }
        }
        if (settings) Card {
            var cell by remember { mutableStateOf(v.cfg.cellular) }
            var chg by remember { mutableStateOf(Hub.prefs(this@MainActivity).getBoolean("chargingOnly", false)) }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Back up on mobile data", Modifier.weight(1f)); Switch(cell, { cell = it; v.cfg = v.cfg.copy(cellular = it); Hub.save(this@MainActivity, v.cfg) }) }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("Only while charging", Modifier.weight(1f)); Switch(chg, { chg = it; Hub.prefs(this@MainActivity).edit().putBoolean("chargingOnly", it).apply() }) }
            Text("Vault: ${v.cfg.name}", color = Stone, fontSize = 13.sp)
        }
        free?.let { (uris, bytes) ->
            AlertDialog({ free = null }, containerColor = Hull, title = { Text("Free Space") },
                text = { Text(if (uris.isEmpty()) "Nothing to free yet - back up first." else "${uris.size} photos and videos (${fmtBytes(bytes)}) are safely stored in Tortuga. Delete them from this phone? You can still see them here.") },
                confirmButton = { if (uris.isNotEmpty()) TextButton({ free = null; freeLauncher.launch(IntentSenderRequest.Builder(MediaStore.createDeleteRequest(contentResolver, uris).intentSender).build()) }) { Text("Delete Verified Copies", color = Rust) } },
                dismissButton = { TextButton({ free = null }) { Text("Cancel", color = Stone) } })
        }
    }

    @Composable private fun RestoreAll(v: RemoteVault) {
        val scope = rememberCoroutineScope()
        Btn("Restore All", primary = false) {
            scope.launch {
                if (v.link == null) { Toast.say("Restore works at home or over Tailscale."); return@launch }
                val local = withContext(Dispatchers.IO) { Scan.media(this@MainActivity).map { it.lf.meta.path.substringAfterLast('/') }.toSet() }
                val missing = v.catalog.value?.items?.filter { it.isMedia && it.deletedAt == 0L && it.name !in local } ?: emptyList()
                missing.forEachIndexed { i, it -> Toast.say("Restoring ${i + 1} / ${missing.size}"); v.save(it) }
                Toast.say(if (missing.isEmpty()) "Everything is already on this phone." else "Restored ${missing.size} items to Pictures/Tortuga")
            }
        }
    }
}
