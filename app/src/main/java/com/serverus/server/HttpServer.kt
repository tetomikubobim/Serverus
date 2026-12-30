package com.serverus.server

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** 브라우저 화면 + WebDAV + (선택) DLNA 파일. 파일은 sendfile 로 바로 보낸다. */
class HttpServer(
    private val port: Int, private val user: String, private val password: String, private val tree: () -> ShareTree,
    private val page: () -> ByteArray, private val thumb: (File) -> ByteArray?, private val changed: (File) -> Unit = {},
    var extra: ((Request) -> Boolean)? = null,
) {
    private var server: ServerSocketChannel? = null
    private val pool = ThreadPoolExecutor(0, 64, 30, TimeUnit.SECONDS, SynchronousQueue(), { r -> Thread(r, "http").apply { isDaemon = true } })
    private val open = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<SocketChannel, Boolean>())
    val clients get() = open.mapNotNull { runCatching { (it.remoteAddress as InetSocketAddress).address.hostAddress }.getOrNull() }.distinct()
    val running get() = server?.isOpen == true

    fun start() {
        val s = ServerSocketChannel.open()
        s.socket().reuseAddress = true
        try { s.bind(InetSocketAddress(port), 64) } catch (e: IOException) { s.close(); throw IOException("포트 $port 를 열 수 없습니다: ${e.message}") }
        server = s
        Thread({
            while (s.isOpen) {
                val c = try { s.accept() } catch (e: IOException) { if (!s.isOpen) break; Thread.sleep(200); continue }
                try {
                    if (!ShareTree.allowed(c.socket().inetAddress)) { c.close(); continue }
                    c.socket().tcpNoDelay = true
                    c.socket().keepAlive = true
                    c.socket().soTimeout = 60_000
                    pool.execute { open.add(c); try { serve(c) } catch (_: Exception) { } finally { open.remove(c); runCatching { c.close() } } }
                } catch (e: Exception) { runCatching { c.close() } }
            }
        }, "http-accept").apply { isDaemon = true }.start()
    }

    fun stop() { runCatching { server?.close() }; server = null; open.forEach { runCatching { it.close() } }; pool.shutdownNow() }

    class Fail(val code: Int, msg: String = "") : IOException(msg)

    inner class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: InputStream, private val ch: SocketChannel) {
        val length = headers["content-length"]?.toLongOrNull()
        val host get() = headers["host"] ?: "localhost:$port"
        val localAddress: String get() = ch.socket().localAddress.hostAddress!!
        var keep = !headers["connection"].equals("close", true)

        fun head(code: Int, length: Long, vararg h: Pair<String, String>) {
            val sb = StringBuilder("HTTP/1.1 $code ${REASON[code] ?: "Status"}\r\n")
            if (code != 204 && code != 304) sb.append("Content-Length: $length\r\n")
            h.forEach { (k, v) -> sb.append("$k: ${v.replace(Regex("[\r\n]"), " ")}\r\n") }
            sb.append("Date: ${date(System.currentTimeMillis())}\r\nConnection: ${if (keep) "keep-alive" else "close"}\r\n\r\n")
            all(ByteBuffer.wrap(sb.toString().toByteArray()))
        }

        fun send(code: Int, data: ByteArray = ByteArray(0), type: String = "text/plain; charset=utf-8", vararg h: Pair<String, String>) {
            head(code, data.size.toLong(), "Content-Type" to type, *h)
            if (method != "HEAD") all(ByteBuffer.wrap(data))
        }

        private fun all(b: ByteBuffer) { while (b.hasRemaining()) ch.write(b) }

        fun file(f: File, vararg h: Pair<String, String>) {
            val size = f.length()
            val tag = "\"%x-%x\"".format(size, f.lastModified())
            val base = arrayOf("Accept-Ranges" to "bytes", "ETag" to tag, "Last-Modified" to date(f.lastModified()), "Content-Type" to mime(f.name), *h)
            if (headers["if-none-match"] == tag) return head(304, 0, *base)
            val r = headers["range"]?.takeIf { headers["if-range"].let { i -> i == null || i == tag } }?.let { parseRange(it, size) }
            if (r != null && r.first > r.last) return send(416, h = arrayOf("Content-Range" to "bytes */$size"))
            FileInputStream(f).use { s ->
                val from = r?.first ?: 0
                val end = (r?.last ?: (size - 1)) + 1
                if (r == null) head(200, size, *base) else head(206, end - from, "Content-Range" to "bytes $from-${end - 1}/$size", *base)
                if (method == "HEAD") return
                var pos = from
                while (pos < end) {
                    val n = s.channel.transferTo(pos, minOf(end - pos, 1L shl 23), ch)
                    if (n <= 0) throw IOException("파일이 짧아졌습니다")
                    pos += n
                }
            }
        }
    }

    private fun serve(c: SocketChannel) {
        val input = BufferedInputStream(c.socket().getInputStream(), 1 shl 17)
        while (true) {
            val first = line(input) ?: return
            if (first.isEmpty()) continue
            val p = first.split(' ')
            if (p.size != 3) return
            val h = HashMap<String, String>()
            while (true) {
                val l = line(input) ?: return
                if (l.isEmpty()) break
                if (h.size > 100) return
                h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':', "").trim()
            }
            val raw = p[1].let { if (it.startsWith("http://")) "/" + it.substringAfter("//").substringAfter('/', "") else it }
            val body: InputStream = if (h["transfer-encoding"].equals("chunked", true)) Chunked(input) else Fixed(input, h["content-length"]?.toLongOrNull() ?: 0)
            val q = raw.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate { dec(it.substringBefore('=')) to dec(it.substringAfter('=', "")) }
            val r = Request(p[0], dec(raw.substringBefore('?').replace("+", "%2B")), q, h, body, c)
            if (h["expect"].equals("100-continue", true) && authorized(r)) c.write(ByteBuffer.wrap("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()))
            try {
                if (extra?.invoke(r) != true) {
                    if (!authorized(r)) {
                        if (h["authorization"] != null) Thread.sleep(1000)   // 무작위 대입 늦추기
                        r.keep = r.keep && (r.length ?: 0) < 1 shl 20
                        r.send(401, "로그인이 필요합니다".toByteArray(), h = arrayOf("WWW-Authenticate" to "Basic realm=\"Serverus\", charset=\"UTF-8\""))
                    } else handle(r)
                }
            } catch (e: Fail) {
                r.keep = r.keep && (r.length ?: 0) < 1 shl 20
                r.send(e.code, (e.message.orEmpty()).toByteArray())
            }
            if (!r.keep) return
            val b = ByteArray(1 shl 16); while (body.read(b) >= 0) { /* 안 읽은 본문 버리기 */ }
        }
    }

    private fun authorized(r: Request): Boolean {
        val a = r.headers["authorization"] ?: return false
        if (!a.startsWith("Basic ", true)) return false
        val s = runCatching { String(Base64.getDecoder().decode(a.substring(6).trim())) }.getOrNull() ?: return false
        return ShareTree.samePassword(s, "$user:$password")
    }

    private fun handle(r: Request) {
        val t = tree()
        val n = t.resolve(r.path) ?: throw Fail(404, "없는 경로입니다")
        when (r.method) {
            "OPTIONS" -> r.send(200, h = arrayOf("DAV" to "1, 2", "MS-Author-Via" to "DAV", "Allow" to "OPTIONS, GET, HEAD, PUT, DELETE, MKCOL, MOVE, COPY, PROPFIND, PROPPATCH, LOCK, UNLOCK"))
            "GET", "HEAD" -> get(r, t, n)
            "PROPFIND" -> propfind(r, t, n)
            "PUT" -> put(r, n)
            "DELETE" -> { exists(n); writable(n); if (!n.file!!.deleteRecursively()) throw Fail(500, "지울 수 없습니다"); changed(n.file); r.send(204) }
            "MKCOL" -> { writable(n); if (n.exists) throw Fail(405, "이미 있습니다"); if (!n.file!!.mkdir()) throw Fail(409, "만들 수 없습니다"); r.send(201) }
            "MOVE", "COPY" -> move(r, t, n)
            "PROPPATCH" -> { exists(n); r.body.readBytes(); r.send(207, multi(listOf(prop(r.path, n.file, n.isDir))), XML) }
            "LOCK" -> {
                writable(n)
                val token = r.headers["if"]?.let { Regex("opaquelocktoken:[^>]+").find(it)?.value } ?: "opaquelocktoken:${java.util.UUID.randomUUID()}"
                val made = !n.exists && n.file!!.createNewFile()
                val x = """<?xml version="1.0" encoding="utf-8"?><D:prop xmlns:D="DAV:"><D:lockdiscovery><D:activelock><D:locktype><D:write/></D:locktype><D:lockscope><D:exclusive/></D:lockscope><D:depth>0</D:depth><D:timeout>Second-3600</D:timeout><D:locktoken><D:href>$token</D:href></D:locktoken></D:activelock></D:lockdiscovery></D:prop>"""
                r.send(if (made) 201 else 200, x.toByteArray(), XML, "Lock-Token" to "<$token>")
            }
            "UNLOCK" -> r.send(204)
            else -> throw Fail(405)
        }
    }

    private fun exists(n: ShareTree.Node) { if (!n.exists) throw Fail(404, "없는 경로입니다") }
    private fun writable(n: ShareTree.Node) { if (!n.writable) throw Fail(403, "쓸 수 없는 위치입니다") }

    private fun get(r: Request, t: ShareTree, n: ShareTree.Node) {
        exists(n)
        if (!n.isDir) {
            if ("thumb" in r.query) {
                val b = thumb(n.file!!) ?: throw Fail(404)
                return r.send(200, b, "image/jpeg", "Cache-Control" to "private, max-age=86400")
            }
            // 올려 둔 html 이 이 서버의 권한으로 실행되지 않게 한다
            val name = "filename*=UTF-8''" + enc(n.file!!.name)
            return r.file(n.file, "Content-Disposition" to (if ("download" in r.query) "attachment; " else "inline; ") + name,
                "Content-Security-Policy" to "sandbox", "X-Content-Type-Options" to "nosniff")
        }
        if ("json" in r.query) {
            val a = JSONArray()
            t.children(n).forEach { (name, f) -> val d = f.isDirectory; a.put(JSONObject().put("n", name).put("d", d).put("s", if (d) 0 else f.length()).put("t", f.lastModified())) }
            return r.send(200, JSONObject().put("items", a).put("w", n.share?.readOnly == false).toString().toByteArray(), "application/json", "Cache-Control" to "no-store")
        }
        r.send(200, page(), "text/html; charset=utf-8", "Cache-Control" to "no-cache", "X-Frame-Options" to "DENY")
    }

    private fun put(r: Request, n: ShareTree.Node) {
        writable(n)
        val f = n.file!!
        if (f.isDirectory) throw Fail(405, "같은 이름의 폴더가 있습니다")
        if (f.parentFile?.isDirectory != true) throw Fail(409, "폴더가 없습니다")
        val len = r.length
        if (len != null && len > f.parentFile!!.usableSpace) throw Fail(507, "남은 공간이 없습니다")
        val old = f.exists()
        // 다 받은 다음에 바꿔치기해서, 중간에 끊겨도 원래 파일이 남는다
        val tmp = File(f.parentFile, ".${f.name.take(60)}.${System.nanoTime()}.svpart")
        try {
            FileOutputStream(tmp).use { o ->
                val b = ByteArray(1 shl 18); var got = 0L
                while (true) { val k = r.body.read(b); if (k < 0) break; o.write(b, 0, k); got += k }
                if (len != null && got != len) throw IOException("전송이 끊겼습니다")
            }
            r.headers["x-oc-mtime"]?.toLongOrNull()?.let { tmp.setLastModified(it * 1000) }
            if (!tmp.renameTo(f)) throw Fail(500, "저장할 수 없습니다")
        } finally { tmp.delete() }
        changed(f)
        r.send(if (old) 204 else 201)
    }

    private fun move(r: Request, t: ShareTree, n: ShareTree.Node) {
        exists(n)
        val copy = r.method == "COPY"
        if (!copy) writable(n) else if (n.isRoot || n.isShare) throw Fail(403)
        val d = r.headers["destination"] ?: throw Fail(400)
        val path = dec((if ("://" in d) "/" + d.substringAfter("://").substringAfter('/', "") else d).replace("+", "%2B"))
        val to = t.resolve(path) ?: throw Fail(409, "옮길 곳이 없습니다")
        writable(to)
        val a = n.file!!; val b = to.file!!
        if (b.canonicalPath == a.canonicalPath && b.name == a.name) throw Fail(403, "같은 위치입니다")
        if (b.canonicalFile != a.canonicalFile && b.canonicalFile.startsWith(a.canonicalFile)) throw Fail(403, "폴더를 자기 안으로 옮길 수 없습니다")
        if (b.parentFile?.isDirectory != true) throw Fail(409, "폴더가 없습니다")
        val had = b.exists() && !b.name.equals(a.name, true).and(b.parentFile == a.parentFile)
        if (had) { if (r.headers["overwrite"].equals("F", true)) throw Fail(412, "같은 이름이 이미 있습니다"); b.deleteRecursively() }
        if (copy) { if (!a.copyRecursively(b)) throw Fail(500) }
        else if (!a.renameTo(b)) {
            // 다른 디스크: 복사가 다 끝난 뒤에만 원본을 지운다
            if (!a.copyRecursively(b, false)) throw Fail(500, "옮길 수 없습니다")
            a.deleteRecursively()
        }
        changed(b); if (!copy) changed(a)
        r.send(if (had) 204 else 201)
    }

    private fun propfind(r: Request, t: ShareTree, n: ShareTree.Node) {
        exists(n)
        r.body.readBytes()
        val self = "/" + r.path.trim('/')
        val l = arrayListOf(prop(self, n.file, n.isDir))
        if (n.isDir && r.headers["depth"] != "0") t.children(n).forEach { (name, f) -> l.add(prop(self.trimEnd('/') + "/" + name, f, f.isDirectory)) }
        r.send(207, multi(l), XML)
    }

    private fun multi(l: List<String>) = l.joinToString("", """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""", "</D:multistatus>").toByteArray()

    private fun prop(path: String, f: File?, dir: Boolean): String {
        val href = path.split('/').joinToString("/") { enc(it) }.let { if (dir && !it.endsWith("/")) "$it/" else it }
        val time = f?.lastModified() ?: 0
        val space = if (dir && f != null) "<D:quota-available-bytes>${f.usableSpace}</D:quota-available-bytes><D:quota-used-bytes>${f.totalSpace - f.usableSpace}</D:quota-used-bytes>" else ""
        return "<D:response><D:href>$href</D:href><D:propstat><D:prop><D:displayname>${xml(path.trimEnd('/').substringAfterLast('/'))}</D:displayname>" +
            (if (dir) "<D:resourcetype><D:collection/></D:resourcetype>$space" else "<D:resourcetype/><D:getcontentlength>${f!!.length()}</D:getcontentlength><D:getcontenttype>${mime(f.name)}</D:getcontenttype><D:getetag>\"%x-%x\"</D:getetag>".format(f.length(), time)) +
            "<D:getlastmodified>${date(time)}</D:getlastmodified></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    }

    private class Fixed(val i: InputStream, var left: Long) : InputStream() {
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
        override fun read(b: ByteArray, o: Int, l: Int): Int {
            if (left <= 0) return -1
            val n = i.read(b, o, minOf(l.toLong(), left).toInt())
            if (n < 0) throw IOException("연결이 끊겼습니다")
            left -= n; return n
        }
    }

    private class Chunked(val i: InputStream) : InputStream() {
        var left = 0L; var end = false; var first = true
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255 }
        override fun read(b: ByteArray, o: Int, l: Int): Int {
            if (end) return -1
            if (left == 0L) {
                if (!first) line(i)
                first = false
                left = (line(i) ?: throw IOException()).substringBefore(';').trim().toLong(16)
                if (left == 0L) { end = true; while (!line(i).isNullOrEmpty()) { } ; return -1 }
            }
            val n = i.read(b, o, minOf(l.toLong(), left).toInt())
            if (n < 0) throw IOException("연결이 끊겼습니다")
            left -= n; return n
        }
    }

    companion object {
        const val XML = "application/xml; charset=utf-8"
        private val REASON = mapOf(200 to "OK", 201 to "Created", 204 to "No Content", 206 to "Partial Content", 207 to "Multi-Status", 304 to "Not Modified",
            400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found", 405 to "Method Not Allowed", 409 to "Conflict", 412 to "Precondition Failed", 416 to "Range Not Satisfiable", 500 to "Internal Server Error", 507 to "Insufficient Storage")

        private fun line(i: InputStream): String? {
            val o = ByteArrayOutputStream()
            while (true) {
                val c = i.read()
                if (c < 0) return null
                if (c == 10) return o.toString("UTF-8").trimEnd('\r')
                if (o.size() > 16_384) throw IOException("헤더가 너무 깁니다")
                o.write(c)
            }
        }

        fun date(t: Long): String = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date(t))
        private fun dec(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrElse { throw Fail(400) }
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
        fun xml(s: String) = s.filter { it.code >= 32 }.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

        /** 못 알아들으면 null(전체 전송), 범위 밖이면 빈 범위 */
        fun parseRange(h: String, size: Long): LongRange? {
            val m = Regex("""bytes=(\d*)-(\d*)""").matchEntire(h.trim()) ?: return null
            val (a, b) = m.destructured
            if (a.isEmpty() && b.isEmpty()) return null
            if (a.isEmpty()) return maxOf(0, size - (b.toLongOrNull() ?: return null)) until size
            val from = a.toLongOrNull() ?: return null
            if (from >= size) return 1L..0L
            val to = if (b.isEmpty()) size - 1 else minOf(b.toLongOrNull() ?: return null, size - 1)
            return if (to < from) null else from..to
        }

        private val MIME = mapOf("mkv" to "video/x-matroska", "mp4" to "video/mp4", "m4v" to "video/mp4", "webm" to "video/webm", "avi" to "video/x-msvideo", "mov" to "video/quicktime", "ts" to "video/mp2t", "wmv" to "video/x-ms-wmv",
            "flv" to "video/x-flv", "mpg" to "video/mpeg", "mpeg" to "video/mpeg", "vob" to "video/mpeg", "3gp" to "video/3gpp", "m2ts" to "video/mp2t", "mts" to "video/mp2t", "tp" to "video/mp2t", "ogv" to "video/ogg", "asf" to "video/x-ms-asf", "rmvb" to "video/vnd.rn-realvideo",
            "mp3" to "audio/mpeg", "flac" to "audio/flac", "m4a" to "audio/mp4", "ogg" to "audio/ogg", "opus" to "audio/ogg", "wav" to "audio/wav",
            "aac" to "audio/aac", "mka" to "audio/x-matroska", "m4b" to "audio/mp4", "oga" to "audio/ogg", "amr" to "audio/amr", "wma" to "audio/x-ms-wma",
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp", "heic" to "image/heic", "avif" to "image/avif", "svg" to "image/svg+xml",
            "pdf" to "application/pdf", "txt" to "text/plain; charset=utf-8", "srt" to "text/plain; charset=utf-8", "smi" to "text/plain", "html" to "text/html", "zip" to "application/zip", "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar", "apk" to "application/vnd.android.package-archive")
        fun mime(name: String) = MIME[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"
    }
}
