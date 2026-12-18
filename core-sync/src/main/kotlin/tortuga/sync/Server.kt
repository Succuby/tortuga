package tortuga.sync

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Response
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.builtins.ListSerializer
import tortuga.common.*
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Calendar
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.write

/** What each server OS supplies. Volume `path` = mount root; `id` = stable volume id (Windows volume GUID, Android volume UUID). */
interface Platform {
    val name: String
    val kind: String
    val dataDir: File
    fun openDb(f: File): Db
    fun volumes(): List<Pool>
    fun defaultPool(): Pool
    fun eject(p: Pool): String
    fun open(f: File, mime: String): String?
    fun saveCopy(f: File, name: String, mime: String): String
}

private const val DAY = 86_400_000L

fun mimeOf(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"; "heic" -> "image/heic"
    "mp4", "m4v" -> "video/mp4"; "mov" -> "video/quicktime"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "3gp" -> "video/3gpp"
    "mp3" -> "audio/mpeg"; "m4a", "aac" -> "audio/mp4"; "ogg", "opus" -> "audio/ogg"; "amr" -> "audio/amr"; "wav" -> "audio/wav"
    "pdf" -> "application/pdf"; "json" -> "application/json"; "txt" -> "text/plain"; "html" -> "text/html"
    else -> "application/octet-stream"
}

fun st(code: Int, text: String) = object : Response.IStatus {
    override fun getDescription() = "$code $text"
    override fun getRequestStatus() = code
}

fun text(code: Int, body: String, mime: String = "text/plain; charset=utf-8"): Response =
    NanoHTTPD.newFixedLengthResponse(st(code, if (code < 300) "OK" else "Error"), mime, body)

/** Serves a file with HTTP byte ranges (video seeking). */
fun fileResponse(f: File, mime: String, range: String?): Response {
    val len = f.length()
    if (range != null && range.startsWith("bytes=") && len > 0) {
        val (a, b) = range.removePrefix("bytes=").substringBefore(',').split("-", limit = 2).let { it[0].trim() to it.getOrElse(1) { "" }.trim() }
        val start = a.toLongOrNull() ?: (len - (b.toLongOrNull() ?: len)).coerceAtLeast(0)
        val end = if (a.isEmpty()) len - 1 else (b.toLongOrNull() ?: (len - 1)).coerceAtMost(len - 1)
        if (start >= len || end < start) return text(416, "range").apply { addHeader("Content-Range", "bytes */$len") }
        val ins = FileInputStream(f).apply { channel.position(start) }
        return NanoHTTPD.newFixedLengthResponse(st(206, "Partial Content"), mime, ins, end - start + 1).apply {
            addHeader("Content-Range", "bytes $start-$end/$len"); addHeader("Accept-Ranges", "bytes")
        }
    }
    return NanoHTTPD.newFixedLengthResponse(st(200, "OK"), mime, FileInputStream(f), len).apply { addHeader("Accept-Ranges", "bytes") }
}

fun readBody(s: NanoHTTPD.IHTTPSession): ByteArray {
    val n = s.headers["content-length"]?.toIntOrNull() ?: 0
    val b = ByteArray(n); var o = 0
    while (o < n) { val r = s.inputStream.read(b, o, n - o); if (r < 0) break; o += r }
    return b
}

fun localIps(): Pair<List<String>, List<String>> {
    val lan = mutableListOf<String>(); val mesh = mutableListOf<String>()
    runCatching {
        for (ni in NetworkInterface.getNetworkInterfaces()) {
            if (!ni.isUp || ni.isLoopback) continue
            for (a in ni.inetAddresses) if (a is Inet4Address) {
                val b = a.address
                if (b[0].toInt() and 0xff == 100 && (b[1].toInt() and 0xc0) == 64) mesh += a.hostAddress
                else if (a.isSiteLocalAddress) lan += a.hostAddress
            }
        }
    }
    return lan to mesh
}

