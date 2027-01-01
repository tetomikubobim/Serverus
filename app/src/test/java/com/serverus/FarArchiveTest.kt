package com.serverus

import com.serverus.core.*
import com.serverus.fs.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FarArchiveTest {
    private val s = Files.createTempDirectory("s").toFile(); private val home = File(Files.createTempDirectory("h").toFile(), "arc")
    private class P(private val stopAt: String = "") : Progress { val phases = ArrayList<String>(); override var cancelled = false
        override fun total(bytes: Long, files: Int) {}; override fun file(name: String) {}; override fun moved(bytes: Long) {}; override fun fileDone() {}; override fun note(msg: String) {}
        override fun phase(name: String) { phases.add(name); if (name == stopAt) cancelled = true } }
    private fun far(fs: FakeFs, p: P = P()) = FarArchive(home, { if (it == null) LocalFs else fs }, {}, p)
    private fun zip(f: File, vararg e: Pair<String, String>) = ZipOutputStream(f.outputStream()).use { z -> e.forEach { (n, t) -> z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    private fun clean() { assertFalse("임시 파일이 남았다", home.exists()); assertTrue(s.walk().none { it.name.endsWith(".svpart") }) }

    @Test fun 서버의_압축을_옆_폴더에_푼다() {
        File(s, "d/가").mkdirs(); zip(File(s, "d/가.zip"), "1.txt" to "하나", "x/2.txt" to "둘")
        val fs = FakeFs(s); val p = P()
        assertEquals("같은 이름의 폴더가 있으면 피한다", "/d/가 (2)", far(fs, p).extract("s", fs.stat("/d/가.zip")!!, null))
        assertEquals("하나", File(s, "d/가 (2)/1.txt").readText()); assertEquals("둘", File(s, "d/가 (2)/x/2.txt").readText())
        assertEquals(listOf("받는 중", "푸는 중", "올리는 중"), p.phases); assertTrue(File(s, "d/가.zip").exists()); clean()
    }
    @Test fun 그만두거나_실패하면_흔적을_남기지_않는다() {
        zip(File(s, "a.zip"), "1.txt" to "하나"); val fs = FakeFs(s)
        for (at in listOf("받는 중", "푸는 중", "올리는 중")) { assertTrue(at, runCatching { far(fs, P(at)).extract("s", fs.stat("/a.zip")!!, null) }.isFailure); assertEquals(listOf("a.zip"), s.list()!!.toList()); clean() }
        fs.failRename = true
        assertTrue(runCatching { far(fs).extract("s", fs.stat("/a.zip")!!, null) }.isFailure); assertEquals(listOf("a.zip"), s.list()!!.toList()); clean()
    }
    @Test fun 서버의_파일을_묶어_올린다() {
        File(s, "d/e").mkdirs(); File(s, "d/1.txt").writeText("하나"); File(s, "d/e/2.txt").writeText("둘"); File(s, "3.txt").writeText("셋")
        val fs = FakeFs(s); far(fs).create("s", listOf(fs.stat("/d")!!, fs.stat("/3.txt")!!), "/", "묶음.zip", null)
        java.util.zip.ZipFile(File(s, "묶음.zip")).use { z -> assertEquals(setOf("3.txt", "d/", "d/1.txt", "d/e/", "d/e/2.txt"), z.entries().asSequence().map { it.name }.toSet()); assertEquals("둘", z.getInputStream(z.getEntry("d/e/2.txt")).readBytes().decodeToString()) }
        assertTrue(File(s, "d/1.txt").exists()); clean()
    }
}
