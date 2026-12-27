package com.serverus.fs

import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.InputStream
import java.io.OutputStream
import java.security.PublicKey
import java.util.EnumSet

class SftpFs(host: String, port: Int, user: String, password: String, pin: CertPin) : Vfs {
    private val ssh = SSHClient(DefaultConfig().apply {
        keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
        // 하드웨어 가속이 되는 AES 를 먼저 제안한다
        cipherFactories = cipherFactories.sortedBy { f -> listOf("aes128-gcm@openssh.com", "aes256-gcm@openssh.com", "aes128-ctr", "aes256-ctr").indexOf(f.name).let { if (it < 0) 9 else it } }
    })
    private val sftp: SFTPClient

    init {
        try {
            ssh.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(h: String, p: Int, key: PublicKey) = pin.check(host, port, key.encoded)
                override fun findExistingAlgorithms(h: String, p: Int): List<String> = emptyList()
            })
            ssh.connectTimeout = 10_000
            ssh.timeout = 30_000
            ssh.connect(host, port)
            ssh.connection.keepAlive.keepAliveInterval = 20
            ssh.authPassword(user, password)
            sftp = ssh.newSFTPClient()
        } catch (e: Exception) { runCatching { ssh.close() }; throw e }
    }

    private fun entry(path: String, a: FileAttributes, dir: Boolean) = Entry(Paths.name(path), path, dir, if (dir) 0 else a.size, a.mtime * 1000)

    override fun list(path: String) = sftp.ls(path).filter { Paths.safe(it.name) }.map { r ->
        val p = Paths.join(path, r.name)
        // 심볼릭 링크는 가리키는 쪽을 본다
        val link = r.attributes.type == FileMode.Type.SYMLINK
        val a = if (link) runCatching { sftp.stat(p) }.getOrDefault(r.attributes) else r.attributes
        entry(p, a, a.type == FileMode.Type.DIRECTORY).copy(link = link)
    }

    override fun stat(path: String) = sftp.statExistence(path)?.let { entry(path, it, it.type == FileMode.Type.DIRECTORY) }

    override fun read(path: String, offset: Long): InputStream {
        val f = sftp.open(path)
        val s = f.ReadAheadRemoteFileInputStream(32, offset)
        return object : java.io.FilterInputStream(s) { override fun close() { super.close(); f.close() } }
    }

    override fun reader(path: String): RandomReader {
        val f = sftp.open(path)
        return object : RandomReader {
            override fun read(b: ByteArray, at: Long): Int { var n = 0; while (n < b.size) { val r = f.read(at + n, b, n, b.size - n); if (r <= 0) break; n += r }; return n }
            override fun close() = f.close()
        }
    }

    override fun write(path: String, offset: Long): OutputStream {
        val mode = EnumSet.of(OpenMode.WRITE, OpenMode.CREAT).apply { if (offset == 0L) add(OpenMode.TRUNC) }
        val f = sftp.open(path, mode)
        val s = f.RemoteFileOutputStream(offset, 32)
        return object : java.io.FilterOutputStream(java.io.BufferedOutputStream(s, 32 * 1024)) {
            override fun write(b: ByteArray, off: Int, len: Int) { var o = off; while (o < off + len) { val n = minOf(32 * 1024, off + len - o); s.write(b, o, n); o += n } }
            override fun write(b: Int) = s.write(b)
            override fun close() { s.close(); f.close() }
        }
    }

    override fun mkdir(path: String) { if (sftp.statExistence(path) == null) sftp.mkdir(path) }
    override fun deleteFile(path: String) = sftp.rm(path)
    override fun deleteDir(path: String) = sftp.rmdir(path)
    override fun rename(from: String, to: String) = sftp.rename(from, to)
    override fun setTime(path: String, time: Long) { if (time > 0) sftp.setattr(path, FileAttributes.Builder().withAtimeMtime(time / 1000, time / 1000).build()) }
    override fun close() { runCatching { sftp.close() }; runCatching { ssh.close() } }
}
