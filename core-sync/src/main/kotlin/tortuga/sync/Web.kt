package tortuga.sync

import fi.iki.elonen.NanoHTTPD
import tortuga.common.*
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.*

/** Plain-HTTP LAN share: dark gallery for laptops/TVs, read-only WebDAV, and Guest Drop uploads. */
class Web(private val s: TortugaServer) : NanoHTTPD(WEB_PORT) {
    private val css = "<style>body{background:#000;color:#DDD6C7;font:15px system-ui;margin:24px}a{color:#6F8F76;text-decoration:none}" +
        ".g{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:6px}.g img{width:100%;aspect-ratio:1;object-fit:cover;border-radius:6px;background:#0D0E0C}" +
        ".c{background:#0D0E0C;border:1px solid #2A2620;border-radius:14px;padding:16px;margin:8px 0;display:block}h1{font-weight:500}small{color:#7A766E}" +
        "input,button{background:#0D0E0C;color:#DDD6C7;border:1px solid #2A2620;border-radius:10px;padding:12px;font-size:16px}button{background:#6F8F76;color:#000}</style>"
    private fun page(title: String, body: String) = text(200, "<!doctype html><meta name=viewport content='width=device-width'><title>$title</title>$css<h1>⚓ $title</h1>$body", "text/html; charset=utf-8")
    private fun esc(t: String) = t.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    private fun enc(t: String) = URLEncoder.encode(t, "UTF-8").replace("+", "%20")

    override fun serve(x: IHTTPSession): Response = try { route(x) } catch (e: Exception) { text(500, e.message ?: "error") }

    private fun route(x: IHTTPSession): Response {
        val u = x.uri
        if (u.startsWith("/drop/")) return drop(x, u.removePrefix("/drop/"))
        if (!s.shareOn.value) return text(403, "Sharing is off. Turn on \"Share on Wi-Fi\" in Tortuga.")
        val auth = x.headers["authorization"]?.removePrefix("Basic ")?.let { runCatching { String(Base64.getDecoder().decode(it)) }.getOrNull() }
        if (auth != "tortuga:${s.sharePass}") return text(401, "login").apply { addHeader("WWW-Authenticate", "Basic realm=\"Tortuga\"") }
        if (u.startsWith("/dav")) return dav(x, u.removePrefix("/dav").trim('/'))
        return when {
            u == "/" -> page("Tortuga", s.store.devices().joinToString("") {
                "<a class=c href='/d/${it.info.id}'>${esc(it.info.name)}<br><small>${it.info.files} files · ${fmtBytes(it.info.bytes)}</small></a>"
            } + "<p><small>WebDAV: /dav/ · same login</small>")
            u.startsWith("/d/") -> {
                val id = u.removePrefix("/d/"); val dev = s.store.device(id)?.info ?: return text(404, "no device")
                val items = s.store.items(id).filter { it.item.deletedAt == 0L && it.item.isMedia }
                page(esc(dev.name), "<p><a href='/'>‹ Devices</a></p>" + items.groupBy { monthLabel(it.item.taken) }.entries.joinToString("") { (m, l) ->
                    "<h3>$m</h3><div class=g>" + l.joinToString("") { "<a href='/f/${it.item.id}'><img loading=lazy src='/t/${it.item.sha}'></a>" } + "</div>"
                })
            }
            u.startsWith("/t/") -> s.thumbOf(u.removePrefix("/t/"))?.let { fileResponse(it, "image/jpeg", null) } ?: text(404, "no")
            u.startsWith("/f/") -> s.store.item(u.removePrefix("/f/").toLong())?.let { st -> s.fileOf(st)?.let { fileResponse(it, mimeOf(st.item.name), x.headers["range"]) } } ?: text(404, "no")
            else -> text(404, "not found")
        }
    }

    private fun drop(x: IHTTPSession, t: String): Response {
        if (!s.dropValid(t)) return page("Guest Drop", "<p>This drop link has expired. Ask for a new QR code.</p>")
        val form = "<form method=post enctype=multipart/form-data><input type=file name=file><p><button>Send to Tortuga</button></form>"
        if (x.method != Method.POST) return page("Guest Drop", "<p>Send a file to this Tortuga vault. It lands in an isolated <b>incoming</b> folder.</p>$form")
        val files = HashMap<String, String>(); x.parseBody(files)
        val tmp = files["file"]?.let(::File) ?: return page("Guest Drop", "<p>No file chosen.</p>$form")
        val name = (x.parameters["file"]?.firstOrNull() ?: "file").replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val dir = s.incoming() ?: return page("Guest Drop", "<p>No storage available.</p>")
        tmp.copyTo(File(dir, "${SimpleDateFormat("yyyyMMdd-HHmmss").format(Date())}_$name"))
        return page("Guest Drop", "<p>✓ Received <b>${esc(name)}</b>. Thank you!</p>$form")
    }

