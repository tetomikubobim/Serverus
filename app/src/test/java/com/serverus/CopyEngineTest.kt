package com.serverus

import com.serverus.core.*
import com.serverus.fs.*
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.file.Files
import java.util.concurrent.CancellationException

/** 폴더 하나를 뿌리로 삼는 가짜 서버. failAt 바이트마다 연결이 끊긴 척한다. */
class FakeFs(val dir: File, private val failAt: Long = 0, override val canResume: Boolean = true) : Vfs {
    var fails = 0; var bytesRead = 0L; var failRename = false
    private fun f(p: String) = File(dir, p)
    private fun e(p: String) = f(p).let { Entry(it.name, p, it.isDirectory, if (it.isDirectory) 0 else it.length(), it.lastModified()) }
    override fun list(path: String) = f(path).list()!!.map { e(Paths.join(path, it)) }
    override fun stat(path: String) = if (f(path).exists()) e(path) else null
    override fun read(path: String, offset: Long): InputStream { val s = FileInputStream(f(path)); s.channel.position(offset); var n = 0L
        return object : FilterInputStream(s) { override fun read(b: ByteArray, off: Int, len: Int): Int { if (failAt > 0 && n >= failAt) { fails++; throw java.net.SocketException("reset") }; return super.read(b, off, len).also { if (it > 0) { n += it; bytesRead += it } } } } }
    override fun write(path: String, offset: Long): OutputStream = FileOutputStream(f(path), offset > 0).also { if (offset > 0) it.channel.truncate(offset) }
    override fun mkdir(path: String) { f(path).mkdir() }
    override fun deleteFile(path: String) { if (!f(path).delete()) throw Refused("x") }
    override fun deleteDir(path: String) = deleteFile(path)
    override fun rename(from: String, to: String) { if (failRename || f(to).exists() || !f(from).renameTo(f(to))) throw Refused("x") }
    override fun setTime(path: String, time: Long) { f(path).setLastModified(time) }
}

class CopyEngineTest {
    private val a = Files.createTempDirectory("a").toFile(); private val b = Files.createTempDirectory("b").toFile()
    private inner class P(var stopAfter: Long = Long.MAX_VALUE) : Progress { var sum = 0L; var tot = 0L; var files = 0; var count = 0; override val cancelled get() = sum >= stopAfter
        override fun total(bytes: Long, files: Int) { tot = bytes; count = files }; override fun file(name: String) {}; override fun moved(bytes: Long) { sum += bytes }; override fun fileDone() { files++ }; override fun note(msg: String) {} }
    private fun put(d: File, p: String, n: Int, seed: Long = 1) = File(d, p).also { it.parentFile!!.mkdirs(); it.writeBytes(ByteArray(n).also { x -> java.util.Random(seed).nextBytes(x) }); it.setLastModified(1_600_000_000_000) }
    private fun go(x: FakeFs, y: FakeFs, items: List<String>, to: String = "/", clash: Clash = Clash.KEEP_BOTH, move: Boolean = false, p: P = P(), same: Boolean = false): P {
        CopyEngine({ if (it == "a" || same) x else y }, {}, p, listOf(1, 1, 1, 1, 1, 1)).run("a", items.map { x.stat(it)!! }, if (same) "a" else "b", to, clash, move); return p }

