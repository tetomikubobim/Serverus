package com.serverus

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.serverus.core.*
import com.serverus.fs.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 기기에서만 되는 것들. 앱을 지우지 않도록 connectedAndroidTest 말고 am instrument 로 돌린다. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val dir = File("/sdcard/Download/ServerusTest/dev").canonicalFile
    private class P : Progress { override val cancelled = false; var sum = 0L; var tot = 0L; override fun total(bytes: Long, files: Int) { tot = bytes }; override fun file(name: String) {}; override fun moved(bytes: Long) { sum += bytes }; override fun fileDone() {}; override fun note(msg: String) {} }
    @Before fun up() { dir.deleteRecursively(); assertTrue(dir.mkdirs()); File(dir, "원본/안쪽").mkdirs(); File(dir, "원본/가.txt").writeText("안녕"); File(dir, "원본/안쪽/b.bin").writeBytes(ByteArray(2_000_000) { (it * 31).toByte() }) }
    @After fun down() { dir.deleteRecursively() }

    private fun same(out: File, sub: String = "원본") { assertEquals("안녕", File(out, "$sub/가.txt").readText()); assertArrayEquals(File(dir, "원본/안쪽/b.bin").readBytes(), File(out, "$sub/안쪽/b.bin").readBytes()) }

    @Test fun zip() { val z = File(dir, "a.zip"); val p = P(); Archive.create(listOf(File(dir, "원본")), z, null, p); assertEquals(p.tot, p.sum); same(Archive.extract(z, null, P())) }

    @Test fun seven_암호() {
        val z = File(dir, "a.7z"); Archive.create(listOf(File(dir, "원본")), z, "비번1", P())
        assertTrue(runCatching { Archive.extract(z, null, P()) }.exceptionOrNull() is NeedPassword)
        assertTrue(runCatching { Archive.extract(z, "틀림", P()) }.exceptionOrNull() is NeedPassword)
        same(Archive.extract(z, "비번1", P()))
        assertTrue(dir.list()!!.none { it.endsWith(".svpart") })
    }

    @Test fun 옛_윈도우_zip_한글() {
        val z = File(dir, "old.zip"); ZipOutputStream(z.outputStream(), Charset.forName("windows-949")).use { it.putNextEntry(ZipEntry("한글폴더/파일.txt")); it.write("x".toByteArray()); it.closeEntry() }
        assertEquals("x", File(Archive.extract(z, null, P()), "한글폴더/파일.txt").readText())
    }

    @Test fun 폴더_밖으로_못_쓴다() {
        val z = File(dir, "evil.zip"); ZipOutputStream(z.outputStream()).use { it.putNextEntry(ZipEntry("../../evil.txt")); it.write(1); it.closeEntry(); it.putNextEntry(ZipEntry("ok.txt")); it.write(1); it.closeEntry() }
        val o = runCatching { Archive.extract(z, null, P()) }.getOrNull()
        assertFalse(File(dir.parentFile, "evil.txt").exists()); assertFalse(File(dir, "evil.txt").exists()); if (o != null) assertTrue(File(o, "ok.txt").exists())
    }

    @Test fun 휴지통() {
        val f = File(dir, "원본/가.txt"); Trash.move(f.path); assertFalse(f.exists())
        val i = Trash.list().first { it.from == f.path }; Trash.restore(i); assertEquals("안녕", f.readText()); assertTrue(Trash.list().none { it.from == f.path })
    }

    /** 태블릿의 SMB 서버에 자기 자신이 붙어서, 스트리밍 주소로 구간을 읽어 본다 */
    @Test fun 스트리밍() {
        val cfg = com.serverus.server.Config.load(Core.ctx.filesDir)
        val s = com.serverus.server.HttpServer(18090, "u", "p", { com.serverus.server.ShareTree(listOf(com.serverus.server.Share("T", dir.path))) }, { ByteArray(0) }, { null }); s.start()
        val c = Conn("devtest", "t", Proto.WEBDAV, "127.0.0.1", 18090, "u", "p"); Core.put(c)
        try {
            val e = Core.fs("devtest").stat("/T/원본/안쪽/b.bin")!!; val all = File(dir, "원본/안쪽/b.bin").readBytes()
            val u = URL(StreamProxy.url("devtest", e))
            val h = u.openConnection() as HttpURLConnection; h.setRequestProperty("Range", "bytes=1500000-1500099"); assertEquals(206, h.responseCode); assertArrayEquals(all.copyOfRange(1_500_000, 1_500_100), h.inputStream.readBytes())
            assertArrayEquals(all, u.readBytes()); assertTrue(cfg.smbPort > 0)
        } finally { Core.remove(c); s.stop() }
    }
}