    private fun dav(x: IHTTPSession, rel: String): Response {
        if (x.method == Method.OPTIONS) return text(200, "").apply { addHeader("DAV", "1"); addHeader("Allow", "OPTIONS, GET, HEAD, PROPFIND") }
        val pools = s.pools().filter { it.online }
        val parts = rel.split('/').filter { it.isNotEmpty() }
        val pool = parts.firstOrNull()?.let { n -> pools.find { it.label == n } }
        val f = pool?.let { File(it.path, parts.drop(1).joinToString("/")) }
        if (parts.isNotEmpty() && (f == null || !f.exists() || !f.canonicalPath.startsWith(File(pool.path).canonicalPath))) return text(404, "not found")
        if (x.method == Method.GET || x.method == Method.HEAD) {
            if (f == null || f.isDirectory) return text(200, "Tortuga WebDAV folder")
            return fileResponse(f, mimeOf(f.name), x.headers["range"])
        }
        if (x.method != Method.PROPFIND) return text(405, "read only")
        readBody(x)
        val depth1 = x.headers["depth"] != "0"
        val base = "/dav/" + parts.joinToString("/") { enc(it) }
        val gmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
        fun entry(href: String, name: String, dir: Boolean, len: Long, mod: Long) = "<D:response><D:href>$href</D:href><D:propstat><D:prop><D:displayname>${esc(name)}</D:displayname>" +
            (if (dir) "<D:resourcetype><D:collection/></D:resourcetype>" else "<D:resourcetype/><D:getcontentlength>$len</D:getcontentlength><D:getcontenttype>${mimeOf(name)}</D:getcontenttype>") +
            "<D:getlastmodified>${gmt.format(Date(mod))}</D:getlastmodified></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><D:multistatus xmlns:D=\"DAV:\">")
        if (f == null) {
            sb.append(entry("/dav/", "Tortuga", true, 0, System.currentTimeMillis()))
            if (depth1) pools.forEach { sb.append(entry("/dav/${enc(it.label)}/", it.label, true, 0, System.currentTimeMillis())) }
        } else {
            sb.append(entry(if (f.isDirectory) "$base/" else base, f.name, f.isDirectory, f.length(), f.lastModified()))
            if (depth1 && f.isDirectory) f.listFiles()?.filter { !it.name.startsWith(".") }?.forEach {
                sb.append(entry("$base/${enc(it.name)}" + if (it.isDirectory) "/" else "", it.name, it.isDirectory, it.length(), it.lastModified()))
            }
        }
        return text(207, sb.append("</D:multistatus>").toString(), "application/xml; charset=utf-8")
    }
}

/** Gallery data for the server's own screen: everything stored, read straight from disk. */
class ServerVault(private val s: TortugaServer) : Vault {
    override val presence = kotlinx.coroutines.flow.MutableStateFlow(Presence.LOCAL)
    override val catalog = kotlinx.coroutines.flow.MutableStateFlow<Catalog?>(null)
    override val progress = kotlinx.coroutines.flow.MutableStateFlow(Progress())
    override val saveLabel = "Save Copy"

    fun reload() {
        catalog.value = Catalog(s.id.id, System.currentTimeMillis(), s.store.devices().map { it.info }, s.store.items().map { it.item })
        val active = System.currentTimeMillis() - s.lastIngest < 8000
        progress.value = Progress(active, s.received, 0, 0, "Turbo", if (active) "Receiving backups" else "${s.received} new files since start", s.lastIngest)
    }

    private fun stored(i: Item) = s.store.item(i.id)
    override suspend fun thumb(item: Item) = s.thumbOf(item.sha)?.readBytes()
    override suspend fun full(item: Item, waking: (Boolean) -> Unit) = stored(item)?.let(s::fileOf)?.takeIf { it.length() < 80L shl 20 }?.readBytes()
    override suspend fun open(item: Item) = stored(item)?.let(s::fileOf)?.let { s.pf.open(it, mimeOf(item.name)) } ?: "File is not reachable (drive unplugged?)"
    override suspend fun save(item: Item) = stored(item)?.let(s::fileOf)?.let { s.pf.saveCopy(it, item.name, mimeOf(item.name)) } ?: "File is not reachable"
    override suspend fun setFav(item: Item, fav: Boolean) { s.store.setFav(item.id, fav); reload() }
    override suspend fun delete(item: Item) { stored(item)?.let(s::trash); reload() }
    override suspend fun undelete(item: Item) { stored(item)?.let(s::untrash); reload() }
    override suspend fun refresh() { reload(); s.update() }
}
