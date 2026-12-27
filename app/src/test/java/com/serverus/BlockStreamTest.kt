package com.serverus

import com.serverus.core.BlockStream
import com.serverus.fs.RandomReader
import com.serverus.fs.Refused
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class BlockStreamTest {
    // 테스트마다 새로 만들면 아직 안 끝난 읽기 스레드가 붙잡고 있어 메모리가 모자란다
    private companion object { val data = ByteArray(40_000_123).also { java.util.Random(7).nextBytes(it) } }
    private val fetched = AtomicLong(); private val opens = AtomicInteger(); private val resets = AtomicInteger()
    private fun stream(delay: Long = 0, fail: (Int) -> Exception? = { null }): BlockStream { val calls = AtomicInteger()
        return BlockStream(data.size.toLong(), { opens.incrementAndGet(); object : RandomReader {
            override fun read(b: ByteArray, at: Long): Int { if (delay > 0) Thread.sleep(delay); fail(calls.incrementAndGet())?.let { throw it }; System.arraycopy(data, at.toInt(), b, 0, b.size); fetched.addAndGet(b.size.toLong()); return b.size }
            override fun close() {} } }, { resets.incrementAndGet() }, 5) }
    private fun BlockStream.get(at: Int, len: Int): ByteArray = cursor(at.toLong()).use { c -> val o = ByteArray(len); var n = 0; while (n < len) { val k = c.read(o, n, minOf(65536, len - n)); if (k < 0) break; n += k }; o.copyOf(n) }
    private fun same(at: Int, got: ByteArray) = assertArrayEquals(data.copyOfRange(at, at + got.size), got)

    @Test fun 처음부터_끝까지() { val g = stream().get(0, data.size + 10); assertEquals(data.size, g.size); same(0, g); assertEquals(data.size.toLong(), fetched.get()) }
    @Test fun 여러_연결이_아무_자리나_읽는다() {
        val s = stream(1); val bad = AtomicInteger()
        (1..6).map { k -> thread { val r = java.util.Random(k.toLong()); repeat(25) { val at = r.nextInt(data.size - 1_000_000); val g = s.get(at, r.nextInt(900_000) + 1); if (!g.contentEquals(data.copyOfRange(at, at + g.size))) bad.incrementAndGet() } } }.forEach { it.join(30_000); assertFalse("멈춤", it.isAlive) }
        assertEquals(0, bad.get()); assertEquals("파일은 한 번만 연다", 1, opens.get())
    }
    @Test fun 영상과_소리를_오가도_다시_읽지_않는다() {
        val s = stream(5); val step = 200_000; var at = 0
        while (at + 2_000_000 < data.size) { same(at, s.get(at, step)); same(at + 1_500_000, s.get(at + 1_500_000, 20_000)); at += step }
        assertTrue("받은 양 ${fetched.get()}", fetched.get() <= data.size); assertEquals(1, opens.get())
    }
    @Test fun 파일처럼_읽어도_다시_받지_않는다() {
        val s = stream(3); val b = ByteArray(131072); var at = 0
        s.Access().use { a -> while (at + 12_200_000 < data.size) {
            for (o in listOf(at, at + 1_600_000, at + 12_000_000)) { assertEquals(b.size, a.read(o.toLong(), b, b.size)); assertArrayEquals(data.copyOfRange(o, o + b.size), b) }
            at += b.size }
            assertEquals(123, a.read(data.size - 123L, b, b.size)); assertEquals(0, a.read(data.size.toLong(), b, b.size)) }
        assertTrue("받은 양 ${fetched.get()}", fetched.get() <= data.size * 1.2); assertEquals(1, opens.get())
    }
    @Test fun 끊기면_다시_붙어_이어_준다() {
        val g = stream(1) { if (it in 40..47) java.net.SocketException("reset") else null }.get(0, 30_000_000)
        same(0, g); assertEquals(30_000_000, g.size); assertTrue(resets.get() in 1..8)
    }
    @Test fun 안_되는_파일은_바로_알린다() {
        val t = System.nanoTime(); assertTrue(runCatching { stream { Refused("없음") }.get(0, 10) }.isFailure)
        assertTrue(System.nanoTime() - t < 2_000_000_000)
    }
}
