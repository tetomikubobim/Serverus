package com.serverus.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.serverus.core.Conn
import com.serverus.core.Core
import com.serverus.fs.Entry
import com.serverus.fs.Paths
import com.serverus.server.ShareTree
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Sort(val label: String) { NAME("이름"), TIME("최신"), SIZE("크기"), TYPE("종류") }
enum class Zoom(val label: String) { BIG("크게"), MID("중간"), SMALL("작게") }

/** 탐색 창 하나의 상태. path 가 null 이면 처음 화면(저장소·즐겨찾기). */
class Pane(private val key: String, private val scope: CoroutineScope) {
    var conn by mutableStateOf<String?>(null); private set
    var path by mutableStateOf<String?>(null); private set
    var trash by mutableStateOf(false); private set
    var all by mutableStateOf<List<Entry>>(emptyList()); private set
    var loading by mutableStateOf(false); private set
    var error by mutableStateOf(""); private set
    var selected by mutableStateOf<Set<String>>(emptySet())
    var query by mutableStateOf<String?>(null)
    /** 하위 폴더까지 찾은 결과. null 이면 지금 폴더에서 거르기만 한다 */
    var deep by mutableStateOf<List<Entry>?>(null); private set
    var sort by mutableStateOf(Sort.entries[Core.num("sort$key").coerceIn(0, 3)]); private set
    var hidden by mutableStateOf(Core.flag("hidden", false)); private set
    var grid by mutableStateOf(Core.flag("grid$key", false)); private set
    // 저장한 적이 없으면(0) 중간
    var zoom by mutableStateOf(Zoom.entries[(Core.num("zoom$key") + 1).coerceIn(0, 2)]); private set
    var tick by mutableIntStateOf(0); private set
    /** 떠났던 폴더로 돌아올 때 스크롤 위치를 되살린다 */
    val scroll = HashMap<String, Pair<Int, Int>>()
    private var job: Job? = null

    val title get() = when { trash -> "휴지통"; path == null -> "저장소"; else -> path!! }
    val atHome get() = path == null && !trash
    val atRoot get() = path == null || path == "/" || (conn == null && com.serverus.core.Trash.volumes().any { it.second.path == path })
    /** 서버의 맨 위 폴더. 여기서 위로 가면 서버를 나간다 */
    val atTop get() = conn != null && path != null && (atRoot || path == connection()?.path?.trimEnd('/')?.ifEmpty { "/" })
    fun connection(): Conn? = Core.conn(conn)

    /** 화면에 나오는 것들 (정렬 전) */
    fun visible(): List<Entry> {
        val q = query?.trim()?.lowercase().orEmpty()
        return deep ?: all.filter { (hidden || !it.name.startsWith(".")) && (q.isEmpty() || q in it.name.lowercase()) }
    }

    fun shown(): List<Entry> {
        val l = visible()
        val by: Comparator<Entry> = when (sort) {
            Sort.NAME -> NATURAL
            Sort.TIME -> compareByDescending<Entry> { it.time }.then(NATURAL)
            Sort.SIZE -> compareByDescending<Entry> { it.size }.then(NATURAL)
            Sort.TYPE -> compareBy<Entry> { it.name.substringAfterLast('.', "").lowercase() }.then(NATURAL)
        }
        return l.sortedWith(compareByDescending<Entry> { it.isDir }.then(by))
    }

    fun home() { job?.cancel(); path = null; conn = null; trash = false; clear(); tick++ }
    fun openTrash() { home(); trash = true }
    fun go(c: String?, p: String) { trash = false; conn = c; path = p; clear(); all = emptyList(); load() }
    private fun clear() { selected = emptySet(); query = null; deep = null; error = ""; loading = false }

    fun up() {
        val p = path
        if (p == null) { if (trash) home(); return }
        if (atRoot || atTop) home() else go(conn, Paths.parent(p))
    }

    /** 뒤로 가기를 여기서 처리했으면 true */
    fun back(): Boolean {
        when { selected.isNotEmpty() -> selected = emptySet(); query != null -> stopSearch(); path != null || trash -> up(); else -> return false }
        return true
    }

    fun refresh() { tick++; if (path != null) load() }

    private fun load() {
        job?.cancel()
        val c = conn; val p = path ?: return
        loading = true
        job = scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Core.again(c) { it.list(p) } } }
            ensureActive()
            r.onSuccess { l -> all = l.filter { it.name != ShareTree.TRASH && !it.name.endsWith(".svpart") }; error = ""; val have = l.mapTo(HashSet()) { it.path }; selected = selected.filterTo(HashSet()) { it in have } }
                .onFailure { all = emptyList(); error = Core.message(it) }
            loading = false
        }
    }

    fun searchDeep() {
        val q = query?.trim()?.lowercase().orEmpty(); val c = conn; val p = path ?: return
        if (q.isEmpty()) return
        job?.cancel(); loading = true; deep = emptyList()
        job = scope.launch {
            val out = ArrayList<Entry>()
            val r = withContext(Dispatchers.IO) { runCatching {
                val todo = ArrayDeque(listOf(p)); var mark = 0L
                while (todo.isNotEmpty() && out.size < 2000) {
                    ensureActive()
                    val dir = todo.removeFirst()
                    val l = runCatching { Core.again(c) { it.list(dir) } }.getOrElse { if (dir == p) throw it else emptyList() }
                    for (e in l) { if (e.name == ShareTree.TRASH || (!hidden && e.name.startsWith("."))) continue; if (e.isDir) todo.add(e.path); if (q in e.name.lowercase()) out.add(e) }
                    if (System.nanoTime() - mark > 300_000_000) { mark = System.nanoTime(); val s = out.toList(); withContext(Dispatchers.Main) { deep = s } }
                }
            } }
            ensureActive()
            deep = out.toList(); loading = false
            r.onFailure { error = Core.message(it) }
        }
    }

    fun stopSearch() { query = null; if (deep != null) { deep = null; refresh() } }
    fun sortBy(s: Sort) { sort = s; Core.num("sort$key", s.ordinal) }
    fun toggleHidden() { hidden = !hidden; Core.flag("hidden", false, hidden) }
    fun showGrid(on: Boolean) { grid = on; Core.flag("grid$key", false, on) }
    fun zoomTo(z: Zoom) { zoom = z; Core.num("zoom$key", z.ordinal - 1) }
    fun toggle(e: Entry) { selected = if (e.path in selected) selected - e.path else selected + e.path }
    fun picked(): List<Entry> = (deep ?: all).filter { it.path in selected }

    companion object {
        /** "2화" 가 "10화" 보다 앞에 오게 숫자는 숫자로 비교한다 */
        val NATURAL = Comparator<Entry> { x, y -> natural(x.name, y.name) }
        private val collator: java.text.Collator = java.text.Collator.getInstance(java.util.Locale.KOREAN)
        fun natural(a: String, b: String): Int {
            var i = 0; var j = 0
            fun run(s: String, k: Int, d: Boolean): Int { var e = k; while (e < s.length && s[e].isDigit() == d) e++; return e }
            while (i < a.length && j < b.length) {
                val d = a[i].isDigit()
                if (d != b[j].isDigit()) return a[i].compareTo(b[j])
                val ie = run(a, i, d); val je = run(b, j, d); val x = a.substring(i, ie); val y = b.substring(j, je)
                val c = if (d) { val m = x.trimStart('0'); val n = y.trimStart('0'); if (m.length != n.length) m.length - n.length else m.compareTo(n) } else synchronized(collator) { collator.compare(x, y) }
                if (c != 0) return c
                i = ie; j = je
            }
            return (a.length - i) - (b.length - j)
        }
    }
}
