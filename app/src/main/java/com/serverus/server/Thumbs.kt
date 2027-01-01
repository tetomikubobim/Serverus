package com.serverus.server

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.util.Size
import com.serverus.fs.RandomReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Semaphore

/** 사진·영상·소리(표지) 미리보기. 만든 것은 캐시에 두고 재사용한다. */
class Thumbs(ctx: Context, private val side: Int = 320) {
    private val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
    private val gate = Semaphore(3)

    fun get(f: File): ByteArray? = get("${f.path}|${f.length()}|${f.lastModified()}") {
        val mime = HttpServer.mime(f.name)
        if (mime.startsWith("image/")) ThumbnailUtils.createImageThumbnail(f, Size(side, side), null)
        else MediaMetadataRetriever().use { r -> r.setDataSource(f.path); media(r, mime.startsWith("video/")) { it.setDataSource(f.path) } }
    }

    /** 원격 파일은 전부 받지 않고 필요한 자리만 읽는다. alive 가 false 가 되면 그만둔다. */
    fun get(id: String, video: Boolean, size: Long, alive: () -> Boolean, open: () -> RandomReader?): ByteArray? = get(id) {
        val src = Source(size, alive, open)
        try { MediaMetadataRetriever().use { r -> r.setDataSource(src); media(r, video) { it.setDataSource(src) } } ?: src.failed?.let { throw it } }
        catch (e: Exception) { throw src.failed ?: e } finally { src.close() }
    }

    /** 연결이 끊겼거나 그만둔 것이라 다음에 다시 해 봐야 하는 실패 */
    private class Later(e: Throwable?) : Exception(e)

    private fun get(id: String, make: () -> Bitmap?): ByteArray? {
        val c = File(dir, MessageDigest.getInstance("SHA-1").digest("3${if (side == 320) "" else ".$side"}|$id".toByteArray()).joinToString("") { "%02x".format(it) })
        if (c.exists()) { c.setLastModified(System.currentTimeMillis()); return c.readBytes().takeIf { it.isNotEmpty() } }
        gate.acquire()
        val data = try { make()?.let { b -> ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray() } ?: ByteArray(0) }
            catch (_: Later) { return null } catch (_: Exception) { ByteArray(0) } finally { gate.release() }
        c.writeBytes(data)   // 못 만든 것도 빈 파일로 기억해 두 번 시도하지 않는다
        return data.takeIf { it.isNotEmpty() }
    }

