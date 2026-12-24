package com.serverus.fs

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.jce.JceSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** 뿌리("/")는 공유 목록, 그 아래 첫 칸이 공유 이름이다. */
class SmbFs(host: String, port: Int, user: String, password: String) : Vfs {
    private val client = SMBClient(
        SmbConfig.builder().withTimeout(20, TimeUnit.SECONDS).withSoTimeout(60, TimeUnit.SECONDS)
            .withBufferSize(1 shl 20).withMultiProtocolNegotiate(true)
            .withSecurityProvider(JceSecurityProvider()).build()   // 기본값(자바 구현)은 태블릿에서 12MB/s, 이건 하드웨어 암호화라 150MB/s
    )
    private val session: Session
    private val shares = HashMap<String, DiskShare>()

    init {
        try {
            val domain = user.substringBefore('\\', "")
            val auth = if (user.isEmpty()) AuthenticationContext.guest() else AuthenticationContext(user.substringAfter('\\'), password.toCharArray(), domain)
            session = client.connect(host, port).authenticate(auth)
        } catch (e: Exception) { client.close(); throw e }
    }

    @Synchronized
    private fun share(name: String) = shares.getOrPut(name) { session.connectShare(name) as DiskShare }

    private fun <T> at(path: String, f: DiskShare.(String) -> T): T {
        val p = path.trim('/')
        return share(p.substringBefore('/')).f(p.substringAfter('/', "").replace('/', '\\'))
    }

    override fun list(path: String): List<Entry> {
        if (path == "/") return ServerService(SMBTransportFactories.SRVSVC.getTransport(session)).shares1
            .filter { it.type and 0xFFFF == 0 && !it.netName.endsWith("$") }.map { Entry(it.netName, "/" + it.netName, true) }
        return at(path) { p ->
            list(p).filter { Paths.safe(it.fileName) }.map {
                val dir = it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
                Entry(it.fileName, Paths.join(path, it.fileName), dir, if (dir) 0 else it.endOfFile, it.lastWriteTime.toEpochMillis())
            }
        }
    }

    override fun stat(path: String): Entry? {
        if (path.trim('/').indexOf('/') < 0) return Entry(Paths.name(path), path, true)
        return try {
            at(path) { p ->
                val i: FileAllInformation = getFileInformation(p)
                Entry(Paths.name(path), path, i.standardInformation.isDirectory, i.standardInformation.endOfFile, i.basicInformation.lastWriteTime.toEpochMillis())
            }
        } catch (e: SMBApiException) {
            if (e.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || e.status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND) null else throw e
        }
    }

    private fun DiskShare.open(p: String, access: AccessMask, how: SMB2CreateDisposition): File = openFile(
        p, EnumSet.of(access), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), EnumSet.allOf(SMB2ShareAccess::class.java),
        how, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
    )

    override fun read(path: String, offset: Long): InputStream {
        val f = at(path) { p -> open(p, AccessMask.GENERIC_READ, SMB2CreateDisposition.FILE_OPEN) }
        val size = f.getFileInformation(com.hierynomus.msfscc.fileinformation.FileStandardInformation::class.java).endOfFile
        // 조각 여러 개를 미리 요청해 두어야 Wi-Fi 에서 속도가 나온다
        return ReadAhead(offset, size, 1 shl 20, 4, { b, off -> readFully(f, b, off) }) { f.close() }
    }

    override fun reader(path: String): RandomReader {
        val f = at(path) { p -> open(p, AccessMask.GENERIC_READ, SMB2CreateDisposition.FILE_OPEN) }
        return object : RandomReader { override fun read(b: ByteArray, at: Long) = readFully(f, b, at); override fun close() = f.close() }
    }

    private fun readFully(f: File, b: ByteArray, off: Long): Int {
        var n = 0
        while (n < b.size) {
            val r = f.read(b, off + n, n, b.size - n)
            if (r <= 0) break
            n += r
        }
        return n
    }

    override fun write(path: String, offset: Long): OutputStream {
        val f = at(path) { p -> open(p, AccessMask.GENERIC_WRITE, if (offset == 0L) SMB2CreateDisposition.FILE_OVERWRITE_IF else SMB2CreateDisposition.FILE_OPEN_IF) }
        return object : OutputStream() {
            var pos = offset
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                var n = 0
                while (n < len) n += f.write(b, pos + n, off + n, len - n).toInt()
                pos += len
            }
            override fun close() = f.close()
        }
    }

    override fun mkdir(path: String) = at(path) { p -> if (!folderExists(p)) mkdir(p) }
    override fun deleteFile(path: String) = at(path) { p -> rm(p) }
    override fun deleteDir(path: String) = at(path) { p -> rmdir(p, false) }
    override fun rename(from: String, to: String) {
        fun share(p: String) = p.trim('/').substringBefore('/')
        if (share(from) != share(to)) throw java.io.IOException("다른 공유로는 바로 옮길 수 없습니다")
        val target = to.trim('/').substringAfter('/').replace('/', '\\')
        at(from) { p ->
            open(p, EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_READ), null, EnumSet.allOf(SMB2ShareAccess::class.java), SMB2CreateDisposition.FILE_OPEN, null)
                .use { it.rename(target, false) }
        }
    }

    override fun setTime(path: String, time: Long) {
        if (time <= 0) return
        val t = FileTime.ofEpochMillis(time)
        at(path) { p -> setFileInformation(p, FileBasicInformation(FileBasicInformation.DONT_SET, FileBasicInformation.DONT_SET, t, FileBasicInformation.DONT_SET, 0)) }
    }

    override fun close() { runCatching { client.close() } }
}
