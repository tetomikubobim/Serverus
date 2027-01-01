package com.serverus.core

import com.serverus.fs.Entry
import com.serverus.fs.Paths
import com.serverus.fs.Refused
import com.serverus.fs.Vfs
import com.serverus.fs.isTransient
import java.io.IOException
import java.util.concurrent.CancellationException

enum class Clash { SKIP, REPLACE, KEEP_BOTH }

/** 진행 상황을 받는 쪽. cancelled 가 참이 되면 곧 멈춘다. */
interface Progress {
    val cancelled: Boolean
    fun total(bytes: Long, files: Int)
    fun file(name: String)
    fun moved(bytes: Long)
    fun fileDone()
    fun note(msg: String)
    /** 여러 단계로 된 일의 다음 단계. 센 것은 처음부터 다시 센다. */
    fun phase(name: String) {}
}

/**
 * 어디서 어디로든 복사·이동한다 (null 연결 = 이 기기).
 * 임시 파일(.svpart)로 받은 뒤 크기를 확인하고 이름을 바꾸므로, 끊겨도 반쪽 파일이 남지 않고 이어서 할 수 있다.
 */
class CopyEngine(
    private val open: (String?) -> Vfs, private val reset: (String?) -> Unit, private val p: Progress,
    private val waits: List<Long> = listOf(1000, 2000, 5000, 10_000, 20_000, 30_000),
) {
    private class Tree(val e: Entry, val kids: List<Tree>)

    private fun check() { if (p.cancelled) throw CancellationException() }

    private fun <T> retry(a: String?, b: String?, f: () -> T): T {
        var n = 0
        while (true) {
            check()
            try { return f() } catch (e: Exception) {
                if (e is CancellationException) throw e
                if ((a == null && b == null) || !isTransient(e) || n >= waits.size) throw e
                p.note("연결이 끊겨 다시 시도하는 중 (${n + 1})")
                if (a != null) reset(a)
                if (b != null && b != a) reset(b)
                var left = waits[n++]
                while (left > 0) { check(); Thread.sleep(minOf(left, 200)); left -= 200 }
            }
        }
    }

    private fun scan(conn: String?, e: Entry): Tree { check(); return Tree(e, if (e.isDir) retry(conn, null) { open(conn).list(e.path) }.map { scan(conn, it) } else emptyList()) }
    private fun bytes(t: Tree): Long = t.e.size + t.kids.sumOf { bytes(it) }
    private fun files(t: Tree): Int = (if (t.e.isDir) 0 else 1) + t.kids.sumOf { files(it) }

    fun run(src: String?, items: List<Entry>, dst: String?, dir: String, clash: Clash, move: Boolean) {
        for (e in items) if (e.isDir && src == dst && (dir == e.path || dir.startsWith(e.path.trimEnd('/') + "/")))
            throw Refused("'${e.name}' 폴더를 자기 안으로 넣을 수 없습니다")
        if (move && src == dst && items.all { Paths.parent(it.path) == dir }) return
        var rest = items
        if (move && src == dst) rest = quickMove(src, items, dir)
        val trees = rest.map { scan(src, it) }
        p.total(trees.sumOf(::bytes), trees.sumOf(::files))
        val names = names(dst, dir)
        for (t in trees) if (copy(src, t, dst, dir, names, clash) && move) { check(); retry(src, null) { if (open(src).stat(t.e.path) != null) open(src).deleteTree(t.e) } }
    }

    /** 하나씩 지우며 센다. 이미 없는 것은 지운 것으로 친다. gone 은 고른 것 하나가 다 지워질 때마다 부른다. */
    fun delete(conn: String?, items: List<Entry>, gone: (Entry) -> Unit = {}) {
        p.note("파일 세는 중…")
        val whole = retry(conn, null) { open(conn).deletesWhole }
        fun walk(e: Entry): Tree { check(); return Tree(e, if (e.isDir && !e.link && !whole) retry(conn, null) { open(conn).list(e.path) }.map(::walk) else emptyList()) }
        fun count(t: Tree): Int = 1 + t.kids.sumOf(::count)
        val trees = items.filter { !it.isDir || it.link || retry(conn, null) { open(conn).stat(it.path) } != null }.map(::walk)
        p.total(0, trees.sumOf(::count))
        fun rm(t: Tree) {
            t.kids.forEach(::rm)
            check(); p.file(t.e.name)
            retry(conn, null) {
                val f = open(conn)
                try { if (whole) f.deleteTree(t.e) else if (t.e.isDir && !t.e.link) f.deleteDir(t.e.path) else f.deleteFile(t.e.path) }
                catch (x: Exception) { if (isTransient(x) || f.stat(t.e.path) != null) throw x }
            }
            p.fileDone()
        }
        for (t in trees) { rm(t); gone(t.e) }
    }

    /** 같은 디스크면 이름만 바꾸면 된다. 안 된 것만 돌려준다. */
    private fun quickMove(conn: String?, items: List<Entry>, dir: String): List<Entry> {
        val have = names(conn, dir)
        return items.filter { e ->
            check()
            if (e.name.lowercase() in have) return@filter true
            try { open(conn).rename(e.path, Paths.join(dir, e.name)); have[e.name.lowercase()] = e; false }
            catch (x: Exception) { if (isTransient(x)) reset(conn); retry(conn, null) { open(conn).stat(e.path) } != null }
        }
    }

    private fun names(conn: String?, dir: String) = HashMap<String, Entry>().also { m -> retry(conn, null) { open(conn).list(dir) }.forEach { m[it.name.lowercase()] = it } }

    /** 원본을 지워도 될 만큼 전부 옮겨졌으면 true */
    private fun copy(src: String?, t: Tree, dst: String?, dir: String, names: HashMap<String, Entry>, clash: Clash): Boolean {
        check()
        val e = t.e
        val old = names[e.name.lowercase()]
        val itself = old != null && src == dst && old.path == e.path
        var name = e.name
        if (old != null && !(e.isDir && old.isDir && !itself)) {
            if (clash == Clash.SKIP && !itself) { p.moved(bytes(t)); repeat(files(t)) { p.fileDone() }; return false }
            if (clash == Clash.KEEP_BOTH || itself || old.isDir || e.isDir) name = Paths.free(e.name) { it.lowercase() in names }
        }
        val path = Paths.join(dir, name)
        if (e.isDir) {
            val fresh = names[name.lowercase()] == null
            if (fresh) retry(dst, null) { open(dst).mkdir(path) }
            names[name.lowercase()] = e.copy(name = name, path = path)
            val inner = if (fresh) HashMap() else names(dst, path)
            var all = true
            for (k in t.kids) if (!copy(src, k, dst, path, inner, clash)) all = false
            return all
        }
        file(src, e, dst, dir, path, names[name.lowercase()])
        names[name.lowercase()] = e.copy(name = name, path = path)
        return true
    }

    private fun file(src: String?, e: Entry, dst: String?, dir: String, path: String, old: Entry?) {
        p.file(e.name)
        val part = Paths.join(dir, partName(src, e))
        var counted = 0L
        fun count(to: Long) { p.moved(to - counted); counted = to }
        try {
            retry(src, dst) {
                val a = open(src); val b = open(dst)
                val have = if (b.canResume) b.stat(part)?.size ?: 0 else 0
                // 마지막 조각은 덜 써졌을 수 있으니 조금 앞에서 이어 간다
                var pos = if (have in 1..e.size) maxOf(0, have - (1 shl 20)) else 0
                count(pos)
                a.read(e.path, pos).use { i ->
                    b.write(part, pos).use { o ->
                        val buf = ByteArray(1 shl 20)
                        while (true) {
                            check()
                            val n = i.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n); pos += n
                            count(pos)
                        }
                    }
                }
                if (pos < e.size) throw IOException("전송이 중간에 끊겼습니다")
                val got = b.stat(part)?.size
                if (pos != e.size || got != e.size) throw Refused("'${e.name}' 의 크기가 원본과 다릅니다 (복사하는 동안 바뀌었을 수 있습니다)")
            }
        } catch (x: CancellationException) { runCatching { open(dst).deleteFile(part) }; throw x }
        retry(dst, null) {
            val b = open(dst)
            if (b.stat(part) != null) {   // 이름은 바뀌었는데 응답만 못 받은 경우를 건너뛴다
                runCatching { b.setTime(part, e.time) }
                if (old != null && b.stat(path) != null) b.deleteFile(path)
                b.rename(part, path)
            } else if (b.stat(path)?.size != e.size) throw Refused("'${e.name}' 저장을 확인하지 못했습니다")
        }
        p.fileDone()
    }

    companion object {
        /** 원본이 같을 때만 같은 이름이 나와서, 다른 파일을 이어 붙이는 일이 없다 */
        fun partName(conn: String?, e: Entry): String {
            val h = java.security.MessageDigest.getInstance("SHA-1").digest("$conn|${e.path}|${e.size}|${e.time}".toByteArray()).take(6).joinToString("") { "%02x".format(it) }
            return ".${e.name.take(60)}.$h.svpart"
        }
    }
}
