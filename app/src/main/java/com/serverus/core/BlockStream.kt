package com.serverus.core

import com.serverus.fs.RandomReader
import com.serverus.fs.isTransient
import java.io.Closeable
import java.io.IOException

/**
 * 원격 영상 하나를 조각으로 나눠 읽고 메모리에 잠시 둔다.
 *
 * 플레이어는 목차, 영상, 소리 위치를 오가며 연결을 수없이 새로 연다. 그때마다 원격 파일을 새로 열고 미리 읽은 것을
 * 버리면 속도가 1/5 로 떨어진다. 그래서 파일은 열어 둔 채로, 읽은 조각을 모든 연결이 같이 쓰고,
 * 플레이어가 지금 기다리는 조각을 미리 읽기보다 항상 먼저 가져온다.
 */
class BlockStream(private val size: Long, private val open: () -> RandomReader, private val reset: () -> Unit, private val retryMs: Long = 500) {
    private class Block { var data: ByteArray? = null; var error: Exception? = null }

    private val lock = Object()
    private val blocks = LinkedHashMap<Long, Block>(256, .75f, true)   // 오래 안 쓴 것이 앞에 온다
    private val cursors = LinkedHashSet<Cursor>()
    private var workers = 0
    private val openLock = Any()
    @Volatile private var reader: RandomReader? = null

    /** 플레이어의 연결 하나 */
    inner class Cursor(private var start: Long) : Closeable {
        internal var pos = start
        private var used = System.nanoTime()
        internal val live get() = System.nanoTime() - used < 5_000_000_000
        internal var want = -1L
        internal val index get() = pos / BLOCK
        /** 조금만 읽고 떠나는 연결이 많으므로, 이어서 읽는 만큼 미리 읽기를 늘린다 */
        internal fun window() = (if (!live) START else minOf(START + (pos - start) * 2, WINDOW, SHARED / cursors.count { it.live }.coerceAtLeast(1))) / BLOCK
        /** 가까운 자리로 옮긴다. 이어 읽던 것으로 치고 미리 읽기 크기를 유지한다. */
        internal fun move(at: Long) = synchronized(lock) { start += at - pos; pos = at }

        fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= size) return -1
            val i = index
            val d = synchronized(lock) {
                try {
                    while (true) {
                        val x = blocks[i]
                        x?.data?.let { return@synchronized it }
                        x?.error?.let { blocks.remove(i); throw IOException(it.message, it) }
                        want = i; hire(); lock.notifyAll(); lock.wait(5_000)
                    }
                    @Suppress("UNREACHABLE_CODE") ByteArray(0)
                } finally { want = -1 }
            }
            val o = (pos - i * BLOCK).toInt(); val n = minOf(len, d.size - o)
            System.arraycopy(d, o, b, off, n)
            synchronized(lock) { pos += n; used = System.nanoTime(); if (index != i) { hire(); lock.notifyAll() } }
            return n
        }

        override fun close() { synchronized(lock) { cursors.remove(this); if (workers == 0 && cursors.isEmpty()) release() } }
    }

    /** 파일처럼 아무 자리나 읽는 창구. 영상과 소리 자리를 오가도 각각 이어 읽기로 본다. */
    inner class Access : Closeable {
        private val cs = ArrayList<Cursor>()

        @Synchronized
        fun read(at: Long, b: ByteArray, len: Int): Int {
            val c = cs.minByOrNull { Math.abs(it.pos - at) }?.takeIf { Math.abs(it.pos - at) <= NEAR } ?: cursor(at)
            cs.remove(c); cs.add(c); if (cs.size > 3) cs.removeAt(0).close()
            c.move(at)
            var n = 0
            while (n < len) { val k = c.read(b, n, len - n); if (k < 0) break; n += k }
            return n
        }

        @Synchronized override fun close() { cs.forEach { it.close() }; cs.clear() }
    }

    fun cursor(at: Long) = Cursor(at).also { synchronized(lock) { cursors.add(it) } }

    private fun hire() { while (workers < WORKERS) { workers++; Thread(::work, "blocks").apply { isDaemon = true }.start() } }

    /** 다음에 가져올 조각: 기다리는 것 먼저, 그다음은 읽는 자리에서 가까운 순서 */
    private fun pick(): Long? {
        cursors.forEach { if (it.want >= 0 && it.want !in blocks.keys) return it.want }
        val end = (size - 1) / BLOCK
        var best: Long? = null; var dist = Long.MAX_VALUE
        for (c in cursors) for (d in 0 until minOf(c.window(), dist)) { val i = c.index + d; if (i > end) break; if (i !in blocks.keys) { best = i; dist = d; break } }
        return best
    }

    private fun work() {
        while (true) {
            val i: Long; val b = Block()
            synchronized(lock) {
                var p = pick()
                val until = System.nanoTime() + IDLE_MS * 1_000_000
                while (p == null) {
                    val left = (until - System.nanoTime()) / 1_000_000
                    if (left <= 0) { if (--workers == 0 && cursors.isEmpty()) release(); return }
                    lock.wait(left); p = pick()
                }
                i = p; blocks[i] = b; evict()
            }
            var d: ByteArray? = null; var err: Exception? = null
            try { d = fetch(i) } catch (e: Exception) { err = e }
            synchronized(lock) {
                b.data = d; b.error = err
                // 아무도 기다리지 않는 실패는 남겨 두지 않는다. 필요해지면 그때 다시 읽는다.
                if (err != null && cursors.none { it.want == i }) blocks.remove(i)
                lock.notifyAll()
            }
        }
    }

    private fun evict() {
        val it = blocks.entries.iterator()
        while (blocks.size > CACHE / BLOCK && it.hasNext()) {
            val (i, b) = it.next()
            if (b.data != null && cursors.none { c -> i >= c.index && i - c.index < c.window() }) it.remove()
        }
    }

    private fun fetch(i: Long): ByteArray {
        val at = i * BLOCK; val b = ByteArray(minOf(BLOCK, size - at).toInt())
        var tries = 0
        while (true) {
            var r: RandomReader? = null
            try {
                r = reader ?: synchronized(openLock) { reader ?: open().also { reader = it } }
                if (r.read(b, at) < b.size) throw IOException("짧은 파일")
                return b
            } catch (e: Exception) {
                // 재생 중 연결이 끊기면 새로 붙어 그 자리부터 이어 준다. 여럿이 한꺼번에 실패해도 한 번만 새로 붙는다.
                synchronized(openLock) { if (reader === r) { reader = null; reset(); r?.let(::shut) } }
                if (!isTransient(e) || ++tries > 8 || synchronized(lock) { cursors.isEmpty() }) throw e
                Thread.sleep(retryMs * tries)
            }
        }
    }

    private fun shut(r: RandomReader) { Thread { runCatching { r.close() } }.start() }
    private fun release() { blocks.clear(); reader?.let(::shut); reader = null }

    companion object {
        const val BLOCK = 256L * 1024
        private const val WORKERS = 8
        private const val NEAR = 8L shl 20
        private const val START = 2L shl 20
        private const val WINDOW = 16L shl 20
        private const val SHARED = 32L shl 20
        private const val CACHE = 48L shl 20
        private const val IDLE_MS = 30_000L
    }
}