class TortugaServer(val pf: Platform) : ServerControl {
    val id = Identity(File(pf.dataDir, "keys"))
    val store = Store(pf.openDb(File(pf.dataDir, "index/global_catalog.db").also { it.parentFile.mkdirs() }))
    private val thumbs = File(pf.dataDir, "index/thumbs").also { it.mkdirs() }
    private val gate = ReentrantReadWriteLock()
    private val ejected = mutableSetOf<String>()
    private val alerts = linkedMapOf<String, String>()
    private var pairCode: Pair<String, Long>? = null
    @Volatile private var dirty = true
    @Volatile var lastIngest = 0L; private set
    var received = 0; private set

    override val status = MutableStateFlow<Status?>(null)
    override val shareOn = MutableStateFlow(store.get("share") == "1")
    val vault = ServerVault(this)

    private var cfgs: List<Pool>
        get() = store.get("pools")?.let { JSON.decodeFromString(ListSerializer(Pool.serializer()), it) } ?: emptyList()
        set(v) { store.put("pools", JSON.encodeToString(ListSerializer(Pool.serializer()), v)) }

    init { if (cfgs.isEmpty()) addPool(pf.defaultPool()) }

    // ---------- pools ----------
    fun pools(): List<Pool> {
        val vols = pf.volumes()
        return cfgs.map { c ->
            val v = vols.find { it.id == c.id.substringBefore('|') }
            if (v == null) c.copy(online = false, path = "", total = 0, free = 0)
            else {
                val dir = File(v.path, c.path)
                c.copy(path = dir.path, total = v.total, free = dir.usableSpace.takeIf { it > 0 } ?: v.free, removable = v.removable,
                    online = c.id !in ejected, ejected = c.id in ejected, health = if (alerts.keys.any { it.startsWith("pool:${c.id}") }) "check" else "ok")
            }
        }
    }

    private fun writable() = pools().filter { it.online && it.mirrorOf == null }
    private fun route(dev: DeviceInfo, size: Long): Pool? {
        val ps = writable()
        ps.find { it.id == dev.pool }?.let { if (it.usedPct < 90 && it.free > size) return it }
        return ps.firstOrNull { it.usedPct < 90 && it.free > size } ?: ps.filter { it.free > size }.maxByOrNull { it.free }
    }
    fun poolById(id: String) = pools().find { it.id == id && it.online }

    override fun volumes() = pf.volumes()
    override fun addPool(p: Pool) {
        val vol = pf.volumes().filter { p.path.startsWith(it.path, ignoreCase = true) }.maxByOrNull { it.path.length } ?: return
        val rel = p.path.substring(vol.path.length).trim('/', '\\').ifEmpty { "Tortuga" }
        val id = "${vol.id}|$rel"
        if (cfgs.any { it.id == id }) return
        File(vol.path, rel).mkdirs()
        cfgs = cfgs + Pool(id, p.label.ifBlank { vol.label }, rel, removable = vol.removable)
        update()
    }
    override fun removePool(id: String) { cfgs = cfgs.filter { it.id != id }.map { if (it.mirrorOf == id) it.copy(mirrorOf = null) else it }; update() }
    override fun setMirror(id: String, of: String?) { cfgs = cfgs.map { if (it.id == id) it.copy(mirrorOf = of) else it }; update() }
    override fun pin(device: String, pool: String) { store.pin(device, pool); dirty = true }
    override fun forget(device: String) { store.forget(device); dirty = true }

    /** Safe Eject: wait for in-flight writes, flush the catalog, export manifests, then release the drive. */
    override fun eject(id: String): String = gate.write {
        val p = pools().find { it.id == id } ?: return "Drive not found"
        exportManifests(p); store.checkpoint()
        ejected += id; update()
        pf.eject(p)
    }
    fun replugged() { ejected.clear(); update() }

    fun alert(key: String, msg: String?) { synchronized(alerts) { if (msg == null) alerts.remove(key) else alerts[key] = msg }; update() }

    fun update() {
        val (lan, mesh) = localIps()
        status.value = Status(id.id, pf.name, pf.kind, pools(), synchronized(alerts) { alerts.values.toList() }, lan, mesh)
    }

