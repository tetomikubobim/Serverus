package com.serverus.server

import org.apache.sshd.common.cipher.BuiltinCiphers
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.util.OsUtils
import org.apache.sshd.common.util.io.PathUtils
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.subsystem.SubsystemFactory
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.time.Duration

/** SSH 는 Apache SSHD 가 맡고, 그 안의 SFTP v3 만 직접 처리한다. 셸이나 명령 실행은 열지 않는다. */
class SftpEngine(private val port: Int, private val user: String, private val password: String, private val keys: Keys, home: File, private val tree: () -> ShareTree) {
    private var server: SshServer? = null
    val running get() = server?.isOpen == true

    init {
        if (System.getProperty("java.vm.name") == "Dalvik") OsUtils.setAndroid(true)
        PathUtils.setUserHomeFolderResolver { home.toPath() }
    }

    fun start() {
        val s = SshServer.setUpDefaultServer()
        s.port = port
        // ChaCha20 은 태블릿에서 가속이 안 돼 느리다. AES 만 받는다.
        s.cipherFactories = listOf(BuiltinCiphers.aes128gcm, BuiltinCiphers.aes256gcm, BuiltinCiphers.aes128ctr, BuiltinCiphers.aes192ctr, BuiltinCiphers.aes256ctr)
        s.keyPairProvider = KeyPairProvider.wrap(keys.pair())
        s.setPasswordAuthenticator { u, p, _ ->
            (ShareTree.samePassword(u, user) && ShareTree.samePassword(p, password)).also { if (!it) Thread.sleep(1000) }
        }
        s.addSessionListener(object : SessionListener {
            override fun sessionCreated(session: Session) {
                val a = (session.ioSession.remoteAddress as? InetSocketAddress)?.address
                if (a == null || !ShareTree.allowed(a)) session.close(true)
            }
        })
        CoreModuleProperties.IDLE_TIMEOUT.set(s, Duration.ofMinutes(30))
        CoreModuleProperties.NIO2_READ_TIMEOUT.set(s, Duration.ofMinutes(31))
        s.subsystemFactories = listOf(object : SubsystemFactory {
            override fun getName() = "sftp"
            override fun createSubsystem(c: ChannelSession): Command = Sftp(tree)
        })
        s.start()
        server = s
    }

    fun stop() { runCatching { server?.stop(true) }; server = null }
}

private class Sftp(private val tree: () -> ShareTree) : Command {
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private lateinit var exit: ExitCallback
    private var thread: Thread? = null
    private val handles = HashMap<Int, Any>()
    private var nextHandle = 1

    private class Dir(var left: List<Pair<String, File>>)
    private class Open(val raf: RandomAccessFile, val file: File)

    override fun setInputStream(i: InputStream) { input = i }
    override fun setOutputStream(o: OutputStream) { output = o }
    override fun setErrorStream(e: OutputStream) {}
    override fun setExitCallback(c: ExitCallback) { exit = c }
    override fun start(c: ChannelSession, e: Environment) { thread = Thread({ loop() }, "sftp").apply { isDaemon = true; start() } }
    override fun destroy(c: ChannelSession) { thread?.interrupt() }

    private fun loop() {
        try {
            val d = DataInputStream(input.buffered(1 shl 16))
            while (true) {
                val len = d.readInt()
                if (len < 1 || len > 1 shl 20) break
                val b = ByteArray(len); d.readFully(b)
                packet(ByteBuffer.wrap(b))
                if (d.available() == 0) output.flush()
            }
        } catch (_: EOFException) {
        } catch (_: Exception) {
        } finally {
            handles.values.forEach { if (it is Open) runCatching { it.raf.close() } }
            exit.onExit(0)
        }
    }

    private fun ByteBuffer.bytes(): ByteArray { val n = int; require(n in 0..remaining()); return ByteArray(n).also { get(it) } }
    private fun ByteBuffer.str() = String(bytes())
    private fun node(p: String) = tree().resolve(p) ?: throw St(2, "No such file")
    private fun writable(p: String) = node(p).also { if (!it.writable) throw St(3, "Permission denied") }.file!!
    private class St(val code: Int, m: String) : Exception(m)

    private fun send(type: Int, id: Int, f: DataOutputStream.() -> Unit) {
        val o = ByteArrayOutputStream(); DataOutputStream(o).apply { writeByte(type); writeInt(id); f() }
        val b = o.toByteArray()
        output.write(ByteBuffer.allocate(4).putInt(b.size).array()); output.write(b)
    }
    private fun DataOutputStream.str(s: String) { val b = s.toByteArray(); writeInt(b.size); write(b) }
    private fun status(id: Int, code: Int, msg: String = "") = send(101, id) { writeInt(code); str(msg); str("") }
    private fun DataOutputStream.attrs(f: File?, dir: Boolean) {
        writeInt(1 or 4 or 8); writeLong(if (dir) 0 else f!!.length())
        writeInt(if (dir) 0x41ED else 0x81A4)
        val t = ((f?.lastModified() ?: 0) / 1000).toInt(); writeInt(t); writeInt(t)
    }

