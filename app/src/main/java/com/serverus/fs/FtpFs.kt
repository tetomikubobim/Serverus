package com.serverus.fs

import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.time.Duration
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** FTP 연결 하나로는 한 번에 한 가지만 되므로, 전송 중에는 연결을 빌려주고 필요하면 새로 만든다. */
class FtpFs(private val host: String, private val port: Int, private val user: String, private val password: String, private val tls: Boolean, private val pin: CertPin) : Vfs {
    private val idle = ArrayDeque<FTPClient>()
    private var mlsd: Boolean? = null

    init { give(connect()) }

    private fun connect(): FTPClient {
        val c = if (tls) FTPSClient("TLS", false).apply { trustManager = pin.trustManager(host, port) } else FTPClient()
        c.controlEncoding = "UTF-8"
        c.connectTimeout = 10_000
        c.defaultTimeout = 20_000
        c.setDataTimeout(Duration.ofSeconds(30))
        c.connect(host, port)
        if (!FTPReply.isPositiveCompletion(c.replyCode)) throw IOException("FTP 서버가 거절했습니다")
        if (!c.login(user.ifEmpty { "anonymous" }, password)) { c.disconnect(); throw Refused("아이디나 비밀번호가 틀립니다") }
        if (c is FTPSClient) { c.execPBSZ(0); c.execPROT("P") }
        c.enterLocalPassiveMode()
        c.setFileType(FTP.BINARY_FILE_TYPE)
        c.bufferSize = 1 shl 18
        return c
    }

    @Synchronized private fun give(c: FTPClient) { if (idle.size < 3) idle.add(c) else runCatching { c.disconnect() } }

    private fun take(): FTPClient {
        while (true) {
            val c = synchronized(this) { idle.removeLastOrNull() } ?: return connect()
            if (runCatching { c.sendNoOp() }.getOrDefault(false)) return c
            runCatching { c.disconnect() }
        }
    }

    private fun <T> use(f: (FTPClient) -> T): T {
        val c = take()
        val r = try { f(c) } catch (e: IOException) { if (e !is Refused) runCatching { c.disconnect() } else give(c); throw e }
        give(c)
        return r
    }

    private fun FTPClient.check(ok: Boolean) { if (!ok) throw Refused(replyString?.trim().orEmpty().ifEmpty { "FTP 오류" }) }

    override fun list(path: String): List<Entry> = use { c ->
        if (mlsd == null) mlsd = runCatching { c.hasFeature("MLST") }.getOrDefault(false)
        val files: Array<FTPFile> = if (mlsd == true) c.mlistDir(path) else { c.check(c.changeWorkingDirectory(path)); c.listFiles() }
        c.check(FTPReply.isPositiveCompletion(c.replyCode))
        files.filterNotNull().map { it to Paths.name(it.name) }.filter { Paths.safe(it.second) }.map { (f, n) ->
            Entry(n, Paths.join(path, n), f.isDirectory, if (f.isDirectory) 0 else f.size, f.timestamp?.timeInMillis ?: 0)
        }
    }

    override fun stat(path: String): Entry? = if (path == "/") Entry("", "/", true) else list(Paths.parent(path)).find { it.name == Paths.name(path) }

    override fun read(path: String, offset: Long): InputStream {
        val c = take()
        c.restartOffset = offset
        val s = c.retrieveFileStream(path) ?: run { val m = c.replyString; give(c); throw Refused(m) }
        return object : FilterInputStream(s) {
            var ended = false
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it < 0) ended = true }
            override fun close() {
                super.close()
                // 끝까지 읽지 않았으면 연결 상태가 어긋나므로 버린다
                if (ended && runCatching { c.completePendingCommand() }.getOrDefault(false)) give(c) else runCatching { c.disconnect() }
            }
        }
    }

    override fun write(path: String, offset: Long): OutputStream {
        val c = take()
        c.restartOffset = offset
        val s = c.storeFileStream(path) ?: run { val m = c.replyString; give(c); throw Refused(m) }
        return object : FilterOutputStream(s) {
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() {
                super.close()
                if (!c.completePendingCommand()) { val m = c.replyString; runCatching { c.disconnect() }; throw IOException("올리기 실패: $m") }
                give(c)
            }
        }
    }

    override fun mkdir(path: String) = use { c -> if (!c.makeDirectory(path) && !c.changeWorkingDirectory(path)) c.check(false) }
    override fun deleteFile(path: String) = use { it.check(it.deleteFile(path)) }
    override fun deleteDir(path: String) = use { it.check(it.removeDirectory(path)) }
    override fun rename(from: String, to: String) = use { it.check(it.rename(from, to)) }
    override fun setTime(path: String, time: Long) {
        if (time <= 0) return
        val s = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(time))
        use { it.setModificationTime(path, s) }
    }

    @Synchronized override fun close() { idle.forEach { runCatching { it.disconnect() } }; idle.clear() }
}
