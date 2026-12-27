package com.serverus.fs

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** 경로는 어디서나 '/' 로 시작하고 '/' 로 나눈다. 뿌리는 "/". */
/** link: 다른 폴더를 가리키는 링크. 지울 때 따라 들어가면 안 된다. */
data class Entry(val name: String, val path: String, val isDir: Boolean, val size: Long = 0, val time: Long = 0, val link: Boolean = false)

interface RandomReader : Closeable {
    /** b 를 채우고 읽은 길이를 돌려준다. 파일 끝이 아니면 b.size 와 같다. */
    fun read(b: ByteArray, at: Long): Int
}

/** 로컬이든 원격이든 같은 방법으로 다룬다. 모든 함수는 막히므로(blocking) 화면 스레드에서 부르지 말 것. */
interface Vfs : Closeable {
    fun list(path: String): List<Entry>
    fun stat(path: String): Entry?
    fun read(path: String, offset: Long = 0): InputStream
    /** 아무 자리나 여러 스레드에서 읽을 수 있게 연다. 못 하는 서버면 null */
    fun reader(path: String): RandomReader? = null
    /** offset 이 0 이면 새로 쓰고, 아니면 그 자리부터 이어 쓴다 */
    fun write(path: String, offset: Long = 0): OutputStream
    fun mkdir(path: String)
    fun deleteFile(path: String)
    /** 빈 폴더만 */
    fun deleteDir(path: String)
    /** 같은 서버 안에서 옮기기. 다른 디스크라 안 되면 IOException */
    fun rename(from: String, to: String)
    fun setTime(path: String, time: Long) {}
    val canResume: Boolean get() = true
    /** 폴더를 요청 한 번으로 통째로 지우는 서버인가 */
    val deletesWhole: Boolean get() = false
    override fun close() {}

    fun deleteTree(e: Entry) {
        if (!e.isDir || e.link) return deleteFile(e.path)
        list(e.path).forEach { deleteTree(it) }
        deleteDir(e.path)
    }
}

object Paths {
    fun join(dir: String, name: String) = if (dir.endsWith("/")) dir + name else "$dir/$name"
    fun parent(p: String) = p.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
    fun name(p: String) = p.trimEnd('/').substringAfterLast('/')

    /** 서버가 보낸 이름에 경로가 섞여 있으면 폴더 밖으로 나갈 수 있으므로 버린다 */
    fun safe(name: String) = name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name

    /** "a.txt" 가 있으면 "a (2).txt" */
    fun free(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var i = 2
        while (true) {
            val n = "${name.substring(0, dot)} ($i)${name.substring(dot)}"
            if (!exists(n)) return n
            i++
        }
    }
}

/** 서버(또는 디스크)가 안 된다고 답한 것. 다시 해도 똑같으므로 재시도하지 않는다. */
class Refused(message: String) : IOException(message)

/** 연결이 끊긴 탓이라 다시 붙으면 될 만한 오류인가 */
fun isTransient(e: Throwable): Boolean = when {
    e is Refused || e is java.io.FileNotFoundException -> false
    e is com.hierynomus.mssmb2.SMBApiException -> e.status in setOf(
        com.hierynomus.mserref.NtStatus.STATUS_USER_SESSION_DELETED, com.hierynomus.mserref.NtStatus.STATUS_NETWORK_NAME_DELETED,
        com.hierynomus.mserref.NtStatus.STATUS_NETWORK_SESSION_EXPIRED, com.hierynomus.mserref.NtStatus.STATUS_FILE_CLOSED)
    e is net.schmizz.sshj.sftp.SFTPException -> e.statusCode in setOf(
        net.schmizz.sshj.sftp.Response.StatusCode.UNKNOWN, net.schmizz.sshj.sftp.Response.StatusCode.NO_CONNECTION, net.schmizz.sshj.sftp.Response.StatusCode.CONNECITON_LOST)
    e.cause != null && e.cause !== e && (e.cause is Refused || e.cause is com.hierynomus.mssmb2.SMBApiException) -> isTransient(e.cause!!)
    e.message.orEmpty().let { "ENOSPC" in it || "EACCES" in it || "EPERM" in it } -> false
    else -> e is IOException || e is com.hierynomus.protocol.commons.buffer.Buffer.BufferException || e is com.hierynomus.smbj.common.SMBRuntimeException || e is IllegalStateException
}
