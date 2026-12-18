package tortuga.sync

import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import tortuga.common.*
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.*
import java.util.Base64
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection

@Serializable data class ServerCfg(
    val serverId: String, val name: String, val lan: List<String>, val mesh: List<String>, val port: Int,
    val fp: String, val token: String, val deviceId: String, val pub: String, val cellular: Boolean = false
)

/** HTTPS to one Tortuga address, trusting only the pinned certificate. */
class Link(val host: String, val port: Int, fp: String, private val token: String?) {
    private val ctx = Crypto.pinned(fp)
    fun conn(path: String, method: String = "GET", timeout: Int = 10_000): HttpsURLConnection =
        (URL("https://$host:$port$path").openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = ctx.socketFactory; hostnameVerifier = HostnameVerifier { _, _ -> true }
            connectTimeout = timeout; readTimeout = 60_000; requestMethod = method; useCaches = false
            token?.let { setRequestProperty("Authorization", "Bearer $it") }
        }
    private fun HttpsURLConnection.ok() = apply { if (responseCode !in 200..299) throw IOException("$responseCode ${errorStream?.readBytes()?.let { String(it) } ?: ""}") }
    fun get(path: String, timeout: Int = 10_000): ByteArray = conn(path, timeout = timeout).ok().inputStream.use { it.readBytes() }
    fun post(path: String, body: ByteArray = ByteArray(0)): String = conn(path, "POST").run {
        doOutput = true; setFixedLengthStreamingMode(body.size); outputStream.use { it.write(body) }
        ok(); String(inputStream.use { it.readBytes() })
    }
}

object Pairing {
    fun parse(payload: String): PairInfo =
        JSON.decodeFromString(PairInfo.serializer(), String(Base64.getUrlDecoder().decode(payload.substringAfter("d=").trim())))

    fun pair(payload: String, me: PairReq): ServerCfg {
        val info = parse(payload)
        var last: Exception? = null
        for (h in info.lan + info.mesh) try {
            val c = Link(h, info.port, info.fp, null).conn("/api/pair", "POST", 4000)
            val body = JSON.encodeToString(PairReq.serializer(), me.copy(code = info.code)).toByteArray()
            c.doOutput = true; c.outputStream.use { it.write(body) }
            if (c.responseCode != 200) throw IOException(c.errorStream?.readBytes()?.let { String(it) } ?: "Pairing refused")
            val pub = Crypto.b64(c.serverCertificates[0].publicKey.encoded)
            val r = JSON.decodeFromString(PairResp.serializer(), String(c.inputStream.readBytes()))
            return ServerCfg(r.serverId, r.serverName, info.lan, info.mesh, info.port, info.fp, r.token, r.deviceId, pub)
        } catch (e: Exception) { last = e }
        throw IOException(last?.message?.takeIf { "refused" in it || "expired" in it } ?: "Can't reach Tortuga. Is this phone on the same Wi-Fi?")
    }
}

/** RTT-aware token bucket: backs off when chunk latency climbs (someone else is streaming/gaming), ramps up when clear. */
class Pacer {
    var rate = 4e6; private set
    var mode = "Turbo"; private set
    private var base = Double.MAX_VALUE
    fun chunk() = if (mode == "Turbo") 1 shl 20 else 256 shl 10
    fun after(bytes: Int, ms: Long) {
        if (bytes <= 0) return
        val per = ms.toDouble() * (1 shl 20) / bytes
        base = minOf(base * 1.003, per)
        if (per > base * 1.8) { rate = maxOf(256e3, rate * 0.7); mode = "Yielding" }
        else { rate = minOf(400e6, rate * 1.15); if (per < base * 1.3) mode = "Turbo" }
        val want = (bytes / rate * 1000).toLong()
        if (want > ms) Thread.sleep(want - ms)
    }
}

class LocalFile(val meta: FileMeta, val open: () -> InputStream, val thumb: () -> ByteArray?)

class SyncEngine(private val link: Link, private val onProgress: (Progress) -> Unit) {
    val pacer = Pacer()
    private var p = Progress()
    private fun emit(f: Progress.() -> Progress) { p = p.f(); onProgress(p) }

    private fun check(m: List<FileMeta>) = if (m.isEmpty()) emptyList() else
        JSON.decodeFromString(CheckResp.serializer(), link.post("/api/check", JSON.encodeToString(CheckReq.serializer(), CheckReq(m)).toByteArray())).verdict