    private fun packet(p: ByteBuffer) {
        val type = p.get().toInt()
        if (type == 1) {
            output.write(ByteBuffer.allocate(9).putInt(5).put(2).putInt(3).array())
            return output.flush()
        }
        val id = p.int
        try { handle(type, id, p) }
        catch (e: St) { status(id, e.code, e.message!!) }
        catch (e: java.io.FileNotFoundException) { status(id, 2, "No such file") }
        catch (e: java.io.IOException) { status(id, 4, e.message ?: "Failure") }
        catch (e: IllegalArgumentException) { status(id, 5, "Bad message") }
        catch (e: java.nio.BufferUnderflowException) { status(id, 5, "Bad message") }
    }

    private fun handle(type: Int, id: Int, p: ByteBuffer) {
        when (type) {
            3 -> { // OPEN
                val path = p.str(); val fl = p.int
                val write = fl and (2 or 4 or 8 or 16) != 0
                val f = if (write) writable(path) else node(path).file ?: throw St(3, "Permission denied")
                if (f.isDirectory) throw St(4, "Is a directory")
                if (!f.exists() && fl and 8 == 0) throw St(2, "No such file")
                if (f.exists() && fl and 32 != 0) throw St(4, "File exists")
                val raf = RandomAccessFile(f, if (write) "rw" else "r")
                if (fl and 16 != 0) raf.setLength(0)
                handle(id, Open(raf, f))
            }
            4 -> { (handles.remove(h(p)) as? Open)?.raf?.close(); status(id, 0) }
            5 -> { // READ
                val o = open(p); val off = p.long; val b = ByteArray(p.int.coerceIn(0, 1 shl 18))
                o.raf.seek(off)
                val n = o.raf.read(b)
                if (n <= 0) status(id, 1, "EOF") else send(103, id) { writeInt(n); write(b, 0, n) }
            }
            6 -> { val o = open(p); val off = p.long; val b = p.bytes(); o.raf.seek(off); o.raf.write(b); status(id, 0) }
            7, 17 -> { val n = node(p.str()); if (!n.exists) throw St(2, "No such file"); send(105, id) { attrs(n.file, n.isDir) } }
            8 -> { val o = open(p); send(105, id) { attrs(o.file, false) } }
            9 -> { val f = writable(p.str()); if (!f.exists()) throw St(2, "No such file"); setAttrs(f, null, p); status(id, 0) }
            10 -> { val o = open(p); setAttrs(o.file, o.raf, p); status(id, 0) }
            11 -> { val n = node(p.str()); if (!n.isDir) throw St(2, "No such directory"); handle(id, Dir(tree().children(n))) }
            12 -> {
                val d = handles[h(p)] as? Dir ?: throw St(4, "Bad handle")
                if (d.left.isEmpty()) return status(id, 1, "EOF")
                val part = d.left.take(100); d.left = d.left.drop(100)
                send(104, id) { writeInt(part.size); part.forEach { (n, f) -> val dir = f.isDirectory; str(n); str((if (dir) "d" else "-") + "rw-r--r-- 1 sv sv ${f.length()} Jan 1 00:00 $n"); attrs(f, dir) } }
            }
            13 -> { val f = writable(p.str()); if (f.isDirectory || !f.delete()) throw St(if (f.exists()) 4 else 2, "Cannot delete"); status(id, 0) }
            14 -> { if (!writable(p.str()).mkdir()) throw St(4, "Cannot create"); status(id, 0) }
            15 -> { val f = writable(p.str()); if (!f.isDirectory || !f.delete()) throw St(4, "Directory not empty"); status(id, 0) }
            16 -> {
                val out = ArrayList<String>()
                p.str().split('/').forEach { when (it) { "", "." -> {}; ".." -> out.removeLastOrNull(); else -> out.add(it) } }
                send(104, id) { writeInt(1); str("/" + out.joinToString("/")); str("/"); writeInt(0) }
            }
            18 -> { val a = writable(p.str()); val b = writable(p.str()); if (b.exists() && !b.name.equals(a.name, true)) throw St(4, "File exists"); if (!a.renameTo(b)) throw St(4, "Cannot rename"); status(id, 0) }
            else -> status(id, 8, "Unsupported")
        }
    }

    private fun handle(id: Int, o: Any) { if (handles.size > 200) throw St(4, "Too many handles"); val n = nextHandle++; handles[n] = o; send(102, id) { writeInt(4); writeInt(n) } }
    private fun h(p: ByteBuffer): Int { require(p.int == 4); return p.int }
    private fun open(p: ByteBuffer) = handles[h(p)] as? Open ?: throw St(4, "Bad handle")

    private fun setAttrs(f: File, raf: RandomAccessFile?, p: ByteBuffer) {
        val fl = p.int
        if (fl and 1 != 0) { val s = p.long; if (raf != null) raf.setLength(s) else RandomAccessFile(f, "rw").use { it.setLength(s) } }
        if (fl and 2 != 0) { p.int; p.int }
        if (fl and 4 != 0) p.int
        if (fl and 8 != 0) { p.int; f.setLastModified((p.int.toLong() and 0xFFFFFFFFL) * 1000) }
    }
}
