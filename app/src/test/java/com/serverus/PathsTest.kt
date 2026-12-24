package com.serverus

import com.serverus.fs.CertPin
import com.serverus.fs.Paths
import com.serverus.fs.ReadAhead
import org.junit.Assert.*
import org.junit.Test

class PathsTest {
    @Test fun 경로() {
        assertEquals("/a", Paths.join("/", "a")); assertEquals("/a/b", Paths.join("/a", "b"))
        assertEquals("/", Paths.parent("/a")); assertEquals("/a", Paths.parent("/a/b/"))
        assertFalse(Paths.safe("..")); assertFalse(Paths.safe("a/b"))
    }
    @Test fun 안_겹치는_이름() {
        val have = setOf("a.txt", "a (2).txt", ".x")
        assertEquals("a (3).txt", Paths.free("a.txt") { it in have })
        assertEquals(".x (2)", Paths.free(".x") { it in have })
    }
    @Test fun 미리_읽기는_순서를_지킨다() {
        val data = ByteArray(100_003) { (it * 7).toByte() }
        val s = ReadAhead(5, data.size.toLong(), 1000, 4, { b, off -> Thread.sleep((off % 3)); System.arraycopy(data, off.toInt(), b, 0, b.size); b.size }) {}
        assertArrayEquals(data.copyOfRange(5, data.size), s.use { it.readBytes() })
    }
    @Test fun 인증서가_바뀌면_막는다() {
        val m = HashMap<String, String>(); val p = CertPin(m::get) { k, v -> m[k] = v }
        assertTrue(p.check("h", 1, byteArrayOf(1))); assertTrue(p.check("h", 1, byteArrayOf(1))); assertFalse(p.check("h", 1, byteArrayOf(2)))
    }
}
