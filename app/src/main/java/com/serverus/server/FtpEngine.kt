package com.serverus.server

import org.apache.ftpserver.ConnectionConfigFactory
import org.apache.ftpserver.DataConnectionConfigurationFactory
import org.apache.ftpserver.FtpServer
import org.apache.ftpserver.FtpServerFactory
import org.apache.ftpserver.ftplet.Authentication
import org.apache.ftpserver.ftplet.AuthenticationFailedException
import org.apache.ftpserver.ftplet.Authority
import org.apache.ftpserver.ftplet.AuthorizationRequest
import org.apache.ftpserver.ftplet.DefaultFtplet
import org.apache.ftpserver.ftplet.FileSystemView
import org.apache.ftpserver.ftplet.FtpFile
import org.apache.ftpserver.ftplet.FtpSession
import org.apache.ftpserver.ftplet.FtpletResult
import org.apache.ftpserver.ftplet.User
import org.apache.ftpserver.ftplet.UserManager
import org.apache.ftpserver.listener.ListenerFactory
import org.apache.ftpserver.ssl.SslConfigurationFactory
import org.apache.ftpserver.usermanager.UsernamePasswordAuthentication
import org.apache.ftpserver.usermanager.impl.WriteRequest
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress

/** FTP 와 FTPS(AUTH TLS) 를 같은 포트에서 받는다. TLS 1.3 은 안드로이드의 TLS 엔진과 MINA 가 안 맞아 응답이 멈춰서 1.2 로 고정한다. */
class FtpEngine(private val port: Int, private val name: String, private val password: String, private val keys: Keys, private val tree: () -> ShareTree) {
    private var server: FtpServer? = null
    val running get() = server?.let { !it.isStopped } == true

    fun start() {
        keys.ensure()
        val ssl = SslConfigurationFactory().apply { keystoreFile = keys.file; keystorePassword = keys.pass; keyPassword = keys.pass; keystoreType = "PKCS12"; setSslProtocol("TLSv1.2") }.createSslConfiguration()
        val f = FtpServerFactory()
        f.addListener("default", ListenerFactory().apply {
            port = this@FtpEngine.port
            sslConfiguration = ssl
            idleTimeout = 600
            dataConnectionConfiguration = DataConnectionConfigurationFactory().apply { sslConfiguration = ssl; isActiveEnabled = true; isActiveIpCheck = true }.createDataConnectionConfiguration()
        }.createListener())
        f.userManager = Users()
        f.setFileSystem { View() }
        f.connectionConfig = ConnectionConfigFactory().apply { isAnonymousLoginEnabled = false; maxLogins = 30; maxLoginFailures = 5; loginFailureDelay = 1000 }.createConnectionConfig()
        f.ftplets = mapOf("lan" to object : DefaultFtplet() {
            override fun onConnect(s: FtpSession) = if (ShareTree.allowed(s.clientAddress.address)) FtpletResult.DEFAULT else FtpletResult.DISCONNECT
        })
        server = f.createServer().also { it.start() }
    }

    fun stop() { runCatching { server?.stop() }; server = null }

    private inner class Me : User {
        override fun getName() = this@FtpEngine.name
        override fun getPassword(): String? = null
        override fun getAuthorities(): List<Authority> = emptyList()
        override fun getAuthorities(c: Class<out Authority>): List<Authority> = emptyList()
        override fun authorize(r: AuthorizationRequest): AuthorizationRequest = r.also { if (it is WriteRequest) Unit }
        override fun getMaxIdleTime() = 600
        override fun getEnabled() = true
        override fun getHomeDirectory() = "/"
    }

    private inner class Users : UserManager {
        override fun getUserByName(n: String): User? = if (n == name) Me() else null
        override fun getAllUserNames() = arrayOf(name)
        override fun delete(n: String) = throw UnsupportedOperationException()
        override fun save(u: User) = throw UnsupportedOperationException()
        override fun doesExist(n: String) = n == name
        override fun getAdminName() = name
        override fun isAdmin(n: String) = false
        override fun authenticate(a: Authentication): User {
            if (a is UsernamePasswordAuthentication && ShareTree.samePassword(a.username.orEmpty(), name) && ShareTree.samePassword(a.password.orEmpty(), password)) return Me()
            throw AuthenticationFailedException("로그인 실패")
        }
    }

    private inner class View : FileSystemView {
        private var cwd = "/"
        private fun abs(p: String): String {
            val out = ArrayList<String>()
            for (s in (if (p.startsWith("/")) p else "$cwd/$p").split('/')) when (s) { "", "." -> {}; ".." -> out.removeLastOrNull(); else -> out.add(s) }
            return "/" + out.joinToString("/")
        }
        override fun getHomeDirectory() = getFile("/")
        override fun getWorkingDirectory() = getFile(cwd)
        override fun changeWorkingDirectory(d: String): Boolean { val p = abs(d); if (tree().resolve(p)?.isDir != true) return false; cwd = p; return true }
        override fun getFile(p: String): FtpFile = abs(p).let { Node(it, tree().resolve(it)) }
        override fun isRandomAccessible() = true
        override fun dispose() {}
    }

    private inner class Node(private val path: String, private val n: ShareTree.Node?) : FtpFile {
        private val f: File? get() = n?.file
        override fun getAbsolutePath() = path
        override fun getName() = path.substringAfterLast('/').ifEmpty { "/" }
        override fun isHidden() = false
        override fun isDirectory() = n?.isDir == true
        override fun isFile() = f?.isFile == true
        override fun doesExist() = n?.exists == true
        override fun isReadable() = doesExist()
        override fun isWritable() = n?.writable == true
        override fun isRemovable() = isWritable
        override fun getOwnerName() = "serverus"
        override fun getGroupName() = "serverus"
        override fun getLinkCount() = if (isDirectory) 3 else 1
        override fun getLastModified() = f?.lastModified() ?: 0
        override fun setLastModified(t: Long) = isWritable && f!!.setLastModified(t)
        override fun getSize() = if (isFile) f!!.length() else 0
        override fun getPhysicalFile(): Any? = f
        override fun mkdir() = isWritable && f!!.mkdir()
        override fun delete() = isWritable && f!!.delete()
        override fun move(to: FtpFile) = isWritable && to is Node && to.isWritable && !to.doesExist() && f!!.renameTo(to.f!!)
        override fun listFiles(): List<FtpFile> = tree().children(n!!).map { (name, _) -> (path.trimEnd('/') + "/" + name).let { Node(it, tree().resolve(it)) } }
        override fun createOutputStream(off: Long): java.io.OutputStream {
            if (!isWritable) throw IOException("쓸 수 없는 위치입니다")
            if (off == 0L) return FileOutputStream(f!!)
            return FileOutputStream(f!!, true).also { it.channel.truncate(off) }
        }
        override fun createInputStream(off: Long): java.io.InputStream = FileInputStream(f!!).also { it.channel.position(off) }
    }
}
