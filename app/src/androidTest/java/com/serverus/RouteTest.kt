package com.serverus

import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.serverus.core.Core
import com.serverus.core.Proto
import com.serverus.core.StreamProxy
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 같은 서버를 직접 주소와 Tailscale 주소로 번갈아 읽어 비교한다. 읽기만 한다. -e path <base64> -e hosts a,b */
@RunWith(AndroidJUnit4::class)
class RouteTest {
    private fun ms(t: Long) = (System.nanoTime() - t) / 1_000_000
    private fun log(s: String) { Log.i("SVSPEED", s) }
    @Test fun 경로_비교() {
        val ins = InstrumentationRegistry.getInstrumentation(); val g = InstrumentationRegistry.getArguments(); Assume.assumeNotNull(g.getString("hosts"))
        val path = String(Base64.decode(g.getString("path"), Base64.DEFAULT)); val hosts = g.getString("hosts")!!.split(',')
        val base = Core.conns().first { it.proto == Proto.SMB }; val b = ByteArray(1 shl 18)
        var at = 50_000_000L
        for (round in 1..2) for (h in hosts) runCatching { Core.connect(base.copy(id = "x", host = h)).use { fs ->
            val t = System.nanoTime(); var n = 0L; at += 120_000_000
            fs.read(path, at).use { s -> while (n < 100_000_000 && ms(t) < 10_000) { val k = s.read(b); if (k < 0) break; n += k } }
            log("[$h] 읽기 $round: %.1f MB/s".format(n / 1e3 / ms(t)))
        } }.onFailure { log("[$h] 실패 $it") }
        // 재생은 저장된 접속만 쓰므로 잠깐 만들었다가 지운다
        val tmp = base.copy(id = "route-test", host = hosts.last()); Core.put(tmp)
        try {
            val e = Core.fs(tmp.id).stat(path)!!; val hd = Handler(HandlerThread("mp").apply { start() }.looper)
            val ir = ImageReader.newInstance(2160, 3840, ImageFormat.PRIVATE, 4, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).apply { setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, hd) }
            val p = CountDownLatch(1); var stall = 0L; var stalls = 0; var s0 = 0L; var seek = CountDownLatch(1); var err = ""
            val t = System.nanoTime(); val mp = MediaPlayer()
            mp.setOnPreparedListener { p.countDown() }; mp.setOnSeekCompleteListener { seek.countDown() }; mp.setOnErrorListener { _, w, x -> err = "오류 $w/$x"; p.countDown(); true }
            mp.setOnInfoListener { _, w, _ -> if (w == 701) { s0 = System.nanoTime(); stalls++ } else if (w == 702 && s0 > 0) { stall += ms(s0); s0 = 0 }; true }
            mp.setSurface(ir.surface); mp.setVolume(0f, 0f); mp.setDataSource(ins.targetContext, StreamProxy.uris(tmp.id, listOf(e))[0]); mp.prepareAsync(); p.await(25, TimeUnit.SECONDS); val prep = ms(t)
            if (err.isEmpty()) {
                mp.start(); Thread.sleep(12_000); if (s0 > 0) stall += ms(s0); val pos = mp.currentPosition
                val sk = listOf(60_000L, 180_000L, 100_000L).map { to -> seek = CountDownLatch(1); val q = System.nanoTime(); mp.seekTo(to, MediaPlayer.SEEK_CLOSEST_SYNC); seek.await(10, TimeUnit.SECONDS); val r = ms(q); Thread.sleep(700); r }
                log("[${tmp.host}] 4K: 준비 ${prep}ms, 12초 동안 ${pos}ms 재생, 버퍼링 ${stalls}회 ${stall}ms, 건너뛰기 $sk ms")
            } else log("[${tmp.host}] 4K $err")
            mp.release(); ir.close()
        } finally { Core.remove(tmp); log("임시 접속 지움: ${Core.conns().none { it.id == "route-test" }}") }
    }
}
