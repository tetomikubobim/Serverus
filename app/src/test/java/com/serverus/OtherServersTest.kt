package com.serverus

import com.serverus.fs.*
import com.serverus.server.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

class OtherServersTest {
    private val dir: File = Files.createTempDirectory("sv").toFile()
    private val tree = { ShareTree(listOf(Share("공유", "$dir/a"), Share("RO", "$dir/ro", true))) }
    private val pin = CertPin({ null }) { _, _ -> }
    init { File(dir, "a").mkdir(); File(dir, "ro").mkdir(); File(dir, "ro/x.mp4").writeText("hi") }

    private fun readOnly(fs: Vfs) {
        assertEquals(setOf("공유", "RO"), fs.list("/").map { it.name }.toSet())
        assertEquals("hi", fs.read("/RO/x.mp4").use { it.readBytes().decodeToString() })
        assertTrue(runCatching { fs.write("/RO/y").use { it.write(1) } }.isFailure)
        assertTrue(runCatching { fs.deleteFile("/RO/x.mp4") }.isFailure)
        assertTrue(File(dir, "ro/x.mp4").exists())
    }

    @Test fun ftp_와_ftps() {
        val e = FtpEngine(12121, "u", "pw", Keys(dir), tree); e.start()
        try {
            for (tls in listOf(false, true)) FtpFs("127.0.0.1", 12121, "u", "pw", tls, pin).use { FsRound.run(it, "/공유", 5_000_000); readOnly(it) }
            assertTrue(runCatching { FtpFs("127.0.0.1", 12121, "u", "bad", false, pin) }.isFailure)
        } finally { e.stop() }
    }

    @Test fun sftp() {
        val e = SftpEngine(12222, "u", "pw", Keys(dir), dir, tree); e.start()
        try {
            SftpFs("127.0.0.1", 12222, "u", "pw", pin).use { FsRound.run(it, "/공유", 5_000_000); readOnly(it) }
            assertTrue(runCatching { SftpFs("127.0.0.1", 12222, "u", "bad", pin) }.isFailure)
        } finally { e.stop() }
    }

    @Test fun dlna_목록과_재생() {
        val d = Dlna(18081, "x", tree); val h = HttpServer(18081, "u", "p", tree, { ByteArray(0) }, { null }); h.extra = d::handle
        d.start(); h.start()
        try {
            fun browse(id: String): String {
                val c = URL("http://127.0.0.1:18081/dlna/control").openConnection() as HttpURLConnection
                c.doOutput = true; c.setRequestProperty("SOAPACTION", "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"")
                c.outputStream.write("<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:Browse xmlns:u=\"urn:schemas-upnp-org:service:ContentDirectory:1\"><ObjectID>$id</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><StartingIndex>0</StartingIndex><RequestedCount>0</RequestedCount></u:Browse></s:Body></s:Envelope>".toByteArray())
                return c.inputStream.readBytes().decodeToString()
            }
            assertTrue(browse("0").contains("/RO"))
            val x = browse("/RO"); assertTrue(x, x.contains("/dlna/f/RO/x.mp4"))
            assertEquals("hi", URL("http://127.0.0.1:18081/dlna/f/RO/x.mp4").readText())
            assertEquals(401, (URL("http://127.0.0.1:18081/RO/x.mp4").openConnection() as HttpURLConnection).responseCode)
        } finally { d.stop(); h.stop() }
    }
}