    fun run(files: List<LocalFile>, stop: () -> Boolean): Progress {
        emit { Progress(true, 0, files.size, 0, pacer.mode, "Checking") }
        for (batch in files.chunked(150)) {
            if (stop()) break
            val v1 = check(batch.map { it.meta })
            val todo = batch.indices.filter { v1[it] != "have" }
            emit { copy(done = done + batch.size - todo.size) }
            val hashed = todo.mapNotNull { i -> runCatching { batch[i] to batch[i].meta.copy(sha = batch[i].open().use(Crypto::sha256)) }.getOrNull() }
            emit { copy(done = done + todo.size - hashed.size) }
            val v2 = check(hashed.map { it.second })
            hashed.forEachIndexed { i, (lf, m) ->
                if (stop()) return p
                val v = v2[i]
                if (v.startsWith("send:")) runCatching { upload(lf, m, v.removePrefix("send:").toLong()) }
                    .onFailure { if (it.message?.contains("nospace") == true) throw it }
                emit { copy(done = done + 1, mode = pacer.mode, note = m.path.substringAfterLast('/')) }
            }
        }
        emit { copy(active = false, done = total, note = "Backed up", lastRun = System.currentTimeMillis()) }
        return p
    }

    private fun upload(lf: LocalFile, m: FileMeta, from: Long, depth: Int = 0) {
        var off = from
        lf.open().use { ins ->
            var skip = off; while (skip > 0) { val k = ins.skip(skip); if (k <= 0) break; skip -= k }
            while (off < m.size) {
                val buf = ByteArray(pacer.chunk()); var n = 0
                while (n < buf.size) { val r = ins.read(buf, n, buf.size - n); if (r < 0) break; n += r }
                if (n == 0) break
                val t0 = System.currentTimeMillis()
                val r = link.post("/api/up?sha=${m.sha}&off=$off", if (n == buf.size) buf else buf.copyOf(n))
                pacer.after(n, System.currentTimeMillis() - t0)
                when {
                    r.startsWith("off:") -> if (depth < 2) return upload(lf, m, r.removePrefix("off:").toLong(), depth + 1) else throw IOException(r)
                    r == "nospace" || r == "bad" -> throw IOException(r)
                    else -> off = r.toLong()
                }
                emit { copy(bytes = bytes + n, mode = pacer.mode) }
            }
        }
        val c = link.post("/api/commit", JSON.encodeToString(Commit.serializer(), Commit(m, lf.thumb()?.let(Crypto::b64))).toByteArray())
        if (c != "ok") throw IOException(c)
    }
}

