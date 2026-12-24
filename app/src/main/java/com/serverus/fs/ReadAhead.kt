package com.serverus.fs

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** 다음 조각들을 동시에 미리 읽어 두는 스트림. 지연이 있는 네트워크에서 속도를 채운다. */
class ReadAhead(
    start: Long, private val size: Long, private val chunk: Int, private val depth: Int,
    private val fetch: (ByteArray, Long) -> Int, private val onClose: () -> Unit,
) : InputStream() {
    private val pool: ExecutorService = Executors.newFixedThreadPool(depth) { r -> Thread(r, "readahead").apply { isDaemon = true } }
    private val queue = ArrayDeque<Future<ByteArray>>()
    private var next = start
    private var cur = ByteArray(0)
    private var pos = 0

    private fun fill() {
        while (queue.size < depth && next < size) {
            val at = next
            val len = minOf(chunk.toLong(), size - at).toInt()
            next += len
            queue.add(pool.submit<ByteArray> {
                val b = ByteArray(len)
                val n = fetch(b, at)
                if (n < len) throw IOException("파일이 읽는 도중 짧아졌습니다")
                b
            })
        }
    }

    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos == cur.size) {
            fill()
            val f = queue.removeFirstOrNull() ?: return -1
            cur = try { f.get() } catch (e: ExecutionException) { throw IOException(e.cause?.message, e.cause) }
            pos = 0
        }
        val n = minOf(len, cur.size - pos)
        System.arraycopy(cur, pos, b, off, n)
        pos += n
        return n
    }

    override fun close() { pool.shutdownNow(); onClose() }
}