    // ---------- pairing ----------
    override fun pairPayload(): String {
        val c = Crypto.code(); pairCode = c to System.currentTimeMillis() + 10 * 60_000
        val (lan, mesh) = localIps()
        val json = JSON.encodeToString(PairInfo.serializer(), PairInfo(id.id, pf.name, lan, mesh, API_PORT, id.fp, c))
        return "tortuga://pair?d=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    }

    private fun norm(s: String) = s.replace(Regex("[^A-Za-z0-9-]+"), "-").trim('-').ifEmpty { "Device" }

    fun pair(r: PairReq): PairResp? {
        val pc = pairCode ?: return null
        if (pc.second < System.currentTimeMillis() || !pc.first.equals(r.code, true)) return null
        pairCode = null
        val devId = Crypto.sha256((r.hw + "|" + r.manufacturer + "|" + r.model).toByteArray()).take(16)
        val old = store.device(devId)?.info
        val token = Crypto.token()
        store.addDevice(DeviceInfo(devId, r.name, r.manufacturer, r.model, r.kind,
            old?.dir ?: "${norm(r.manufacturer)}_${norm(r.model)}_${r.hw.filter { it.isLetterOrDigit() }.takeLast(4).lowercase()}", pool = old?.pool ?: ""), token)
        dirty = true
        return PairResp(token, devId, id.id, pf.name)
    }

    // ---------- ingest ----------
    private fun relFor(m: FileMeta): String {
        val (y, mo, _) = ymd(if (m.taken > 0) m.taken else m.mtime)
        val mm = "%04d/%02d".format(y, mo)
        val n = m.path.substringAfterLast('/').replace(Regex("[\\\\:*?\"<>|]"), "_").ifEmpty { "file" }
        return when (m.cat) {
            Cat.PHOTO -> "media/photos/$mm/$n"; Cat.VIDEO -> "media/videos/$mm/$n"; Cat.SMS -> "messages/sms_mms/$mm/$n"
            Cat.DOC -> "files/documents/$n"; Cat.DOWNLOAD -> "files/downloads/$n"; Cat.VOICE -> "files/voice_notes/$n"
            else -> "files/other/$n"
        }
    }

    private fun unique(pool: Pool, rel: String, sha: String): String {
        if (!File(pool.path, rel).exists()) return rel
        val dot = rel.lastIndexOf('.').takeIf { it > rel.lastIndexOf('/') } ?: rel.length
        return rel.substring(0, dot) + "_" + sha.take(8) + rel.substring(dot)
    }

    private fun tmpRel(dev: DeviceInfo, sha: String) = "devices/${dev.dir}/.tmp/$sha.tmp"
    private fun findTmp(dev: DeviceInfo, sha: String) = writable().firstNotNullOfOrNull { p -> File(p.path, tmpRel(dev, sha)).takeIf { it.exists() }?.let { p to it } }

    fun check(dev: DeviceInfo, req: CheckReq): CheckResp = gate.read {
        CheckResp(req.files.map { m ->
            val same = store.byPath(dev.id, m.path).firstOrNull { it.item.size == m.size }
            when {
                same != null && m.sha.isEmpty() && same.item.mtime == m.mtime -> "have"
                same != null && m.sha == same.item.sha -> { store.touch(same.item.id, m); "have" }
                m.sha.isEmpty() -> "hash"
                else -> {
                    val hit = store.shaOf(dev.id, m.sha)
                    if (hit != null) { store.insert(dev.id, m, hit.pool, hit.file); dirty = true; "have" } // zero-byte skip
                    else "send:${findTmp(dev, m.sha)?.second?.length() ?: 0}"
                }
            }
        })
    }

    fun upload(dev: DeviceInfo, sha: String, off: Long, body: InputStream, len: Int): String = gate.read {
        if (!sha.matches(Regex("[0-9a-f]{64}"))) return "bad"
        val (_, tmp) = findTmp(dev, sha) ?: route(dev, len.toLong())?.let { p -> p to File(p.path, tmpRel(dev, sha)).also { it.parentFile.mkdirs(); it.createNewFile() } } ?: return "nospace"
        if (tmp.length() != off) return "off:${tmp.length()}"
        RandomAccessFile(tmp, "rw").use { raf ->
            raf.seek(off); val buf = ByteArray(1 shl 16); var left = len
            while (left > 0) { val r = body.read(buf, 0, minOf(buf.size, left)); if (r < 0) break; raf.write(buf, 0, r); left -= r }
        }
        lastIngest = System.currentTimeMillis()
        "${tmp.length()}"
    }

    fun commit(dev: DeviceInfo, c: Commit): String = gate.read {
        val m = c.meta
        val (pool, tmp) = findTmp(dev, m.sha) ?: return if (store.shaOf(dev.id, m.sha) != null) "ok" else "missing"
        if (tmp.length() != m.size || Crypto.sha256(tmp) != m.sha) { tmp.delete(); return "corrupt" }
        store.byPath(dev.id, m.path).filter { it.item.sha != m.sha }.forEach { trash(it) } // newer version replaces, old kept 30 days
        val rel = unique(pool, "devices/${dev.dir}/${relFor(m)}", m.sha)
        val dst = File(pool.path, rel).also { it.parentFile.mkdirs() }
        try { Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE) } catch (e: Exception) { Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        dst.setLastModified(m.mtime)
        store.insert(dev.id, m, pool.id, rel)
        c.thumb?.let { runCatching { File(thumbs, "${m.sha}.jpg").writeBytes(Crypto.unb64(it)) } }
        if (m.cat == Cat.PHOTO || m.cat == Cat.SMS) mirror(pool, rel)
        received++; lastIngest = System.currentTimeMillis(); dirty = true
        "ok"
    }

    private fun mirror(pool: Pool, rel: String) = pools().filter { it.online && it.mirrorOf == pool.id }.forEach { mp ->
        runCatching { File(mp.path, rel).also { it.parentFile.mkdirs(); File(pool.path, rel).copyTo(it, true) } }
            .onFailure { alert("pool:${mp.id}:mirror", "Mirror copy failed on ${mp.label}") }
    }

    fun fileOf(s: Stored): File? = poolById(s.pool)?.let { File(it.path, s.file) }?.takeIf { it.exists() }
    fun thumbOf(sha: String) = File(thumbs, "$sha.jpg").takeIf { it.exists() }

    // ---------- trash ----------
    fun trash(s: Stored) {
        if (s.item.deletedAt > 0) return
        val p = poolById(s.pool); var file = s.file
        if (p != null && store.refs(s.pool, s.file) <= 1) {
            val dev = store.device(s.item.device)?.info ?: return
            val rel = "devices/${dev.dir}/.trash/${s.item.id}_${s.item.name}"
            runCatching { File(p.path, rel).parentFile.mkdirs(); Files.move(File(p.path, s.file).toPath(), File(p.path, rel).toPath(), StandardCopyOption.REPLACE_EXISTING); file = rel }
        }
        store.move(s.item.id, s.pool, file, System.currentTimeMillis()); dirty = true
    }

    fun untrash(s: Stored) {
        val p = poolById(s.pool) ?: return; var file = s.file
        if (s.file.contains("/.trash/")) {
            val dev = store.device(s.item.device)?.info ?: return
            val m = FileMeta(s.item.path, s.item.size, s.item.mtime, s.item.cat, s.item.taken, s.item.sha)
            val rel = unique(p, "devices/${dev.dir}/${relFor(m)}", s.item.sha)
            runCatching { File(p.path, rel).parentFile.mkdirs(); Files.move(File(p.path, s.file).toPath(), File(p.path, rel).toPath()); file = rel }
        }
        store.move(s.item.id, s.pool, file, 0); dirty = true
    }

    private fun purge() = store.expired(System.currentTimeMillis() - TRASH_DAYS * DAY).forEach { s ->
        if (store.refs(s.pool, s.file) <= 1) poolById(s.pool)?.let { File(it.path, s.file).delete() }
        store.remove(s.item.id); dirty = true
    }

    // ---------- night jobs: bitrot scrub, manifest export, trash purge ----------
    private fun exportManifests(only: Pool? = null) {
        val devs = store.devices()
        for (p in pools().filter { it.online && (only == null || it.id == only.id) }) for (d in devs) {
            val dir = File(p.path, "devices/${d.info.dir}").takeIf { it.isDirectory } ?: continue
            runCatching {
                val db = pf.openDb(File(dir, "manifest.sqlite"))
                db.exec("CREATE TABLE IF NOT EXISTS item(path TEXT, cat TEXT, size INTEGER, mtime INTEGER, taken INTEGER, sha TEXT, file TEXT, deleted_at INTEGER)")
                db.exec("DELETE FROM item")
                store.items(d.info.id).filter { it.pool == p.id }.forEach { s ->
                    db.exec("INSERT INTO item VALUES(?,?,?,?,?,?,?,?)", s.item.path, s.item.cat, s.item.size, s.item.mtime, s.item.taken, s.item.sha, s.file, s.item.deletedAt)
                }
                db.close()
            }
        }
    }

    private fun scrub() {
        val batch = store.toScrub(System.currentTimeMillis() - 7 * DAY, 40)
        for (s in batch) {
            val p = poolById(s.pool) ?: continue
            val f = File(p.path, s.file)
            val ok = f.exists() && Crypto.sha256(f) == s.item.sha
            if (!ok) {
                val good = pools().filter { it.online && (it.mirrorOf == p.id || p.mirrorOf == it.id) }
                    .map { File(it.path, s.file) }.firstOrNull { it.exists() && Crypto.sha256(it) == s.item.sha }
                if (good != null) { runCatching { good.copyTo(f, true) }; alert("pool:${p.id}:fix:${s.item.id}", "Repaired ${s.item.name} from mirror") }
                else alert("pool:${p.id}:bad:${s.item.id}", "Damaged file on ${p.label}: ${s.item.name}")
            }
            store.scrubbed(s.item.id)
            Thread.sleep(150)
        }
    }

    private fun nightly() {
        var lastDay = -1
        while (true) {
            Thread.sleep(10 * 60_000L)
            runCatching {
                val c = Calendar.getInstance(); val h = c.get(Calendar.HOUR_OF_DAY)
                if (h in 2..5 && System.currentTimeMillis() - lastIngest > 10 * 60_000L) {
                    if (c.get(Calendar.DAY_OF_YEAR) != lastDay) { lastDay = c.get(Calendar.DAY_OF_YEAR); purge(); exportManifests(); store.checkpoint() }
                    scrub()
                }
                update()
            }
        }
    }

    private fun beacon() = runCatching {
        DatagramSocket().use { sock ->
            sock.broadcast = true
            while (true) {
                val msg = "TORTUGA ${id.id} $API_PORT".toByteArray()
                val targets = mutableSetOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
                runCatching { for (ni in NetworkInterface.getNetworkInterfaces()) if (ni.isUp && !ni.isLoopback) ni.interfaceAddresses.mapNotNullTo(targets) { it.broadcast } }
                for (t in targets) runCatching { sock.send(DatagramPacket(msg, msg.size, t, BEACON_PORT)) }
                Thread.sleep(3000)
            }
        }
    }

    // ---------- sharing ----------
    private val web = Web(this)
    override fun share(on: Boolean) { store.put("share", if (on) "1" else "0"); shareOn.value = on }
    val sharePass: String get() = store.get("sharePass") ?: Crypto.code(8).lowercase().also { store.put("sharePass", it) }
    override fun shareInfo(): String {
        val ip = localIps().first.firstOrNull() ?: "this-pc"
        return "Gallery: http://$ip:$WEB_PORT\nWebDAV: http://$ip:$WEB_PORT/dav/\nUser: tortuga   Password: $sharePass"
    }
    override fun guestDropUrl(): String {
        val t = Crypto.token(9); store.put("drop", "$t|${System.currentTimeMillis() + DAY}")
        return "http://${localIps().first.firstOrNull() ?: "127.0.0.1"}:$WEB_PORT/drop/$t"
    }
    fun dropValid(t: String) = store.get("drop")?.split('|')?.let { it.size == 2 && it[0] == t && it[1].toLong() > System.currentTimeMillis() } == true
    fun incoming(): File? = writable().firstOrNull()?.let { File(it.path, "incoming").also { d -> d.mkdirs() } }

    // ---------- start ----------
    private val api = Api(this)
    fun start() {
        api.makeSecure(id.serverSockets(), null)
        api.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        runCatching { web.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }
        thread(isDaemon = true, name = "beacon") { beacon() }
        thread(isDaemon = true, name = "nightly", priority = Thread.MIN_PRIORITY) { nightly() }
        thread(isDaemon = true, name = "refresh") {
            while (true) { Thread.sleep(2500); if (dirty) { dirty = false; runCatching { vault.reload(); update() } } }
        }
        update()
    }
    fun stop() { api.stop(); web.stop(); store.checkpoint() }

    fun catalogFor(dev: DeviceInfo): Signed {
        val d = store.device(dev.id)?.info ?: dev
        val body = JSON.encodeToString(Catalog.serializer(), Catalog(id.id, System.currentTimeMillis(), listOf(d), store.items(dev.id).map { it.item }))
        return Signed(body, id.sign(body))
    }
    fun markDirty() { dirty = true }
}

/** HTTPS API for paired phones (pinned certificate + per-device token). */
class Api(private val s: TortugaServer) : NanoHTTPD(API_PORT) {
    override fun serve(x: IHTTPSession): Response = try { route(x) } catch (e: Exception) { text(500, e.message ?: "error") }

