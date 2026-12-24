package com.serverus.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.FileProvider
import com.serverus.core.Clash
import com.serverus.core.CopyEngine
import com.serverus.core.Core
import com.serverus.core.Jobs
import com.serverus.core.StreamProxy
import com.serverus.fs.Entry
import com.serverus.server.HttpServer
import java.io.File

/** 파일을 다른 앱으로 연다 */
object Open {
    private val SUBS = setOf("srt", "smi", "ass", "ssa", "vtt", "sub")
    fun mime(name: String) = HttpServer.mime(name).substringBefore(';')
    fun uri(ctx: Context, f: File): Uri = FileProvider.getUriForFile(ctx, "com.serverus.files", f)

    fun open(ctx: Context, conn: String?, e: Entry, siblings: List<Entry>) {
        val m = mime(e.name); val media = m.startsWith("video/") || m.startsWith("audio/")
        when {
            conn == null -> launch(ctx, uri(ctx, File(e.path)), m, subs(e, siblings, media).map { uri(ctx, File(it.path)) })
            media -> Thread {
                val r = runCatching { StreamProxy.uris(conn, listOf(e) + subs(e, siblings, media)) }
                Handler(Looper.getMainLooper()).post { r.onSuccess { launch(ctx, it[0], m, it.drop(1)) }.onFailure { Toast.makeText(ctx, Core.message(it), Toast.LENGTH_LONG).show() } }
            }.start()
            else -> {
                // 사진·문서는 통째로 필요하므로 받아서 연다. 캐시라 공간이 모자라면 시스템이 지운다.
                val dir = File(ctx.cacheDir, "open/" + CopyEngine.partName(conn, e).takeLast(20)).apply { mkdirs() }
                val f = File(dir, e.name)
                if (f.length() == e.size && f.exists()) return launch(ctx, uri(ctx, f), m, emptyList())
                Toast.makeText(ctx, "불러오는 중: ${e.name}", Toast.LENGTH_SHORT).show()
                Jobs.add("열기: ${e.name}") { j ->
                    CopyEngine(Core::fs, Core::reset, j).run(conn, listOf(e), null, dir.path, Clash.REPLACE, false)
                    Handler(Looper.getMainLooper()).post { launch(ctx, uri(ctx, f), m, emptyList()) }
                }
            }
        }
    }

    /** 영상과 이름이 같은 자막 */
    private fun subs(e: Entry, l: List<Entry>, media: Boolean): List<Entry> {
        if (!media) return emptyList()
        val b = e.name.substringBeforeLast('.').lowercase()
        return l.filter { !it.isDir && it.name.substringAfterLast('.', "").lowercase() in SUBS && it.name.lowercase().startsWith(b) }
    }

    private fun launch(ctx: Context, u: Uri, mime: String, subs: List<Uri>) {
        val type = if (mime == "application/octet-stream") "*/*" else mime
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(u, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        if (subs.isNotEmpty()) {
            i.putExtra("subs", subs.toTypedArray()).putExtra("subs.enable", arrayOf(subs[0]))   // MX Player 규약
            subs.filter { it.scheme == "content" }.forEach { s -> for (p in listOf("com.mxtech.videoplayer.pro", "com.mxtech.videoplayer.ad")) runCatching { ctx.grantUriPermission(p, s, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        }
        try { ctx.startActivity(i) } catch (_: ActivityNotFoundException) { Toast.makeText(ctx, "이 파일을 열 수 있는 앱이 없습니다", Toast.LENGTH_LONG).show() }
    }

    fun share(ctx: Context, files: List<Entry>) {
        val us = ArrayList(files.map { uri(ctx, File(it.path)) })
        val i = Intent(Intent.ACTION_SEND_MULTIPLE).setType(files.map { mime(it.name) }.distinct().singleOrNull() ?: "*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, us).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(i, null))
    }
}
