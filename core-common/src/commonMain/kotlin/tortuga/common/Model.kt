package tortuga.common

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object Cat {
    const val PHOTO = "photo"; const val VIDEO = "video"; const val SMS = "sms"; const val DOC = "doc"
    const val DOWNLOAD = "download"; const val VOICE = "voice"; const val OTHER = "other"
}

const val API_PORT = 47810
const val BEACON_PORT = 47811
const val WEB_PORT = 47812
const val TRASH_DAYS = 30
val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

@Serializable data class DeviceInfo(
    val id: String, val name: String, val manufacturer: String, val model: String, val kind: String,
    val dir: String, val lastSeen: Long = 0, val files: Int = 0, val bytes: Long = 0, val pool: String = ""
)

@Serializable data class Item(
    val id: Long, val device: String, val cat: String, val path: String, val size: Long, val mtime: Long,
    val taken: Long, val sha: String, val fav: Boolean = false, val deletedAt: Long = 0
) {
    val name get() = path.substringAfterLast('/')
    val isMedia get() = cat == Cat.PHOTO || cat == Cat.VIDEO
}

@Serializable data class Pool(
    val id: String, val label: String, val path: String, val total: Long = 0, val free: Long = 0,
    val online: Boolean = true, val mirrorOf: String? = null, val health: String = "ok",
    val removable: Boolean = false, val ejected: Boolean = false
) { val usedPct get() = if (total > 0) ((total - free) * 100 / total).toInt() else 0 }

@Serializable data class Status(
    val serverId: String, val name: String, val platform: String, val pools: List<Pool>,
    val alerts: List<String> = emptyList(), val lan: List<String> = emptyList(), val mesh: List<String> = emptyList()
)

@Serializable data class Catalog(val serverId: String, val at: Long, val devices: List<DeviceInfo>, val items: List<Item>)
@Serializable data class Signed(val body: String, val sig: String)

@Serializable data class FileMeta(val path: String, val size: Long, val mtime: Long, val cat: String, val taken: Long, val sha: String = "")
@Serializable data class CheckReq(val files: List<FileMeta>)
@Serializable data class CheckResp(val verdict: List<String>)
@Serializable data class PairInfo(val serverId: String, val name: String, val lan: List<String>, val mesh: List<String>, val port: Int, val fp: String, val code: String)
@Serializable data class PairReq(val code: String, val name: String, val manufacturer: String, val model: String, val hw: String, val kind: String)
@Serializable data class PairResp(val token: String, val deviceId: String, val serverId: String, val serverName: String)
@Serializable data class Commit(val meta: FileMeta, val thumb: String? = null)
@Serializable data class Sms(val a: String, val b: String, val d: Long, val t: Int)

enum class Presence(val label: String) { HOME("Home Wi-Fi"), REMOTE("Remote Vault"), OFFLINE("Offline Catalog"), LOCAL("This vault") }

data class Progress(
    val active: Boolean = false, val done: Int = 0, val total: Int = 0, val bytes: Long = 0,
    val mode: String = "Turbo", val note: String = "", val lastRun: Long = 0
) { val pct get() = if (total > 0) done * 100 / total else if (active) 0 else 100 }

/** What every gallery screen needs, on a server (local files) or on a partner phone (cache + link). */
interface Vault {
    val presence: StateFlow<Presence>
    val catalog: StateFlow<Catalog?>
    val progress: StateFlow<Progress>
    val saveLabel: String
    suspend fun thumb(item: Item): ByteArray?
    suspend fun full(item: Item, waking: (Boolean) -> Unit): ByteArray?
    suspend fun open(item: Item): String?
    suspend fun save(item: Item): String
    suspend fun setFav(item: Item, fav: Boolean)
    suspend fun delete(item: Item)
    suspend fun undelete(item: Item)
    suspend fun refresh()
}

/** Controls only a Tortuga server has. */
interface ServerControl {
    val status: StateFlow<Status?>
    val shareOn: StateFlow<Boolean>
    fun pairPayload(): String
    fun guestDropUrl(): String
    fun share(on: Boolean)
    fun shareInfo(): String
    fun volumes(): List<Pool>
    fun addPool(p: Pool)
    fun removePool(id: String)
    fun setMirror(id: String, of: String?)
    fun pin(device: String, pool: String)
    fun eject(id: String): String
    fun forget(device: String)
}

fun fmtBytes(b: Long): String = when {
    b >= 1L shl 40 -> "${(b * 10 / (1L shl 40)) / 10.0} TB"
    b >= 1L shl 30 -> "${(b * 10 / (1L shl 30)) / 10.0} GB"
    b >= 1L shl 20 -> "${b / (1L shl 20)} MB"
    b >= 1024 -> "${b / 1024} KB"
    else -> "$b B"
}

private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

/** (year, month 1-12, day) from epoch millis, UTC. */
fun ymd(ms: Long): Triple<Int, Int, Int> {
    val z = ms / 86_400_000L + 719_468
    val era = (if (z >= 0) z else z - 146_096) / 146_097
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
    val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
    return Triple((yoe + era * 400 + if (m <= 2) 1 else 0).toInt(), m, d)
}
fun monthLabel(ms: Long) = ymd(ms).let { "${MONTHS[it.second - 1]} ${it.first}" }
fun dateLabel(ms: Long) = ymd(ms).let { "${it.third} ${MONTHS[it.second - 1].take(3)} ${it.first}" }
