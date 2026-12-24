package com.serverus

import com.serverus.fs.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.MessageDigest

/** 실제 서버를 상대로 하는 시험. SV_HOST, SV_PASS 환경 변수가 있을 때만 돈다. */
class RemoteFsTest {
    init { java.security.Security.addProvider(org.bouncycastle.jce.provider.BouncyCastleProvider()) }   // App.onCreate 와 같게

    private val host = System.getenv("SV_HOST").orEmpty()
    private val pass = System.getenv("SV_PASS").orEmpty()

    @Test fun smb() {
        assumeTrue(host.isNotEmpty())
        SmbFs(host, 4450, "serverus", pass).use { fs ->
            println("공유 목록: " + runCatching { fs.list("/").map { it.name } })
            FsRound.run(fs, "/Internal/Download/ServerusTest", 24_000_000)
        }
    }

    private val pin = CertPin({ null }) { _, _ -> }
    private fun go(fs: () -> Vfs) { assumeTrue(host.isNotEmpty()); fs().use { FsRound.run(it, "/Internal/Download/ServerusTest", 24_000_000) } }
    @Test fun webdav() = go { DavFs("http://$host:8088", "serverus", pass, pin) }
    @Test fun sftp() = go { SftpFs(host, 2222, "serverus", pass, pin) }
    @Test fun ftp() = go { FtpFs(host, 2121, "serverus", pass, false, pin) }
    @Test fun ftps() = go { FtpFs(host, 2121, "serverus", pass, true, pin) }
}

/** 어떤 Vfs 든 똑같이 통과해야 하는 시험 */
object FsRound {
    fun run(fs: Vfs, base: String, size: Int) {
        run {   // 영상 중계용 구간 읽기: 여러 스레드가 아무 자리나
            val src = ByteArray(3_000_001).also { java.util.Random(3).nextBytes(it) }; val rp = "${base}/구간 시험.bin"
            fs.write(rp).use { it.write(src) }
            val rd = fs.reader(rp)
            if (fs is FtpFs) assertNull(rd) else rd!!.use { r ->
                val bad = java.util.concurrent.atomic.AtomicInteger()
                (0 until 6).map { k -> kotlin.concurrent.thread { for (j in k until 60 step 6) { val at = j * 49_000; val b = ByteArray(minOf(262_144, src.size - at)); val ok = runCatching { r.read(b, at.toLong()) == b.size && b.contentEquals(src.copyOfRange(at, at + b.size)) }.getOrDefault(false); if (!ok) bad.incrementAndGet() } } }.forEach { it.join() }
                assertEquals(0, bad.get())
            }
            fs.deleteFile(rp)
        }
        val dir = "$base/시험 #1 100%"
        fs.stat(dir)?.let { fs.deleteTree(it) }
        fs.mkdir(dir)
        val data = ByteArray(size).also { java.util.Random(3).nextBytes(it) }
        val t0 = System.nanoTime()
        fs.write("$dir/가 나.bin").use { o -> var i = 0; while (i < data.size) { val n = minOf(1 shl 20, data.size - i); o.write(data, i, n); i += n } }
        val t1 = System.nanoTime()
        val back = fs.read("$dir/가 나.bin").use { it.readBytes() }
        val t2 = System.nanoTime()
        assertArrayEquals(sha(data), sha(back))
        println("${fs.javaClass.simpleName} 쓰기 %.1f 읽기 %.1f MB/s".format(size * 1e3 / (t1 - t0), size * 1e3 / (t2 - t1)))
        assertArrayEquals(data.copyOfRange(size / 2, size / 2 + 100), fs.read("$dir/가 나.bin", size / 2L).use { s -> ByteArray(100).also { java.io.DataInputStream(s).readFully(it) } })
        if (fs.canResume) {
            fs.write("$dir/이어.bin").use { it.write(data, 0, 1000) }
            fs.write("$dir/이어.bin", 1000).use { it.write(data, 1000, 2000) }
            assertArrayEquals(data.copyOf(3000), fs.read("$dir/이어.bin").use { it.readBytes() })
        }
        fs.setTime("$dir/가 나.bin", 1_600_000_000_000)
        fs.rename("$dir/가 나.bin", "$dir/새 이름.bin")
        val l = fs.list(dir).associateBy { it.name }
        assertEquals(size.toLong(), l.getValue("새 이름.bin").size)
        assertFalse(l.containsKey("가 나.bin"))
        assertNull(fs.stat("$dir/없음"))
        fs.deleteTree(fs.stat(dir)!!)
        assertNull(fs.stat(dir))
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
}
