package com.serverus.core

import android.annotation.SuppressLint
import android.content.Context
import com.serverus.fs.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class Proto(val label: String, val port: Int) { SMB("SMB", 445), WEBDAV("WebDAV", 80), WEBDAVS("WebDAV (HTTPS)", 443), SFTP("SFTP", 22), FTP("FTP", 21), FTPS("FTPS", 21) }

data class Conn(val id: String = UUID.randomUUID().toString(), val name: String, val proto: Proto, val host: String, val port: Int, val user: String, val password: String, val path: String = "/")

/** 화면 프로세스가 함께 쓰는 것들: 저장된 서버, 열린 연결, 즐겨찾기 */
@SuppressLint("StaticFieldLeak")
object Core {
    lateinit var ctx: Context; private set
    private val prefs by lazy { ctx.getSharedPreferences("explorer", Context.MODE_PRIVATE) }
    private val pins by lazy { ctx.getSharedPreferences("pins", Context.MODE_PRIVATE) }
    private val opened = HashMap<String, Vfs>()

    fun init(c: Context) { ctx = c.applicationContext }

    private val pin = CertPin({ pins.getString(it, null) }) { k, v -> pins.edit().putString(k, v).apply() }
    /** 서버를 새로 설치해 인증서가 바뀌었을 때 사용자가 직접 지운다 */
    fun forgetPin(c: Conn) = pins.edit().remove("${c.host}:${c.port}").apply()

    fun conns(): List<Conn> = JSONArray(prefs.getString("conns", "[]")).let { a ->
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Conn(it.getString("id"), it.getString("name"), Proto.valueOf(it.getString("proto")), it.getString("host"), it.getInt("port"), it.getString("user"), it.getString("password"), it.optString("path", "/"))
        }
    }

    private fun save(l: List<Conn>) = prefs.edit().putString("conns", JSONArray(l.map {
        JSONObject().put("id", it.id).put("name", it.name).put("proto", it.proto.name).put("host", it.host).put("port", it.port).put("user", it.user).put("password", it.password).put("path", it.path)
    }).toString()).commit().let { }

    fun put(c: Conn) { save(conns().filter { it.id != c.id } + c); reset(c.id) }
    fun remove(c: Conn) { save(conns().filter { it.id != c.id }); reset(c.id) }
    fun conn(id: String?) = conns().find { it.id == id }

    /** 즐겨찾기: "연결id|경로" */
    fun favorites(): List<Pair<String?, String>> = prefs.getStringSet("favs", emptySet())!!.sorted().map { it.substringBefore('|').ifEmpty { null } to it.substringAfter('|') }
    fun toggleFavorite(conn: String?, path: String) {
        val k = "${conn.orEmpty()}|$path"; val s = prefs.getStringSet("favs", emptySet())!!
        prefs.edit().putStringSet("favs", if (k in s) s - k else s + k).apply()
    }

    fun flag(name: String, def: Boolean) = prefs.getBoolean(name, def)
    fun flag(name: String, def: Boolean, v: Boolean) = prefs.edit().putBoolean(name, v).apply()
    fun num(name: String) = prefs.getInt(name, 0)
    fun num(name: String, v: Int) = prefs.edit().putInt(name, v).apply()

    fun connect(c: Conn): Vfs = when (c.proto) {
        Proto.SMB -> SmbFs(c.host, c.port, c.user, c.password)
        Proto.WEBDAV, Proto.WEBDAVS -> DavFs("http${if (c.proto == Proto.WEBDAVS) "s" else ""}://${if (':' in c.host) "[${c.host}]" else c.host}:${c.port}", c.user, c.password, pin)
        Proto.SFTP -> SftpFs(c.host, c.port, c.user, c.password, pin)
        Proto.FTP, Proto.FTPS -> FtpFs(c.host, c.port, c.user, c.password, c.proto == Proto.FTPS, pin)
    }

    /** 연결은 서버마다 하나를 만들어 같이 쓴다 */
    fun fs(id: String?): Vfs {
        if (id == null) return LocalFs
        synchronized(opened) { opened[id] }?.let { return it }
        val made = connect(conn(id) ?: throw Refused("지워진 서버입니다"))
        synchronized(opened) { opened[id]?.let { made.close(); return it }; opened[id] = made }
        return made
    }

    fun reset(id: String?) { synchronized(opened) { opened.remove(id) }?.let { f -> Thread { runCatching { f.close() } }.start() } }

    /** 읽기처럼 다시 해도 되는 일. 끊긴 연결이면 새로 붙어 한 번 더 한다. */
    fun <T> again(id: String?, f: (Vfs) -> T): T = try { f(fs(id)) } catch (e: Exception) {
        if (id == null || !isTransient(e)) throw e
        reset(id); f(fs(id))
    }

    fun message(e: Throwable): String = when {
        e is java.net.ConnectException || e is java.net.NoRouteToHostException -> "서버에 연결할 수 없습니다. 주소와 포트를 확인하세요."
        e is java.net.SocketTimeoutException || e is java.util.concurrent.TimeoutException -> "서버가 응답하지 않습니다."
        e is java.net.UnknownHostException -> "서버 주소를 찾을 수 없습니다."
        e is net.schmizz.sshj.userauth.UserAuthException || "LOGON_FAILURE" in e.message.orEmpty() -> "아이디나 비밀번호가 틀립니다."
        "ACCESS_DENIED" in e.message.orEmpty() || "Permission denied" in e.message.orEmpty() -> "권한이 없습니다."
        "ENOSPC" in e.message.orEmpty() || "DISK_FULL" in e.message.orEmpty() -> "남은 공간이 없습니다."
        else -> e.message ?: e.javaClass.simpleName
    }
}