/** Partner-phone view of the vault: signed catalog + thumbnails cached on the phone, live link when home or on the mesh. */
class RemoteVault(
    var cfg: ServerCfg, private val cache: File,
    private val saveCfg: (ServerCfg) -> Unit,
    private val metered: () -> Boolean,
    private val opener: (url: String, mime: String) -> String?,
    private val saver: (name: String, mime: String, write: (OutputStream) -> Unit) -> String,
) : Vault {
    override val presence = MutableStateFlow(Presence.OFFLINE)
    override val catalog = MutableStateFlow<Catalog?>(null)
    override val progress = MutableStateFlow(Progress())
    override val saveLabel = "Save to Phone"
    val status = MutableStateFlow<Status?>(null)
    @Volatile var link: Link? = null; private set
    private val thumbs = File(cache, "thumbs").also { it.mkdirs() }
    private val catFile = File(cache, "catalog.json")
    private var meteredOk = false
    private var proxy: Proxy? = null

    init { runCatching { load(JSON.decodeFromString(Signed.serializer(), catFile.readText())) } }

    private fun load(s: Signed) {
        if (!Crypto.verify(cfg.pub, s.body, s.sig)) throw IOException("catalog signature invalid")
        catalog.value = JSON.decodeFromString(Catalog.serializer(), s.body)
    }

    private fun hello(h: String) = runCatching { String(Link(h, cfg.port, cfg.fp, null).get("/api/hello", 1500)) == cfg.serverId }.getOrDefault(false)

    private fun beaconHosts(ms: Int): List<String> = runCatching {
        DatagramSocket(null).use { s ->
            s.reuseAddress = true; s.broadcast = true; s.bind(InetSocketAddress(BEACON_PORT)); s.soTimeout = 500
            val out = mutableSetOf<String>(); val end = System.currentTimeMillis() + ms; val buf = ByteArray(256)
            while (System.currentTimeMillis() < end) runCatching {
                val pk = DatagramPacket(buf, buf.size); s.receive(pk)
                val parts = String(pk.data, 0, pk.length).split(' ')
                if (parts.size >= 2 && parts[0] == "TORTUGA" && parts[1] == cfg.serverId) out += pk.address.hostAddress
            }
            out.toList()
        }
    }.getOrDefault(emptyList())

    /** Trusted LAN match (stored IP or beacon with our node id + pinned cert) -> Home; mesh (Tailscale) -> Remote; else Offline. */
    fun connect(): Presence {
        val home = cfg.lan.firstOrNull(::hello) ?: beaconHosts(3500).firstOrNull(::hello)
        val host = home ?: cfg.mesh.firstOrNull(::hello)
        link = host?.let { Link(it, cfg.port, cfg.fp, cfg.token) }
        presence.value = when { home != null -> Presence.HOME; host != null -> Presence.REMOTE; else -> Presence.OFFLINE }
        link?.let { l ->
            runCatching {
                val st = JSON.decodeFromString(Status.serializer(), String(l.get("/api/status"))); status.value = st
                val lan = if (home != null) (listOf(home) + st.lan).distinct() else cfg.lan
                val mesh = st.mesh.ifEmpty { cfg.mesh }
                if (lan != cfg.lan || mesh != cfg.mesh) { cfg = cfg.copy(lan = lan, mesh = mesh); saveCfg(cfg) }
            }
        }
        return presence.value
    }

    fun pullCatalog() {
        val l = link ?: return
        val s = JSON.decodeFromString(Signed.serializer(), String(l.get("/api/catalog", 20_000)))
        load(s); catFile.writeText(JSON.encodeToString(Signed.serializer(), s))
    }

    fun prefetchThumbs(limit: Int = 5000) {
        val l = link ?: return
        catalog.value?.items?.filter { it.isMedia && it.deletedAt == 0L }?.take(limit)?.forEach { i ->
            val f = File(thumbs, "${i.sha}.jpg")
            if (!f.exists()) runCatching { f.writeBytes(l.get("/api/thumb/${i.sha}")) }
        }
    }

    fun backup(files: List<LocalFile>, stop: () -> Boolean): Progress {
        val l = link ?: throw IOException("not connected")
        return SyncEngine(l) { progress.value = it }.run(files, stop)
    }

    override suspend fun thumb(item: Item): ByteArray? = withContext(Dispatchers.IO) {
        val f = File(thumbs, "${item.sha}.jpg")
        if (f.exists()) f.readBytes() else link?.let { l -> runCatching { l.get("/api/thumb/${item.sha}").also { f.writeBytes(it) } }.getOrNull() }
    }

    override suspend fun full(item: Item, waking: (Boolean) -> Unit): ByteArray? = withContext(Dispatchers.IO) {
        val l = link ?: return@withContext null
        if (item.size > 64L shl 20) return@withContext null
        val t = Thread { runCatching { Thread.sleep(1500); waking(true) } }.apply { isDaemon = true; start() }
        try { runCatching { l.get("/api/file/${item.id}", 30_000) }.getOrNull() } finally { t.interrupt(); waking(false) }
    }

    private fun meteredGate(): String? {
        if (metered() && !meteredOk) { meteredOk = true; return "You're on mobile data. Tap again to stream anyway." }
        return null
    }

    override suspend fun open(item: Item): String? = withContext(Dispatchers.IO) {
        val l = link ?: return@withContext "Available when you're home or connected to Tailscale."
        meteredGate()?.let { return@withContext it }
        val px = proxy ?: Proxy { link }.also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true); proxy = it }
        l.hashCode()
        opener("http://127.0.0.1:${px.listeningPort}/f/${item.id}/${URLEncoder.encode(item.name, "UTF-8")}", mimeOf(item.name))
    }

    override suspend fun save(item: Item): String = withContext(Dispatchers.IO) {
        val l = link ?: return@withContext "Available when you're home or connected to Tailscale."
        meteredGate()?.let { return@withContext it }
        saver(item.name, mimeOf(item.name)) { out -> l.conn("/api/file/${item.id}").inputStream.use { it.copyTo(out) } }
    }

    private suspend fun act(path: String) = withContext(Dispatchers.IO) { link?.let { runCatching { it.post(path); pullCatalog() } } }
    override suspend fun setFav(item: Item, fav: Boolean) { act("/api/fav/${item.id}?v=${if (fav) 1 else 0}") }
    override suspend fun delete(item: Item) { act("/api/del/${item.id}") }
    override suspend fun undelete(item: Item) { act("/api/undel/${item.id}") }
    override suspend fun refresh() { withContext(Dispatchers.IO) { connect(); runCatching { pullCatalog() } } }
}

/** 127.0.0.1 relay so the phone's normal video player can stream (with seeking) through the pinned link. */
class Proxy(private val link: () -> Link?) : NanoHTTPD("127.0.0.1", 0) {
    override fun serve(x: IHTTPSession): Response {
        val l = link() ?: return text(503, "offline")
        val id = x.uri.removePrefix("/f/").substringBefore('/')
        val c = l.conn("/api/file/$id", timeout = 15_000)
        x.headers["range"]?.let { c.setRequestProperty("Range", it) }
        val code = c.responseCode
        if (code !in 200..299) return text(code, "error")
        val len = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1
        return newFixedLengthResponse(st(code, if (code == 206) "Partial Content" else "OK"), c.contentType ?: "application/octet-stream", c.inputStream, len).apply {
            c.getHeaderField("Content-Range")?.let { addHeader("Content-Range", it) }; addHeader("Accept-Ranges", "bytes")
        }
    }
}
