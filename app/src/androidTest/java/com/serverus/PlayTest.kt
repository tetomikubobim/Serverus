package com.serverus

import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.serverus.core.Core
import com.serverus.core.StreamProxy
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** MX Player 의 HW 모드가 쓰는 안드로이드 기본 재생기로 실제로 틀어 본다(소리 없음). -e path <base64 경로> */
@RunWith(AndroidJUnit4::class)
class PlayTest {
    private fun ms(t: Long) = (System.nanoTime() - t) / 1_000_000
    @Test fun 재생() {
        val ins = InstrumentationRegistry.getInstrumentation(); val a = InstrumentationRegistry.getArguments().getString("path"); Assume.assumeNotNull(a)
        val path = String(Base64.decode(a, Base64.DEFAULT)); val ctx = ins.targetContext
        val c = Core.conns().first { it.proto == com.serverus.core.Proto.SMB }; val e = Core.fs(c.id).stat(path)!!
        val h = Handler(HandlerThread("mp").apply { start() }.looper)
        for ((name, u) in listOf<Pair<String, () -> Uri>>("http" to { Uri.parse(StreamProxy.url(c.id, e)) }, "파일" to { StreamProxy.uris(c.id, listOf(e))[0] })) {
            var frames = 0
            val ir = ImageReader.newInstance(2160, 3840, ImageFormat.PRIVATE, 4, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE).apply { setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close(); frames++ }, h) }
            val p = CountDownLatch(1); var stall = 0L; var stalls = 0; var s0 = 0L; var err = ""; var seek = CountDownLatch(1)
            val t = System.nanoTime(); val mp = MediaPlayer()
            mp.setOnPreparedListener { p.countDown() }; mp.setOnSeekCompleteListener { seek.countDown() }; mp.setOnErrorListener { _, w, x -> err = "오류 $w/$x"; p.countDown(); true }
            mp.setOnInfoListener { _, w, _ -> if (w == 701) { s0 = System.nanoTime(); stalls++ } else if (w == 702 && s0 > 0) { stall += ms(s0); s0 = 0 }; true }
            mp.setSurface(ir.surface); mp.setVolume(0f, 0f)
            mp.setDataSource(ctx, u()); mp.prepareAsync(); p.await(25, TimeUnit.SECONDS); val prep = ms(t)
            if (err.isEmpty()) {
                mp.start(); Thread.sleep(12_000); if (s0 > 0) stall += ms(s0)
                val pos = mp.currentPosition; val f = frames; val m = mp.metrics
                val sk = listOf(60_000, 180_000, 100_000).map { to -> seek = CountDownLatch(1); val q = System.nanoTime(); mp.seekTo(to.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC); seek.await(10, TimeUnit.SECONDS); val r = ms(q); Thread.sleep(700); r }
                Log.i("SVSPEED", "[$name] 준비 ${prep}ms, 12초 동안 ${pos}ms 재생, 버퍼링 ${stalls}회 ${stall}ms, 표시 $f 장, 버린 프레임 ${m.getInt(MediaPlayer.MetricsConstants.FRAMES_DROPPED)}/${m.getInt(MediaPlayer.MetricsConstants.FRAMES)}, 건너뛰기 $sk ms")
            } else Log.i("SVSPEED", "[$name] $err")
            mp.release(); ir.close(); Thread.sleep(500)
        }
    }

    /** 앱에서 누른 것과 같은 길로 외부 플레이어를 띄우고 잠시 기다린다. -e mx 1 */
    @Test fun 외부_플레이어() {
        val ins = InstrumentationRegistry.getInstrumentation(); val g = InstrumentationRegistry.getArguments(); Assume.assumeTrue(g.getString("mx") == "1")
        val c = Core.conns().first { it.proto == com.serverus.core.Proto.SMB }; val e = Core.fs(c.id).stat(String(Base64.decode(g.getString("path"), Base64.DEFAULT)))!!
        ins.runOnMainSync { com.serverus.ui.Open.open(object : android.content.ContextWrapper(ins.targetContext) {
            override fun startActivity(i: android.content.Intent) = super.startActivity(i.setPackage("com.mxtech.videoplayer.pro"))
        }, c.id, e, listOf(e)) }
        Thread.sleep(16_000)
    }
}