/** 휴지통. 같은 디스크 안의 숨은 폴더로 옮기므로 바로 끝난다. */
object Trash {
    private const val DIR = com.serverus.server.ShareTree.TRASH
    data class Item(val name: String, val from: String, val dir: File, val time: Long) { val file get() = File(dir, "item/$name") }

    fun volumes(): List<Pair<String, File>> = Core.ctx.getSystemService(android.os.storage.StorageManager::class.java).storageVolumes
        .filter { it.state == android.os.Environment.MEDIA_MOUNTED }.mapNotNull { v -> v.directory?.let { (if (v.isPrimary) "내장 저장공간" else v.getDescription(Core.ctx) ?: it.name) to it } }

    fun move(path: String, roots: List<File> = volumes().map { it.second }) {
        val root = roots.find { path.startsWith(it.path + "/") } ?: throw Refused("휴지통을 쓸 수 없는 위치입니다")
        val d = File(root, "$DIR/${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(6)}")
        if (!File(d, "item").mkdirs()) throw Refused("휴지통을 만들 수 없습니다")
        File(d, "info").writeText(path)
        if (!File(path).renameTo(File(d, "item/" + Paths.name(path)))) { d.deleteRecursively(); throw Refused("지울 수 없습니다: ${Paths.name(path)}") }
    }

    fun list(): List<Item> = volumes().flatMap { (_, r) -> File(r, DIR).listFiles().orEmpty().toList() }.mapNotNull { d ->
        runCatching { val p = File(d, "info").readText(); Item(Paths.name(p), p, d, d.name.substringBefore('-').toLong()) }.getOrNull()
    }.sortedByDescending { it.time }

    fun restore(i: Item) {
        val dir = File(Paths.parent(i.from)); dir.mkdirs()
        val to = File(dir, Paths.free(i.name) { File(dir, it).exists() })
        if (!i.file.renameTo(to)) throw Refused("되돌릴 수 없습니다: ${i.name}")
        i.dir.deleteRecursively()
    }

    fun purge(i: Item) { if (!i.dir.deleteRecursively()) throw Refused("지울 수 없습니다: ${i.name}") }
}
