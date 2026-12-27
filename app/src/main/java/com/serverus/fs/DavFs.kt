package com.serverus.fs

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.xml.parsers.DocumentBuilderFactory

/** base 예: http://192.168.0.10:8080/dav */
class DavFs(base: String, user: String, password: String, pin: CertPin) : Vfs {
    private val root: HttpUrl = base.trimEnd('/').toHttpUrl()
    private val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS).followRedirects(false).apply {
            if (root.isHttps) {
                val tm = pin.trustManager(root.host, root.port)
                sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }.socketFactory, tm)
                hostnameVerifier { _, _ -> true }   // 지문을 확인하므로 이름은 보지 않는다
            }
            if (user.isNotEmpty()) {
                val auth = Credentials.basic(user, password, Charsets.UTF_8)
                addInterceptor { it.proceed(it.request().newBuilder().header("Authorization", auth).build()) }
            }
        }.build()

    override val deletesWhole get() = true
    override val canResume get() = false   // WebDAV 에는 이어 올리기 표준이 없다

    init { list("/") }

    private fun url(path: String, dir: Boolean = false): HttpUrl = root.newBuilder().apply {
        path.split('/').filter { it.isNotEmpty() }.forEach { addPathSegment(it) }
        if (dir) addPathSegment("")
    }.build()

    private fun call(r: Request, vararg ok: Int): Response {
        val res = http.newCall(r).execute()
        if (res.isSuccessful || res.code in ok) return res
        res.close()
        throw Refused(when (res.code) {
            401 -> "아이디나 비밀번호가 틀립니다"; 403 -> "권한이 없습니다"; 404 -> "없는 경로입니다"
            412 -> "같은 이름이 이미 있습니다"; 507 -> "서버에 남은 공간이 없습니다"; else -> "서버 오류 ${res.code}"
        })
    }

    private fun propfind(path: String, depth: Int): List<Entry>? {
        val body = """<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>"""
        val req = Request.Builder().url(url(path, depth == 1)).header("Depth", "$depth").method("PROPFIND", body.toRequestBody("application/xml".toMediaType())).build()
        call(req, 404).use { res ->
            if (res.code == 404) return null
            val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true; isExpandEntityReferences = false }
            val list = f.newDocumentBuilder().parse(res.body!!.byteStream()).getElementsByTagNameNS("DAV:", "response")
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
            val skip = root.pathSegments.count { it.isNotEmpty() }
            return (0 until list.length).mapNotNull { i ->
                val e = list.item(i) as Element
                fun text(n: String) = e.getElementsByTagNameNS("DAV:", n).item(0)?.textContent?.trim()
                val seg = root.resolve(text("href") ?: return@mapNotNull null)?.pathSegments?.filter { it.isNotEmpty() }?.drop(skip) ?: return@mapNotNull null
                if (!seg.all(Paths::safe)) return@mapNotNull null
                val dir = e.getElementsByTagNameNS("DAV:", "collection").length > 0
                Entry(seg.lastOrNull() ?: "", "/" + seg.joinToString("/"), dir, text("getcontentlength")?.toLongOrNull() ?: 0,
                    text("getlastmodified")?.let { runCatching { fmt.parse(it)!!.time }.getOrNull() } ?: 0)
            }
        }
    }

    override fun list(path: String): List<Entry> {
        val me = "/" + path.trim('/')
        return (propfind(path, 1) ?: throw Refused("없는 경로입니다")).filter { it.path != me }
    }

    override fun stat(path: String) = propfind(path, 0)?.firstOrNull()

    override fun read(path: String, offset: Long): InputStream {
        val res = call(Request.Builder().url(url(path)).apply { if (offset > 0) header("Range", "bytes=$offset-") }.build())
        val s = res.body!!.byteStream()
        // Range 를 무시하는 서버면 앞부분을 버린다
        if (offset > 0 && res.code != 206) { var left = offset; while (left > 0) { val n = s.skip(left); if (n <= 0) break; left -= n } }
        return object : FilterInputStream(s) { override fun close() = res.close() }
    }

    override fun reader(path: String): RandomReader? {
        val u = url(path)
        fun get(from: Long, to: Long) = call(Request.Builder().url(u).header("Range", "bytes=$from-$to").build())
        if (get(0, 0).use { it.code } != 206) return null   // Range 를 모르는 서버
        return object : RandomReader {
            override fun read(b: ByteArray, at: Long): Int = get(at, at + b.size - 1).use { r ->
                if (r.code != 206) throw IOException("서버가 구간 읽기를 거절했습니다")
                val s = r.body!!.byteStream(); var n = 0
                while (n < b.size) { val k = s.read(b, n, b.size - n); if (k < 0) break; n += k }
                n
            }
            override fun close() {}
        }
    }

    override fun write(path: String, offset: Long): OutputStream {
        if (offset != 0L) throw IOException("WebDAV 는 이어 올릴 수 없습니다")
        val pipe = PipedInputStream(1 shl 20)
        val out = PipedOutputStream(pipe)
        var error: Throwable? = null
        val t = Thread({
            try {
                call(Request.Builder().url(url(path)).put(object : RequestBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun isOneShot() = true
                    override fun writeTo(sink: BufferedSink) { val b = ByteArray(1 shl 17); while (true) { val n = pipe.read(b); if (n < 0) break; sink.write(b, 0, n) } }
                }).build()).close()
            } catch (e: Throwable) { error = e } finally { runCatching { pipe.close() } }
        }, "dav-put").apply { start() }
        return object : OutputStream() {
            override fun write(b: Int) = guard { out.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) = guard { out.write(b, off, len) }
            private fun guard(f: () -> Unit) = try { f() } catch (e: IOException) { t.join(1000); throw IOException(error?.message ?: e.message, error ?: e) }
            override fun close() { runCatching { out.close() }; t.join(); error?.let { throw IOException(it.message, it) } }
        }
    }

    private fun simple(method: String, path: String, dir: Boolean = false, vararg ok: Int) = call(Request.Builder().url(url(path, dir)).method(method, null).build(), *ok).close()
    override fun mkdir(path: String) = simple("MKCOL", path, true, 405)
    override fun deleteFile(path: String) = simple("DELETE", path)
    override fun deleteDir(path: String) = simple("DELETE", path, true)
    override fun deleteTree(e: Entry) = simple("DELETE", e.path, e.isDir)
    override fun rename(from: String, to: String) =
        call(Request.Builder().url(url(from)).header("Destination", url(to).toString()).header("Overwrite", "F").method("MOVE", null).build()).close()

    override fun close() { http.connectionPool.evictAll() }
}