    @Test fun 폴더째_복사와_시간_유지() {
        put(a, "d/x/1.bin", 3_000_000); put(a, "d/2.txt", 10); File(a, "d/empty").mkdir()
        val p = go(FakeFs(a), FakeFs(b), listOf("/d"))
        assertArrayEquals(File(a, "d/x/1.bin").readBytes(), File(b, "d/x/1.bin").readBytes()); assertTrue(File(b, "d/empty").isDirectory)
        assertEquals(1_600_000_000_000, File(b, "d/2.txt").lastModified()); assertEquals(p.tot, p.sum); assertEquals(2, p.files)
        assertTrue(b.walk().none { it.name.endsWith(".svpart") })
    }
    @Test fun 끊겨도_이어서_끝낸다() {
        put(a, "big", 12_000_000); val x = FakeFs(a, failAt = 4_000_000)
        val p = go(x, FakeFs(b), listOf("/big"))
        assertArrayEquals(File(a, "big").readBytes(), File(b, "big").readBytes()); assertTrue(x.fails >= 2)
        assertTrue("처음부터 다시 읽지 않아야 한다: ${x.bytesRead}", x.bytesRead < 18_000_000); assertEquals(p.tot, p.sum)
    }
    @Test fun 계속_실패하면_원본을_지우지_않는다() {
        put(a, "big", 12_000_000)
        assertTrue(runCatching { go(FakeFs(a, failAt = 1), FakeFs(b, canResume = false), listOf("/big"), move = true) }.isFailure)
        assertTrue(File(a, "big").exists()); assertFalse(File(b, "big").exists())
    }
    @Test fun 겹칠_때() {
        put(a, "f.txt", 10, 1); put(b, "f.txt", 20, 2)
        go(FakeFs(a), FakeFs(b), listOf("/f.txt"), clash = Clash.SKIP, move = true); assertEquals(20, File(b, "f.txt").length()); assertTrue("건너뛴 원본은 남는다", File(a, "f.txt").exists())
        go(FakeFs(a), FakeFs(b), listOf("/f.txt")); assertEquals(10, File(b, "f (2).txt").length()); assertEquals(20, File(b, "f.txt").length())
        go(FakeFs(a), FakeFs(b), listOf("/f.txt"), clash = Clash.REPLACE); assertEquals(10, File(b, "f.txt").length())
    }
    @Test fun 폴더_합치기에서_건너뛴_것이_있으면_원본을_남긴다() {
        put(a, "d/1", 5); put(a, "d/2", 5); put(b, "d/1", 9)
        go(FakeFs(a), FakeFs(b), listOf("/d"), clash = Clash.SKIP, move = true)
        assertEquals(9, File(b, "d/1").length()); assertEquals(5, File(b, "d/2").length()); assertTrue(File(a, "d/1").exists())
    }
    @Test fun 제자리_복사는_사본을_만든다() {
        put(a, "f.txt", 10); go(FakeFs(a), FakeFs(a), listOf("/f.txt"), clash = Clash.REPLACE, same = true)
        assertEquals(setOf("f.txt", "f (2).txt"), a.list()!!.toSet())
    }
    @Test fun 제자리_이동은_아무것도_안_한다() { put(a, "f.txt", 10); go(FakeFs(a), FakeFs(a), listOf("/f.txt"), move = true, clash = Clash.REPLACE, same = true); assertEquals(listOf("f.txt"), a.list()!!.toList()) }
    @Test fun 자기_안으로는_못_넣는다() { put(a, "d/e/1", 5); assertTrue(runCatching { go(FakeFs(a), FakeFs(a), listOf("/d"), "/d/e", same = true, move = true) }.isFailure); assertTrue(File(a, "d/e/1").exists()) }
    @Test fun 같은_디스크_이동은_이름만_바꾼다() {
        put(a, "f", 5_000_000); File(a, "d").mkdir(); val x = FakeFs(a); go(x, x, listOf("/f"), "/d", move = true, same = true)
        assertEquals(0L, x.bytesRead); assertTrue(File(a, "d/f").exists()); assertFalse(File(a, "f").exists())
    }
    @Test fun 취소하면_찌꺼기가_없다() {
        put(a, "big", 9_000_000)
        assertTrue(runCatching { go(FakeFs(a), FakeFs(b), listOf("/big"), move = true, p = P(3_000_000)) }.exceptionOrNull() is CancellationException)
        assertEquals(0, b.list()!!.size); assertTrue(File(a, "big").exists())
    }
    @Test fun 지우면서_센다() {
        put(a, "d/x/1", 5); put(a, "d/2", 5); put(a, "f", 5); put(a, "남는것", 5); val x = FakeFs(a); val p = P(); val gone = ArrayList<String>()
        val items = listOf("/d", "/f").map { x.stat(it)!! }
        CopyEngine({ x }, {}, p).delete("a", items) { gone += it.name }
        assertEquals(listOf("남는것"), a.list()!!.toList()); assertEquals(5, p.count); assertEquals(5, p.files); assertEquals(listOf("d", "f"), gone)
        CopyEngine({ x }, {}, P()).delete("a", items)   // 이미 없는 것을 다시 지워도 실패가 아니다
    }
    @Test fun 지우다_끊겨도_이어서_지운다() {
        repeat(5) { put(a, "d/$it", 5) }; val x = FakeFs(a); var cut = 0
        val flaky = object : Vfs by x { override fun deleteFile(path: String) { x.deleteFile(path); if (cut++ == 2) throw java.net.SocketException("reset") } }   // 지워졌는데 응답만 못 받음
        val p = P(); CopyEngine({ flaky }, {}, p, listOf(1)).delete("a", listOf(x.stat("/d")!!)); assertEquals(0, a.list()!!.size); assertEquals(6, p.files)
    }
    @Test fun 링크는_따라_들어가_지우지_않는다() {
        put(a, "진짜/1", 5); val x = FakeFs(a); val rm = ArrayList<String>()
        val fs = object : Vfs by x { override fun deleteFile(path: String) { rm += path } }
        CopyEngine({ fs }, {}, P()).delete("a", listOf(x.stat("/진짜")!!.copy(link = true))); assertEquals(listOf("/진짜"), rm); assertTrue(File(a, "진짜/1").exists())
    }
    @Test fun 일괄_이름() {
        assertEquals(listOf("여행 09.jpg", "여행 10.png"), BatchRename.number(listOf("a.jpg", "b.png"), "여행", 9))
        assertEquals("1-a.jpg", BatchRename.number(listOf("a.jpg"), "{n}-{name}", 1)[0])
        assertNotNull(BatchRename.problem(listOf("a", "A"), emptyList())); assertNotNull(BatchRename.problem(listOf("x"), listOf("X"))); assertNotNull(BatchRename.problem(listOf("a/b"), emptyList())); assertNull(BatchRename.problem(listOf("a", "b"), listOf("c")))
    }
}