    /** 파일에 든 표지가 먼저고, 영상은 없으면 가운데 장면 */
    private fun media(r: MediaMetadataRetriever, video: Boolean, source: (MediaExtractor) -> Unit): Bitmap? {
        r.embeddedPicture?.let { b -> runCatching { ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(b))) { d, i, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val k = side.toFloat() / maxOf(i.size.width, i.size.height); if (k < 1) d.setTargetSize((i.size.width * k).toInt().coerceAtLeast(1), (i.size.height * k).toInt().coerceAtLeast(1))
        } }.getOrNull()?.let { return it } }
        if (!video) return null
        val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
        return r.getScaledFrameAtTime(ms * 500, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, side, side) ?: r.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, side, side) ?: frame(ms * 500, source)
    }

    /** 기기 사양을 넘는 영상(4K 등)은 위의 방법이 실패하므로, 소프트웨어 디코더로 한 장면만 푼다 */
    private fun frame(at: Long, source: (MediaExtractor) -> Unit): Bitmap? {
        val ex = MediaExtractor(); var codec: MediaCodec? = null
        try {
            source(ex)
            val t = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return null
            val f = ex.getTrackFormat(t); val mime = f.getString(MediaFormat.KEY_MIME)!!
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes }?.name ?: return null
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible); f.removeKey(MediaFormat.KEY_FRAME_RATE)
            ex.selectTrack(t); ex.seekTo(at, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val c = MediaCodec.createByCodecName(name); codec = c
            c.configure(f, null, null, 0); c.start()
            val info = MediaCodec.BufferInfo(); val until = System.nanoTime() + 8_000_000_000; var fed = false
            while (System.nanoTime() < until) {
                // 첫 장면은 앞뒤 없이도 풀리므로 하나만 넣고 끝났다고 알린다
                if (!fed) c.dequeueInputBuffer(20_000).takeIf { it >= 0 }?.let { i ->
                    val n = ex.readSampleData(c.getInputBuffer(i)!!, 0); if (n < 0) return null
                    c.queueInputBuffer(i, 0, n, 0, 0)
                    fed = true; c.dequeueInputBuffer(1_000_000).takeIf { it >= 0 }?.let { c.queueInputBuffer(it, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
                }
                val o = c.dequeueOutputBuffer(info, 20_000)
                if (o >= 0) return if (info.size > 0) c.getOutputImage(o)?.let { shrink(it, if (f.containsKey(MediaFormat.KEY_ROTATION)) f.getInteger(MediaFormat.KEY_ROTATION) else 0) } else null
            }
            return null
        } finally { codec?.let { runCatching { it.stop() }; it.release() }; ex.release() }
    }

    /** 푼 장면(YUV)에서 필요한 점만 골라 작은 그림으로 만든다 */
    private fun shrink(i: Image, turn: Int): Bitmap? {
        if (i.format != ImageFormat.YUV_420_888) return null
        val r = i.cropRect; val k = maxOf(1f, maxOf(r.width(), r.height()) / side.toFloat()); val w = (r.width() / k).toInt().coerceAtLeast(1); val h = (r.height() / k).toInt().coerceAtLeast(1)
        val (py, pu, pv) = i.planes; val px = IntArray(w * h)
        fun v(p: Image.Plane, x: Int, y: Int) = p.buffer.get(y * p.rowStride + x * p.pixelStride).toInt() and 255
        for (y in 0 until h) for (x in 0 until w) {
            val sx = r.left + (x * k).toInt(); val sy = r.top + (y * k).toInt()
            val l = 1.164f * (v(py, sx, sy) - 16); val u = v(pu, sx / 2, sy / 2) - 128; val q = v(pv, sx / 2, sy / 2) - 128
            fun b(c: Float) = c.toInt().coerceIn(0, 255)
            px[y * w + x] = (255 shl 24) or (b(l + 1.793f * q) shl 16) or (b(l - .213f * u - .533f * q) shl 8) or b(l + 2.112f * u)
        }
        val b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        return if (turn == 0) b else Bitmap.createBitmap(b, 0, 0, w, h, Matrix().apply { postRotate(turn.toFloat()) }, true)
    }

    private class Source(private val size: Long, private val alive: () -> Boolean, private val open: () -> RandomReader?) : MediaDataSource() {
        private var r: RandomReader? = null
        private val blocks = LinkedHashMap<Long, ByteArray>(8, .75f, true)
        var failed: Later? = null; private set
        override fun getSize() = size
        @Synchronized override fun readAt(at: Long, b: ByteArray, off: Int, len: Int): Int {
            if (at >= size) return -1
            if (len == 0) return 0
            val i = at / BLOCK
            val d = blocks[i] ?: try {
                if (failed != null || !alive()) throw java.io.IOException("그만둠")
                val x = r ?: (open() ?: throw java.io.IOException("구간 읽기를 할 수 없음")).also { r = it }
                ByteArray(minOf(BLOCK, size - i * BLOCK).toInt()).also { if (x.read(it, i * BLOCK) < it.size) throw java.io.IOException("짧은 파일"); blocks[i] = it; if (blocks.size > 8) blocks.remove(blocks.keys.first()) }
            } catch (e: Exception) { failed = failed ?: Later(e); throw e as? java.io.IOException ?: java.io.IOException(e) }
            val o = (at - i * BLOCK).toInt(); val n = minOf(len, d.size - o)
            System.arraycopy(d, o, b, off, n); return n
        }
        @Synchronized override fun close() { r?.let { runCatching { it.close() } }; r = null }
    }

    /** 200MB 를 넘으면 오래 안 본 것부터 지운다 */
    fun trim() {
        val l = dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var sum = 0L
        l.forEach { sum += it.length(); if (sum > 200_000_000) it.delete() }
    }

    private companion object { const val BLOCK = 256L * 1024 }
}
