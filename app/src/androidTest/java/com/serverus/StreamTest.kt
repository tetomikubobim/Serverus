package com.serverus

import android.media.MediaExtractor
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.serverus.core.Core
import com.serverus.core.StreamProxy
import com.serverus.fs.Entry
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

/** 접속하는 기기에서 원격 영상 속도를 잰다. 앱에 저장된 첫 SMB/WebDAV 접속을 쓰고 읽기만 한다. -e path <base64 경로> */
@RunWith(AndroidJUnit4::class)
class StreamTest {
    private fun log(s: String) { Log.i("SVSPEED", s) }
    private fun ms(t: Long) = (System.nanoTime() - t) / 1_000_000

    @Test fun 영상() {
        val a = InstrumentationRegistry.getArguments().getString("path"); Assume.assumeNotNull(a)
        val path = String(Base64.decode(a, Base64.DEFAULT))
        for (c in Core.conns()) runCatching {
            log("== ${c.proto} :${c.port}")
            val e = Core.fs(c.id).stat(path)!!
            val b = ByteArray(1 shl 18)
            repeat(2) {
                val t = System.nanoTime(); var n = 0L
                Core.fs(c.id).read(path, 100_000_000L).use { s -> while (n < 80_000_000) { val k = s.read(b); if (k < 0) break; n += k } }
                log("직접 순차 %.1f MB/s".format(n / 1e3 / ms(t)))
            }
            val u = StreamProxy.url(c.id, e)
            fun range(at: Long, len: Long): Pair<Long, Long> {
                val t = System.nanoTime(); val h = URL(u).openConnection() as HttpURLConnection; h.setRequestProperty("Range", "bytes=$at-"); h.setRequestProperty("Connection", "close")
                val s = h.inputStream; s.read(b); val first = ms(t); var n = 0L; while (n < len) { val k = s.read(b); if (k < 0) break; n += k }
                val all = ms(t); s.close(); h.disconnect(); return first to all
            }
            range(300_000_000, 80_000_000).let { log("중계 순차 %.1f MB/s".format(80_000_000 / 1e3 / it.second)) }
            val f = (1..15).map { range(e.size / 17 * it, 1).first }.sorted()
            log("건너뛰기 첫 응답 중간 ${f[7]}ms 최대 ${f.last()}ms")
            val t = System.nanoTime(); val x = MediaExtractor(); x.setDataSource(u, emptyMap()); val open = ms(t)
            for (i in 0 until x.trackCount) if (x.getTrackFormat(i).getString("mime")!!.let { it.startsWith("video/") || it.startsWith("audio/") }) x.selectTrack(i)
            val bb = ByteBuffer.allocate(16 shl 20); val t2 = System.nanoTime(); var last = 0L; var worst = 0L; var bytes = 0L
            while (ms(t2) < 12_000 && last < 60_000_000) { val q = System.nanoTime(); val n = x.readSampleData(bb, 0); if (n < 0) break; bytes += n; last = maxOf(last, x.sampleTime); x.advance(); worst = maxOf(worst, ms(q)) }
            val w = ms(t2); x.release()
            log("추출기 열기 ${open}ms, 영상 %.1f초 분량을 %.1f초에 (%.1f MB/s), 최대 멈춤 ${worst}ms".format(last / 1e6, w / 1e3, bytes / 1e3 / w))
        }.onFailure { log("실패 $it") }
    }
}
