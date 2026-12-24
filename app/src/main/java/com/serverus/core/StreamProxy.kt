package com.serverus.core

import android.net.Uri
import com.serverus.fs.Entry
import com.serverus.fs.Vfs
import com.serverus.server.HttpServer
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 서버에 있는 영상을 내려받지 않고 외부 플레이어로 튼다.
 * 이 기기 안에서만 열리는 주소(127.0.0.1)를 만들어 주고, 플레이어가 원하는 구간만 원격에서 읽어 넘긴다.
 */
object StreamProxy {
    internal class Item(val conn: String?, val e: Entry) {
        /** 한 번에 여러 자리를 못 읽는 서버(FTP)면 null. 연결 실패는 예외로 나가 다음 요청 때 다시 본다. */
        val blocks: BlockStream? by lazy {
            val first = java.util.concurrent.atomic.AtomicReference(Core.again(conn) { it.reader(e.path) } ?: return@lazy null)
            BlockStream(e.size, { first.getAndSet(null) ?: Core.fs(conn).reader(e.path) ?: throw com.serverus.fs.Refused("구간 읽기를 할 수 없습니다") }, { Core.reset(conn) })
        }
    }
    private val items = ConcurrentHashMap<String, Item>()
    private var server: ServerSocket? = null
    private val active = AtomicInteger()
    @Volatile private var last = 0L
    /** 잠깐 멈춤을 눌러 두는 동안에도 살아 있게 10분은 기다린다 */
    val busy get() = active.get() > 0 || System.nanoTime() - last < 600_000_000_000L && last != 0L

    internal fun item(token: String) = items[token]
    internal fun begin() { active.incrementAndGet() }
    internal fun end() { touch(); active.decrementAndGet() }
    internal fun touch() { last = System.nanoTime() }

    private fun add(conn: String?, e: Entry): String {
        // 다른 앱이 주소를 짐작할 수 없게 한다
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        if (items.size > 500) items.clear()
        items[token] = Item(conn, e)
        touch()
        WorkService.start()
        return token
    }

    /** 영상과 자막을 넘길 주소. 서버에 붙으므로 화면 스레드에서 부르지 말 것. 구간 읽기가 안 되는 서버(FTP)만 http 로 준다. */
    fun uris(conn: String?, l: List<Entry>): List<Uri> {
        val t = l.map { add(conn, it) }
        if (items[t[0]]?.blocks == null) return l.map { Uri.parse(url(conn, it)) }
        return l.zip(t) { e, k -> Uri.Builder().scheme("content").authority("com.serverus.stream").appendPath(k).appendPath(e.name).build() }
    }

    @Synchronized
    fun url(conn: String?, e: Entry): String {
        val s = server?.takeIf { !it.isClosed } ?: ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { s ->
            server = s
            Thread({ while (!s.isClosed) { val c = runCatching { s.accept() }.getOrNull() ?: continue; Thread({ active.incrementAndGet(); try { c.use(::serve) } catch (_: Exception) { } finally { last = System.nanoTime(); active.decrementAndGet() } }, "stream").start() } }, "stream-accept").apply { isDaemon = true }.start()
        }
        return "http://127.0.0.1:${s.localPort}/${add(conn, e)}/${HttpServer.enc(e.name)}"
    }

    private fun serve(c: Socket) {
        c.soTimeout = 30_000; c.tcpNoDelay = true
        val r = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        while (true) {
            val first = r.readLine() ?: return
            var range: String? = null
            while (true) { val l = r.readLine() ?: return; if (l.isEmpty()) break; if (l.startsWith("range:", true)) range = l.substringAfter(':') }
            val (method, path) = first.split(' ').let { if (it.size < 2) return else it[0] to it[1] }
            val out = c.getOutputStream()
            val it = items[path.trimStart('/').substringBefore('/')]
            if (it == null || method != "GET" && method != "HEAD") { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
            val size = it.e.size
            val rg = range?.let { h -> HttpServer.parseRange(h, size) }
            if (rg != null && rg.isEmpty()) { out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\n\r\n".toByteArray()); continue }
            var pos = rg?.first ?: 0; val end = (rg?.last ?: (size - 1)) + 1
            out.write(("HTTP/1.1 ${if (rg == null) "200 OK" else "206 Partial Content"}\r\nAccept-Ranges: bytes\r\nContent-Type: ${HttpServer.mime(it.e.name)}\r\nContent-Length: ${end - pos}\r\n" +
                (if (rg != null) "Content-Range: bytes $pos-${end - 1}/$size\r\n" else "") + "\r\n").toByteArray())
            if (method == "HEAD") continue
            if (pos >= end) continue
            val bs = it.blocks
            if (bs != null) {
                bs.cursor(pos).use { cur ->
                    val b = ByteArray(1 shl 16)
                    while (pos < end) {
                        val n = cur.read(b, 0, minOf(b.size.toLong(), end - pos).toInt())
                        if (n < 0) return
                        out.write(b, 0, n); pos += n; last = System.nanoTime()
                    }
                }
                continue
            }
            var tries = 0
            while (pos < end) {
                var s: InputStream? = null; var fs: Vfs? = null
                try {
                    fs = Core.fs(it.conn); s = fs.read(it.e.path, pos)
                    val b = ByteArray(1 shl 18)
                    while (pos < end) {
                        val n = s.read(b, 0, minOf(b.size.toLong(), end - pos).toInt())
                        if (n < 0) throw java.io.IOException("짧은 파일")
                        try { out.write(b, 0, n) } catch (e: Exception) { throw Gone() }
                        pos += n; tries = 0; last = System.nanoTime()
                    }
                } catch (e: Gone) { return }
                catch (e: Exception) {
                    // 재생 중 연결이 끊기면 그 자리부터 다시 이어 준다
                    if (++tries > 8) return
                    Core.reset(it.conn); Thread.sleep(500L * tries)
                } finally { val x = s; Thread { runCatching { x?.close() } }.start() }
            }
        }
    }

    private class Gone : Exception()
}
