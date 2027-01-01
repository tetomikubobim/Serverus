package com.serverus.core

import com.serverus.fs.Entry
import com.serverus.fs.LocalFs
import com.serverus.fs.Paths
import com.serverus.fs.Refused
import com.serverus.fs.Vfs
import java.io.File

/**
 * 다른 서버에 있는 파일의 압축을 풀거나 묶는다. 이 기기에 잠깐 받아서 하고, 결과를 그 서버에 올린다.
 * home 은 임시 폴더다. 작업은 한 번에 하나씩만 하므로 시작할 때 지난번에 남은 것을 비운다.
 */
class FarArchive(private val home: File, private val open: (String?) -> Vfs, private val reset: (String?) -> Unit, private val out: Progress) {
    /** 받거나 푸는 동안에는 이 기기에 들어갈 자리가 있는지 먼저 본다 */
    private inner class Guard : Progress by out {
        var local = true
        override fun total(bytes: Long, files: Int) {
            if (local && bytes > home.usableSpace - SPARE) throw Refused("이 기기에 임시로 둘 공간이 부족합니다")
            out.total(bytes, files)
        }
    }
    private val p = Guard()
    private val engine = CopyEngine(open, reset, p)

    private fun <T> box(f: (File) -> T): T {
        home.deleteRecursively()
        val b = File(home, "${System.nanoTime()}"); if (!b.mkdirs()) throw Refused("이 기기에 임시 폴더를 만들 수 없습니다")
        try { return f(b) } finally { home.deleteRecursively() }
    }
    private fun phase(name: String, local: Boolean) { p.local = local; p.phase(name) }
    private fun <T> again(conn: String, f: (Vfs) -> T): T = try { f(open(conn)) } catch (e: Exception) { if (!com.serverus.fs.isTransient(e)) throw e; reset(conn); f(open(conn)) }

    /** 압축 파일 옆에 새 폴더를 만들어 푼다. 다 올라간 뒤에만 제 이름으로 보인다. */
    fun extract(conn: String, e: Entry, password: String?): String = box { b ->
        val dir = Paths.parent(e.path); val part = ".${e.name.take(60)}.${System.nanoTime()}.svpart"; val far = Paths.join(dir, part)
        again(conn) { it.mkdir(far) }   // 쓸 수 없는 폴더면 받기 전에 알린다
        try {
            phase("받는 중", true); engine.run(conn, listOf(e), null, b.path, Clash.KEEP_BOTH, false)
            val zip = File(b, e.name)
            phase("푸는 중", true); val done = Archive.extract(zip, password, p); val name = done.name
            zip.delete()
            val up = File(b, part); if (!done.renameTo(up)) throw Refused("결과를 저장할 수 없습니다")
            phase("올리는 중", false); engine.run(null, listOf(LocalFs.stat(up.path)!!), conn, dir, Clash.KEEP_BOTH, false)
            val have = again(conn) { it.list(dir) }.mapTo(HashSet()) { it.name.lowercase() }
            val to = Paths.join(dir, Paths.free(name) { it.lowercase() in have })
            open(conn).rename(far, to)
            to
        } catch (x: Throwable) { runCatching { again(conn) { f -> f.stat(far)?.let(f::deleteTree) } }; throw x }
    }

    fun create(conn: String, items: List<Entry>, dir: String, name: String, password: String?) = box { b ->
        val test = Paths.join(dir, ".${System.nanoTime()}.svpart")
        again(conn) { it.mkdir(test); it.deleteDir(test) }
        val from = File(b, "in").apply { mkdir() }; val zip = File(b, name)
        phase("받는 중", true); engine.run(conn, items, null, from.path, Clash.KEEP_BOTH, false)
        phase("묶는 중", true); Archive.create(from.listFiles().orEmpty().sortedBy { it.name }, zip, password, p)
        from.deleteRecursively()
        phase("올리는 중", false); engine.run(null, listOf(LocalFs.stat(zip.path)!!), conn, dir, Clash.KEEP_BOTH, false)
    }

    companion object { private const val SPARE = 200L shl 20 }
}
