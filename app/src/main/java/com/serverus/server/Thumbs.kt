package com.serverus.server

import android.content.Context
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Semaphore

/** 사진·영상 미리보기. 만든 것은 캐시에 두고 재사용한다. */
class Thumbs(ctx: Context) {
    private val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
    private val gate = Semaphore(3)

    fun get(f: File): ByteArray? {
        val key = MessageDigest.getInstance("SHA-1").digest("${f.path}|${f.length()}|${f.lastModified()}".toByteArray()).joinToString("") { "%02x".format(it) }
        val c = File(dir, key)
        if (c.exists()) { c.setLastModified(System.currentTimeMillis()); return c.readBytes().takeIf { it.isNotEmpty() } }
        gate.acquire()
        val data = try {
            val size = Size(320, 320)
            val b = if (HttpServer.mime(f.name).startsWith("video/")) ThumbnailUtils.createVideoThumbnail(f, size, null) else ThumbnailUtils.createImageThumbnail(f, size, null)
            ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        } catch (_: Exception) { ByteArray(0) } finally { gate.release() }
        c.writeBytes(data)   // 못 만든 것도 빈 파일로 기억해 두 번 시도하지 않는다
        return data.takeIf { it.isNotEmpty() }
    }

    /** 200MB 를 넘으면 오래 안 본 것부터 지운다 */
    fun trim() {
        val l = dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var sum = 0L
        l.forEach { sum += it.length(); if (sum > 200_000_000) it.delete() }
    }
}
