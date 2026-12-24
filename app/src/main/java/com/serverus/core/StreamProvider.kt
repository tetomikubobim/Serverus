package com.serverus.core

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import com.serverus.server.HttpServer
import java.io.FileNotFoundException

/**
 * 원격 영상을 다른 앱에 진짜 파일처럼 넘긴다.
 * http 주소로 주면 안드로이드 기본 재생기가 영상과 소리 자리를 오갈 때마다 캐시를 비우고 새로 연결해 4K 가 끊긴다.
 */
class StreamProvider : ContentProvider() {
    private fun item(u: Uri) = u.pathSegments.firstOrNull()?.let(StreamProxy::item) ?: throw FileNotFoundException("끝난 주소입니다. Serverus 에서 다시 여세요.")

    override fun openFile(u: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("읽기만 할 수 있습니다")
        val it = item(u)
        val a = try { it.blocks } catch (e: Exception) { throw FileNotFoundException(Core.message(e)) }?.Access() ?: throw FileNotFoundException("구간 읽기를 할 수 없는 서버입니다")
        // 읽기가 네트워크를 기다리므로 파일마다 스레드를 따로 쓴다
        val t = HandlerThread("stream-fd").apply { start() }
        StreamProxy.begin()
        val cb = object : ProxyFileDescriptorCallback() {
            override fun onGetSize() = it.e.size
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                StreamProxy.touch()
                return try { a.read(offset, data, size) } catch (_: Exception) { throw ErrnoException("read", OsConstants.EIO) }
            }
            override fun onRelease() { a.close(); StreamProxy.end(); t.quitSafely() }
        }
        return try { context!!.getSystemService(StorageManager::class.java).openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, cb, Handler(t.looper)) }
        catch (e: Exception) { cb.onRelease(); throw FileNotFoundException(e.message) }
    }

    override fun getType(u: Uri) = HttpServer.mime(item(u).e.name).substringBefore(';')
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor {
        val e = item(u).e
        val cols = (p ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(cols.toTypedArray(), 1).apply { addRow(cols.map { if (it == OpenableColumns.SIZE) e.size else e.name }) }
    }
    override fun onCreate() = true
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
