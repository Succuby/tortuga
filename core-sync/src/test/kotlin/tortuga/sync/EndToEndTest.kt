package tortuga.sync

import tortuga.common.*
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.*

class EndToEndTest {
    private val root = Files.createTempDirectory("tortuga").toFile()
    private val pf = object : Platform {
        override val name = "Test Vault"; override val kind = "Test"; override val dataDir = File(root, "data")
        override fun openDb(f: File) = JdbcDb(f)
        override fun volumes() = listOf(Pool("vol1", "Disk", File(root, "disk").also { it.mkdirs() }.path, 1L shl 40, 1L shl 39))
        override fun defaultPool() = Pool("", "Disk", File(root, "disk/Tortuga").path)
        override fun eject(p: Pool) = "ok"
        override fun open(f: File, mime: String): String? = null
        override fun saveCopy(f: File, name: String, mime: String) = "saved"
    }

    @Test fun pairBackupDedupResumeCatalog() {
        val srv = TortugaServer(pf); srv.start()
        try {
            val cfg = Pairing.pair(srv.pairPayload().replace(Regex("d=.*")) { m ->
                // force loopback for the test
                val info = Pairing.parse(m.value).copy(lan = listOf("127.0.0.1"), mesh = emptyList())
                "d=" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(JSON.encodeToString(PairInfo.serializer(), info).toByteArray())
            }, PairReq("", "Galaxy Z Fold 8", "Samsung", "SM-F976B", "abcd1234", "phone"))
            val cache = File(root, "cache")
            val v = RemoteVault(cfg, cache, {}, { false }, { _, _ -> null }, { _, _, _ -> "" })
            assertEquals(Presence.HOME, v.connect())

            val big = Random(1).nextBytes(3_500_000)
            val now = System.currentTimeMillis()
            fun lf(path: String, b: ByteArray, cat: String = Cat.PHOTO) = LocalFile(FileMeta(path, b.size.toLong(), now, cat, now), { b.inputStream() }, { byteArrayOf(1, 2, 3) })
            val p1 = v.backup(listOf(lf("DCIM/Camera/a.jpg", big), lf("Download/x.pdf", "hello".toByteArray(), Cat.DOWNLOAD)), { false })
            assertEquals(2, p1.done)
            val stored = File(root, "disk/Tortuga/devices").walk().filter { it.isFile && it.name == "a.jpg" }.single()
            assertContentEquals(big, stored.readBytes())
            val mod = stored.lastModified()

            // renamed/moved copy -> zero-byte skip, no rewrite
            v.backup(listOf(lf("Pictures/moved.jpg", big)), { false })
            assertEquals(mod, stored.lastModified())
            assertEquals(1, File(root, "disk/Tortuga/devices").walk().count { it.isFile && it.length() == big.size.toLong() })

            // resume: pre-seed half a tmp file then back up a new file
            val other = Random(2).nextBytes(2_000_000)
            val sha = Crypto.sha256(other)
            val dev = srv.store.devices().single().info
            File(root, "disk/Tortuga/devices/${dev.dir}/.tmp/$sha.tmp").writeBytes(other.copyOf(1_000_000))
            v.backup(listOf(lf("DCIM/Camera/b.jpg", other)), { false })
            assertContentEquals(other, File(root, "disk/Tortuga/devices").walk().filter { it.name == "b.jpg" }.single().readBytes())

            v.pullCatalog()
            assertEquals(4, v.catalog.value!!.items.size)
            assertTrue(dev.dir.startsWith("Samsung_SM-F976B_"))
            // signed catalog survives offline reload
            val v2 = RemoteVault(cfg, cache, {}, { false }, { _, _ -> null }, { _, _, _ -> "" })
            assertEquals(4, v2.catalog.value!!.items.size)
            // trash + restore
            val a = srv.store.items().first { it.item.path == "DCIM/Camera/b.jpg" }
            srv.trash(a); assertTrue(srv.store.item(a.item.id)!!.item.deletedAt > 0)
            srv.untrash(srv.store.item(a.item.id)!!); assertEquals(0, srv.store.item(a.item.id)!!.item.deletedAt)
            assertTrue(srv.fileOf(srv.store.item(a.item.id)!!)!!.exists())
        } finally { srv.stop() }
    }
}
