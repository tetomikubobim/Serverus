package com.serverus

import com.serverus.fs.*
import com.serverus.server.HttpServer
import com.serverus.server.Share
import com.serverus.server.ShareTree
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

/** 우리 WebDAV 서버와 우리 WebDAV 클라이언트를 맞물려 본다 */
class HttpServerTest {
    private val dir: File = Files.createTempDirectory("sv").toFile()
    private val port = 18080
    private lateinit var server: HttpServer
    private val pin = CertPin({ null }) { _, _ -> }

    @Before fun up() {
        File(dir, "a").mkdir(); File(dir, "ro").mkdir(); File(dir, "ro/x.txt").writeText("hi")
        server = HttpServer(port, "u", "p:w", { ShareTree(listOf(Share("공유", "$dir/a"), Share("RO", "$dir/ro", true))) }, { "PAGE".toByteArray() }, { null })
        server.start()
    }
    @After fun down() { server.stop(); dir.deleteRecursively() }
    private fun fs() = DavFs("http://127.0.0.1:$port", "u", "p:w", pin)

    @Test fun webdav_한바퀴() = FsRound.run(fs(), "/공유", 5_000_000)

    @Test fun 틀린_비밀번호() { assertTrue(runCatching { DavFs("http://127.0.0.1:$port", "u", "x", pin) }.exceptionOrNull()!!.message!!.contains("비밀번호")) }

    @Test fun 읽기_전용은_못_쓴다() {
        val f = fs()
        assertEquals("hi", f.read("/RO/x.txt").use { it.readBytes().decodeToString() })
        assertTrue(runCatching { f.write("/RO/y.txt").use { it.write(1) } }.isFailure)
        assertTrue(runCatching { f.deleteFile("/RO/x.txt") }.isFailure)
        assertTrue(runCatching { f.deleteDir("/공유") }.isFailure)
        assertTrue(File(dir, "ro/x.txt").exists())
    }

    @Test fun 공유_밖으로_못_나간다() {
        val t = ShareTree(listOf(Share("A", "$dir/a")))
        assertTrue(t.resolve("/A/../../../etc/passwd").let { it == null || it.isRoot })
        assertNull(t.resolve("/ro/x.txt"))
        assertEquals(File("$dir/a/b"), t.resolve("/A/x/../b")!!.file)
        File(dir, "a/.Trash-serverus").mkdir()
        assertNull(t.resolve("/A/.Trash-serverus"))
    }

    @Test fun 중간에_끊긴_올리기는_원본을_지킨다() {
        File(dir, "a/k.txt").writeText("원본")
        java.net.Socket("127.0.0.1", port).use { s ->
            val a = java.util.Base64.getEncoder().encodeToString("u:p:w".toByteArray())
            s.getOutputStream().write("PUT /%EA%B3%B5%EC%9C%A0/k.txt HTTP/1.1\r\nHost: x\r\nAuthorization: Basic $a\r\nContent-Length: 1000\r\n\r\nabc".toByteArray())
        }
        Thread.sleep(300)
        assertEquals("원본", File(dir, "a/k.txt").readText())
        assertEquals(listOf("k.txt"), File(dir, "a").list()!!.toList())
    }

    @Test fun 덮어쓰기_금지와_자기_안으로_옮기기() {
        val f = fs(); f.mkdir("/공유/d"); f.write("/공유/1").use { it.write(1) }; f.write("/공유/2").use { it.write(2) }
        assertTrue(runCatching { f.rename("/공유/1", "/공유/2") }.isFailure)
        assertTrue(runCatching { f.rename("/공유/d", "/공유/d/e") }.isFailure)
        assertTrue(File(dir, "a/d").isDirectory)
    }

    @Test fun 범위() {
        assertEquals(0L..4L, HttpServer.parseRange("bytes=0-4", 10)); assertEquals(7L..9L, HttpServer.parseRange("bytes=-3", 10))
        assertEquals(5L..9L, HttpServer.parseRange("bytes=5-", 10)); assertTrue(HttpServer.parseRange("bytes=10-", 10)!!.isEmpty()); assertNull(HttpServer.parseRange("bytes=0-1,3-4", 10))
    }

    @Test fun 허용_주소() {
        fun ok(s: String) = ShareTree.allowed(InetAddress.getByName(s))
        assertTrue(ok("192.168.0.3")); assertTrue(ok("100.100.1.1")); assertTrue(ok("10.1.1.1")); assertTrue(ok("fd7a::1"))
        assertFalse(ok("8.8.8.8")); assertFalse(ok("100.10.0.1")); assertFalse(ok("2001:db8::1"))
    }
}
