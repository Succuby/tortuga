package tortuga.sync

import tortuga.common.*

/** Minimal SQLite access; Android uses android.database.sqlite, Windows uses sqlite-jdbc. */
interface Db {
    fun exec(sql: String, vararg a: Any?)
    fun query(sql: String, vararg a: Any?): List<Array<Any?>>
    fun close()
}

private fun Array<Any?>.l(i: Int) = (this[i] as? Number)?.toLong() ?: 0L
private fun Array<Any?>.s(i: Int) = this[i]?.toString() ?: ""

data class Stored(val item: Item, val pool: String, val file: String)
data class Dev(val info: DeviceInfo, val token: String)

/** global_catalog.db: devices, every backed-up item and where its bytes live. */
class Store(val db: Db) {
    init {
        db.exec("PRAGMA journal_mode=WAL")
        db.exec("CREATE TABLE IF NOT EXISTS device(id TEXT PRIMARY KEY, name TEXT, manufacturer TEXT, model TEXT, kind TEXT, dir TEXT, token TEXT, pool TEXT DEFAULT '', last_seen INTEGER DEFAULT 0)")
        db.exec("CREATE TABLE IF NOT EXISTS item(id INTEGER PRIMARY KEY AUTOINCREMENT, device TEXT, cat TEXT, path TEXT, size INTEGER, mtime INTEGER, taken INTEGER, sha TEXT, pool TEXT, file TEXT, fav INTEGER DEFAULT 0, deleted_at INTEGER DEFAULT 0, scrubbed INTEGER DEFAULT 0)")
        db.exec("CREATE INDEX IF NOT EXISTS item_path ON item(device, path)")
        db.exec("CREATE INDEX IF NOT EXISTS item_sha ON item(device, sha)")
        db.exec("CREATE TABLE IF NOT EXISTS kv(k TEXT PRIMARY KEY, v TEXT)")
    }

    @Synchronized fun get(k: String): String? = db.query("SELECT v FROM kv WHERE k=?", k).firstOrNull()?.s(0)
    @Synchronized fun put(k: String, v: String?) = if (v == null) db.exec("DELETE FROM kv WHERE k=?", k) else db.exec("INSERT OR REPLACE INTO kv VALUES(?,?)", k, v)

    private fun dev(r: Array<Any?>) = Dev(DeviceInfo(r.s(0), r.s(1), r.s(2), r.s(3), r.s(4), r.s(5), r.l(8), r.l(9).toInt(), r.l(10), r.s(7)), r.s(6))
    private val devSql = "SELECT d.id,d.name,d.manufacturer,d.model,d.kind,d.dir,d.token,d.pool,d.last_seen,(SELECT count(*) FROM item i WHERE i.device=d.id AND i.deleted_at=0),(SELECT coalesce(sum(size),0) FROM item i WHERE i.device=d.id AND i.deleted_at=0) FROM device d"
    @Synchronized fun devices() = db.query(devSql).map(::dev)
    @Synchronized fun device(id: String) = db.query("$devSql WHERE d.id=?", id).firstOrNull()?.let(::dev)
    @Synchronized fun byToken(t: String) = db.query("$devSql WHERE d.token=?", t).firstOrNull()?.let(::dev)
    @Synchronized fun addDevice(d: DeviceInfo, token: String) =
        db.exec("INSERT OR REPLACE INTO device(id,name,manufacturer,model,kind,dir,token,pool,last_seen) VALUES(?,?,?,?,?,?,?,?,?)", d.id, d.name, d.manufacturer, d.model, d.kind, d.dir, token, d.pool, System.currentTimeMillis())
    @Synchronized fun seen(id: String) = db.exec("UPDATE device SET last_seen=? WHERE id=?", System.currentTimeMillis(), id)
    @Synchronized fun pin(id: String, pool: String) = db.exec("UPDATE device SET pool=? WHERE id=?", pool, id)
    @Synchronized fun forget(id: String) = db.exec("UPDATE device SET token='' WHERE id=?", id)

    private val itemSql = "SELECT id,device,cat,path,size,mtime,taken,sha,fav,deleted_at,pool,file FROM item"
    private fun stored(r: Array<Any?>) = Stored(Item(r.l(0), r.s(1), r.s(2), r.s(3), r.l(4), r.l(5), r.l(6), r.s(7), r.l(8) == 1L, r.l(9)), r.s(10), r.s(11))
    @Synchronized fun items(device: String? = null) =
        (if (device == null) db.query("$itemSql ORDER BY taken DESC") else db.query("$itemSql WHERE device=? ORDER BY taken DESC", device)).map(::stored)
    @Synchronized fun item(id: Long) = db.query("$itemSql WHERE id=?", id).firstOrNull()?.let(::stored)
    @Synchronized fun bySha(sha: String) = db.query("$itemSql WHERE sha=? LIMIT 1", sha).firstOrNull()?.let(::stored)
    @Synchronized fun byPath(device: String, path: String) = db.query("$itemSql WHERE device=? AND path=? AND deleted_at=0", device, path).map(::stored)
    @Synchronized fun shaOf(device: String, sha: String) = db.query("$itemSql WHERE device=? AND sha=? AND deleted_at=0 LIMIT 1", device, sha).firstOrNull()?.let(::stored)
    @Synchronized fun insert(device: String, m: FileMeta, pool: String, file: String) =
        db.exec("INSERT INTO item(device,cat,path,size,mtime,taken,sha,pool,file,scrubbed) VALUES(?,?,?,?,?,?,?,?,?,?)", device, m.cat, m.path, m.size, m.mtime, m.taken, m.sha, pool, file, System.currentTimeMillis())
    @Synchronized fun touch(id: Long, m: FileMeta) = db.exec("UPDATE item SET mtime=?, path=? WHERE id=?", m.mtime, m.path, id)
    @Synchronized fun setFav(id: Long, fav: Boolean) = db.exec("UPDATE item SET fav=? WHERE id=?", if (fav) 1 else 0, id)
    @Synchronized fun move(id: Long, pool: String, file: String, deletedAt: Long) = db.exec("UPDATE item SET pool=?, file=?, deleted_at=? WHERE id=?", pool, file, deletedAt, id)
    @Synchronized fun remove(id: Long) = db.exec("DELETE FROM item WHERE id=?", id)
    @Synchronized fun refs(pool: String, file: String) = db.query("SELECT count(*) FROM item WHERE pool=? AND file=?", pool, file)[0].l(0)
    @Synchronized fun scrubbed(id: Long) = db.exec("UPDATE item SET scrubbed=? WHERE id=?", System.currentTimeMillis(), id)
    @Synchronized fun toScrub(before: Long, n: Int) = db.query("$itemSql WHERE scrubbed<? AND deleted_at=0 LIMIT ?", before, n).map(::stored)
    @Synchronized fun expired(before: Long) = db.query("$itemSql WHERE deleted_at>0 AND deleted_at<?", before).map(::stored)
    @Synchronized fun checkpoint() = runCatching { db.query("PRAGMA wal_checkpoint(TRUNCATE)") }
}