    private fun route(x: IHTTPSession): Response {
        val u = x.uri
        if (u == "/api/hello") return text(200, s.id.id)
        if (u == "/api/pair" && x.method == Method.POST) {
            val r = s.pair(JSON.decodeFromString(PairReq.serializer(), String(readBody(x)))) ?: return text(403, "Pairing code expired - show a new QR")
            return text(200, JSON.encodeToString(PairResp.serializer(), r), "application/json")
        }
        val dev = x.headers["authorization"]?.removePrefix("Bearer ")?.takeIf { it.isNotBlank() }?.let { s.store.byToken(it) }?.info
            ?: return text(401, "not paired")
        s.store.seen(dev.id)
        fun own(id: Long) = s.store.item(id)?.takeIf { it.item.device == dev.id }
        val tail = u.substringAfterLast('/')
        return when {
            u == "/api/check" -> text(200, JSON.encodeToString(CheckResp.serializer(), s.check(dev, JSON.decodeFromString(CheckReq.serializer(), String(readBody(x))))), "application/json")
            u == "/api/up" -> text(200, s.upload(dev, x.parameters["sha"]?.firstOrNull() ?: "", x.parameters["off"]?.firstOrNull()?.toLong() ?: 0,
                x.inputStream, x.headers["content-length"]?.toInt() ?: 0))
            u == "/api/commit" -> text(200, s.commit(dev, JSON.decodeFromString(Commit.serializer(), String(readBody(x)))))
            u == "/api/catalog" -> text(200, JSON.encodeToString(Signed.serializer(), s.catalogFor(dev)), "application/json")
            u == "/api/status" -> { s.update(); text(200, JSON.encodeToString(Status.serializer(), s.status.value!!), "application/json") }
            u.startsWith("/api/thumb/") -> {
                if (s.store.shaOf(dev.id, tail) == null && s.store.items(dev.id).none { it.item.sha == tail }) text(404, "no")
                else s.thumbOf(tail)?.let { fileResponse(it, "image/jpeg", null) } ?: text(404, "no thumb")
            }
            u.startsWith("/api/file/") -> own(tail.toLong())?.let { st -> s.fileOf(st)?.let { fileResponse(it, mimeOf(st.item.name), x.headers["range"]) } } ?: text(404, "gone")
            u.startsWith("/api/fav/") -> own(tail.toLong())?.let { s.store.setFav(it.item.id, x.parameters["v"]?.firstOrNull() == "1"); s.markDirty(); text(200, "ok") } ?: text(404, "no")
            u.startsWith("/api/del/") -> own(tail.toLong())?.let { s.trash(it); text(200, "ok") } ?: text(404, "no")
            u.startsWith("/api/undel/") -> own(tail.toLong())?.let { s.untrash(it); text(200, "ok") } ?: text(404, "no")
            else -> text(404, "unknown")
        }
    }
}
