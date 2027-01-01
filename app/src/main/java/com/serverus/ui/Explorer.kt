package com.serverus.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.format.Formatter
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withStarted
import com.serverus.R
import com.serverus.core.*
import com.serverus.fs.Entry
import com.serverus.fs.Paths
import com.serverus.server.HttpServer
import com.serverus.server.Thumbs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Clip(val conn: String?, val items: List<Entry>, val move: Boolean)

/** 지금 떠 있는 대화상자 */
sealed interface Ask {
    data class Paste(val clip: Clip, val pane: Pane, val dir: String, val same: Int) : Ask
    data class Delete(val pane: Pane, val items: List<Entry>) : Ask
    data class Rename(val pane: Pane, val items: List<Entry>) : Ask
    data class NewFolder(val pane: Pane) : Ask
    data class Zip(val pane: Pane, val items: List<Entry>) : Ask
    data class Unzip(val pane: Pane, val items: List<Entry>) : Ask
    data class Info(val pane: Pane, val items: List<Entry>) : Ask
    data class Server(val c: Conn?, val found: Found? = null) : Ask
    data object EmptyTrash : Ask
}


@Composable
fun ExplorerScreen(panes: List<Pane>, dual: Boolean, desk: Desk, onExit: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var focus by desk::focus
    var clip by desk::clip
    var ask by remember { mutableStateOf<Ask?>(null) }
    val conns = panes.map { it.conn }
    val shown = if (dual) desk.order else listOf(focus)
    val two = shown.size == 2
    fun close(i: Int) { desk.close(i); panes[i].home() }
    // 둘 다 처음 화면이면 같은 것이 두 번 나오므로 하나만 남긴다
    val same = two && panes.all { it.atHome }
    LaunchedEffect(same) { if (same) close(focus) }
    val done by Jobs.finished.collectAsState()
    LaunchedEffect(done) { if (done > 0) panes.forEach { it.refresh() } }
    BackHandler {
        val p = panes[focus]
        // 옆에 띄운 서버에서 나가면 저장소를 또 보여 주지 않고 창을 닫는다
        if (two && p.atTop && p.selected.isEmpty() && p.query == null) close(focus) else if (!p.back()) { if (two) close(focus) else onExit() }
    }

    fun start(c: Clip, p: Pane, clash: Clash) { Jobs.copy(c.conn, c.items, p.conn, p.path!!, clash, c.move); clip = null; Toast.makeText(ctx, "작업을 시작했습니다", Toast.LENGTH_SHORT).show() }
    fun paste(c: Clip, p: Pane) {
        val dir = p.path ?: return
        // 붙여 넣기 직전에 대상 폴더를 다시 읽어 겹치는 이름을 센다
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Core.again(p.conn) { it.list(dir) }.mapTo(HashSet()) { it.name.lowercase() } } }
            r.onFailure { Toast.makeText(ctx, Core.message(it), Toast.LENGTH_LONG).show() }.onSuccess { have ->
                val same = c.items.count { it.name.lowercase() in have }
                if (same == 0 || (c.conn == p.conn && c.items.all { Paths.parent(it.path) == dir })) start(c, p, Clash.KEEP_BOTH) else ask = Ask.Paste(c, p, dir, same)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.weight(1f)) {
            shown.forEachIndexed { at, i -> key(i) {
                val p = panes[i]; val o = panes[1 - i]
                if (at > 0) VerticalDivider()
                PaneView(p, Modifier.weight(1f), two, i == focus, { focus = i }, { ask = it }, { clip = it },
                    if (two && o.path != null) { move -> paste(Clip(p.conn, p.picked(), move), o); p.selected = emptySet() } else null,
                    if (two) ({ desk.swap(conns) }) else if (dual) ({ desk.add(conns, false) }) else null) { close(i) }
            } }
        }
        JobBar()
        clip?.let { c ->
            Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text((if (c.move) "이동  " else "복사  ") + Jobs.label(c.items), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton({ clip = null }) { Text("취소") }
                    Button({ paste(c, panes[focus]) }, enabled = panes[focus].path != null) { Text("여기에 붙여넣기") }
                }
            }
        }
    }
    ask?.let { a -> Dialogs(a, { ask = it }, { c, p, cl -> start(c, p, cl) }) }
}

private data class JobRow(val job: Job, val text: String, val part: Float?)

/** 지금 하는 작업이 어디까지 갔는지. 작업 탭에 가지 않아도 보이게 파일 화면 아래에 둔다. */
@Composable
private fun JobBar() {
    val rows by produceState(emptyList<JobRow>()) { while (true) {
        value = Jobs.list.filter { it.state == Job.State.RUN }.map { JobRow(it, it.note.ifEmpty { it.count }.ifEmpty { "준비 중…" }, it.part) }
        kotlinx.coroutines.delay(300)
    } }
    rows.forEach { r ->
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest) { Column {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(r.job.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(r.text, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.primary)
                TextButton({ r.job.cancelled = true }) { Text("취소") }
            }
            if (r.part != null) LinearProgressIndicator({ r.part }, Modifier.fillMaxWidth(), drawStopIndicator = {}) else LinearProgressIndicator(Modifier.fillMaxWidth())
        } }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PaneView(p: Pane, mod: Modifier, two: Boolean, active: Boolean, onFocus: () -> Unit, ask: (Ask) -> Unit, onClip: (Clip) -> Unit, toOther: ((Boolean) -> Unit)?, onSide: (() -> Unit)?, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var sorting by remember { mutableStateOf(false) }
    val vis = remember(p.all, p.deep, p.hidden, p.query) { p.visible() }
    val every = vis.isNotEmpty() && vis.all { it.path in p.selected }
    fun pickAll() { onFocus(); p.selected = if (every) emptySet() else vis.mapTo(HashSet()) { it.path } }
    // 이 기기는 파랑, 서버는 초록
    val color = if (p.conn != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
    Column(mod.fillMaxHeight().clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) { onFocus() }) {
        // 두 창일 때 지금 쓰는 창을 알리는 줄
        if (two) Box(Modifier.fillMaxWidth().height(3.dp).background(if (active) color else Color.Transparent))
        Row(Modifier.fillMaxWidth().background(if (active) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainer).heightIn(min = 52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (p.query != null) {
                IconButton({ p.stopSearch() }) { Icon(Icons.Default.Close, "검색 닫기") }
                OutlinedTextField(p.query!!, { p.query = it }, Modifier.weight(1f).padding(vertical = 4.dp), placeholder = { Text("찾을 이름") }, singleLine = true)
                TextButton({ onFocus(); p.searchDeep() }) { Text("하위 폴더까지") }
            } else {
                if (p.atHome) Spacer(Modifier.width(8.dp)) else {
                    IconButton({ onFocus(); p.home() }) { Icon(Icons.Default.Home, "처음 화면") }
                    IconButton({ onFocus(); if (two && p.atTop) onClose() else p.up() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "위 폴더") }
                }
                if (p.path != null) Icon(painterResource(if (p.conn == null) R.drawable.ic_disk else R.drawable.ic_cloud), if (p.conn == null) "이 기기" else "서버", Modifier.padding(start = 4.dp, end = 2.dp).size(20.dp), tint = color)
                Crumbs(p, Modifier.weight(1f), onFocus)
                if (p.path != null) {
                    IconButton({ onFocus(); p.query = "" }) { Icon(Icons.Default.Search, "검색") }
                    Box {
                        IconButton({ onFocus(); sorting = true }) { Icon(painterResource(R.drawable.ic_sort), "정렬과 보기") }
                        DropdownMenu(sorting, { sorting = false }) { Column(Modifier.padding(16.dp, 4.dp)) {
                            Picks("정렬", Sort.entries.map { it.label }, p.sort.ordinal) { p.sortBy(Sort.entries[it]) }
                            Picks("보기", listOf("목록", "격자"), if (p.grid) 1 else 0) { p.showGrid(it == 1) }
                            Picks("보기 크기", Zoom.entries.map { it.label }, p.zoom.ordinal) { p.zoomTo(Zoom.entries[it]) }
                        } }
                    }
                    Box {
                        IconButton({ onFocus(); menu = true }) { Icon(Icons.Default.MoreVert, "메뉴") }
                        DropdownMenu(menu, { menu = false }) {
                            @Composable fun item(t: String, f: () -> Unit) = DropdownMenuItem({ Text(t) }, { menu = false; f() })
                            if (vis.isNotEmpty()) item(if (every) "선택 해제" else "모두 선택") { pickAll() }
                            item("새 폴더") { ask(Ask.NewFolder(p)) }
                            item("새로 고침") { p.refresh() }
                            item(if (p.hidden) "숨김 파일 감추기" else "숨김 파일 보기") { p.toggleHidden() }
                            item(if ((p.conn to p.path!!) in Core.favorites()) "즐겨찾기 빼기" else "즐겨찾기 추가") { Core.toggleFavorite(p.conn, p.path!!) }
                            if (onSide != null) item(if (two) "좌우 바꾸기" else "옆에 창 열기", onSide)
                            if (p.conn == null) item("휴지통") { p.openTrash() }
                        }
                    }
                }
                if (two) IconButton(onClose) { Icon(Icons.Default.Close, "창 닫기") }
            }
        }
        if (p.loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.height(4.dp))
        if (p.error.isNotEmpty()) Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(p.error, color = MaterialTheme.colorScheme.error)
            Button({ p.refresh() }) { Text("다시 시도") }
        }
        Box(Modifier.weight(1f)) {
            when {
                p.trash -> TrashList(p, ask)
                p.path == null -> Places(p, ask, onFocus)
                else -> Files(p, onFocus) { e ->
                    onFocus()
                    when {
                        p.selected.isNotEmpty() -> p.toggle(e)
                        e.isDir -> p.go(p.conn, e.path)
                        Archive.isArchive(e.name) -> ask(Ask.Unzip(p, listOf(e)))
                        ViewerActivity.show(ctx, p.conn, p.shown(), e, p.all) -> {}
                        else -> Open.open(ctx, p.conn, e, p.all, OpenWith.of(e) == OpenWith.ASK)
                    }
                }
            }
        }
        if (p.selected.isNotEmpty()) {
            val l = p.picked()
            var more by remember { mutableStateOf(false) }
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    fun clip(move: Boolean) { onClip(Clip(p.conn, l, move)); p.selected = emptySet() }
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text("${l.size}개", color = color)
                        @Composable fun act(t: String, f: () -> Unit) = TextButton({ onFocus(); f() }) { Text(t) }
                        act(if (every) "선택 해제" else "모두") { pickAll() }
                        if (toOther != null) { act("옆으로 복사") { toOther(false) }; act("옆으로 이동") { toOther(true) } }
                        else { act("복사") { clip(false) }; act("이동") { clip(true) } }
                        act("삭제") { ask(Ask.Delete(p, l)) }
                    }
                    Box {
                        IconButton({ onFocus(); more = true }) { Icon(Icons.Default.MoreVert, "더 보기") }
                        DropdownMenu(more, { more = false }) {
                            @Composable fun item(t: String, f: () -> Unit) = DropdownMenuItem({ Text(t) }, { more = false; f() })
                            if (toOther != null) { item("복사") { clip(false) }; item("이동") { clip(true) } }
                            if (p.deep == null || l.size == 1) item("이름 변경") { ask(Ask.Rename(p, l)) }
                            if (l.isNotEmpty() && l.all { !it.isDir && Archive.isArchive(it.name) }) item("압축 풀기") { ask(Ask.Unzip(p, l)) }
                            item("압축") { ask(Ask.Zip(p, l)) }
                            if (p.conn == null && l.none { it.isDir }) item("공유") { Open.share(ctx, l) }
                            l.singleOrNull()?.takeIf { !it.isDir }?.let { e -> item("다른 앱으로 열기") { Open.open(ctx, p.conn, e, p.all, true) } }
                            item("정보") { ask(Ask.Info(p, l)) }
                        }
                    }
                }
            }
        }
    }
}

/** 정렬 창의 한 줄. 누르면 바로 바뀌고 창은 그대로 있어 견주어 볼 수 있다. */
@Composable
private fun Picks(title: String, names: List<String>, now: Int, pick: (Int) -> Unit) {
    Text(title, Modifier.padding(top = 4.dp), MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { names.forEachIndexed { i, n -> FilterChip(i == now, { pick(i) }, { Text(n) }) } }
}

@Composable
private fun Crumbs(p: Pane, mod: Modifier, onFocus: () -> Unit) {
    val s = rememberScrollState()
    LaunchedEffect(p.path, s.maxValue) { s.scrollTo(s.maxValue) }
    Row(mod.horizontalScroll(s), verticalAlignment = Alignment.CenterVertically) {
        val path = p.path
        if (path == null) { Text(p.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(8.dp)); return@Row }
        val vol = if (p.conn == null) Trash.volumes().find { path == it.second.path || path.startsWith(it.second.path + "/") } else null
        val base = vol?.second?.path ?: ""
        val name = vol?.first ?: p.connection()?.name ?: "/"
        val parts = path.removePrefix(base).split('/').filter { it.isNotEmpty() }
        @Composable fun crumb(t: String, to: String, last: Boolean) = Text(t, Modifier.clip(RoundedCornerShape(6.dp)).clickable { onFocus(); p.go(p.conn, to) }.padding(horizontal = 6.dp, vertical = 8.dp), maxLines = 1,
            color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
        crumb(name, base.ifEmpty { "/" }, parts.isEmpty())
        parts.forEachIndexed { i, t -> Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant); crumb(t, base + "/" + parts.take(i + 1).joinToString("/"), i == parts.lastIndex) }
    }
}

@Composable
private fun Places(p: Pane, ask: (Ask) -> Unit, onFocus: () -> Unit) {
    val ctx = LocalContext.current
    var ver by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(2000); ver++ } }   // 외장하드를 꽂으면 바로 보이게
    val vols = remember(ver, p.tick) { Trash.volumes() }
    val conns = remember(ver, p.tick) { Core.conns() }
    val favs = remember(ver, p.tick) { Core.favorites() }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        fun head(t: String) = item(t) { Text(t, Modifier.padding(16.dp, 14.dp, 16.dp, 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
        items(vols, { "v" + it.second.path }) { (n, f) ->
            val total = f.totalSpace; val free = f.usableSpace
            Place(R.drawable.ic_disk, n, "${Formatter.formatFileSize(ctx, total)} 중 ${Formatter.formatFileSize(ctx, free)} 남음", if (total > 0) 1f - free.toFloat() / total else null) { onFocus(); p.go(null, f.path) }
        }
        item("trash") { Place(R.drawable.ic_trash, "휴지통", "") { onFocus(); p.openTrash() } }
        if (favs.isNotEmpty()) head("즐겨찾기")
        items(favs, { "f${it.first}|${it.second}" }) { (c, path) -> Place(R.drawable.ic_folder, Paths.name(path).ifEmpty { "/" }, (conns.find { it.id == c }?.name?.plus("  ") ?: "") + path, onRemove = { Core.toggleFavorite(c, path); ver++ }) { onFocus(); p.go(c, path) } }
    }
}

/** 연결 탭. 누른 서버는 파일 탭에서 열린다. */
@Composable
fun ServersScreen(onOpen: (Conn) -> Unit) {
    val ctx = LocalContext.current
    var ask by remember { mutableStateOf<Ask?>(null) }
    val conns = remember(ask) { Core.conns() }
    val found by remember { discover(ctx) }.collectAsState(emptyList())
    val fresh = found.filter { f -> conns.none { it.host == f.host && it.port == f.port } }
    Page { side -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(side - 16.dp, 12.dp)) {
        item("title") { Box(Modifier.padding(horizontal = 16.dp)) { Title("연결") } }
        items(conns, { "c" + it.id }) { c -> Place(R.drawable.ic_cloud, c.name, "${c.proto.label} · ${c.host}:${c.port}", onEdit = { ask = Ask.Server(c) }) { onOpen(c) } }
        item("add") { TextButton({ ask = Ask.Server(null) }, Modifier.padding(horizontal = 8.dp)) { Icon(Icons.Default.Add, null); Spacer(Modifier.width(8.dp)); Text("서버 추가") } }
        if (fresh.isNotEmpty()) item("found") { Text("같은 네트워크", Modifier.padding(16.dp, 14.dp, 16.dp, 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
        items(fresh, { "d${it.name}${it.proto}${it.host}" }) { f -> Place(R.drawable.ic_cloud, f.name, "${f.proto.label} · ${f.host}:${f.port}") { ask = Ask.Server(null, f) } }
    } }
    ask?.let { a -> Dialogs(a, { ask = it }, { _, _, _ -> }) }
}

@Composable
private fun Place(icon: Int, name: String, note: String, used: Float? = null, onEdit: (() -> Unit)? = null, onRemove: (() -> Unit)? = null, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 60.dp).padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(icon), null, Modifier.size(30.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (used != null) LinearProgressIndicator({ used }, Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(top = 6.dp), drawStopIndicator = {})
        }
        if (onEdit != null) IconButton(onEdit) { Icon(Icons.Default.Edit, "$name 수정") }
        if (onRemove != null) IconButton(onRemove) { Icon(Icons.Default.Close, "$name 즐겨찾기 빼기") }
    }

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Files(p: Pane, onFocus: () -> Unit, onOpen: (Entry) -> Unit) {
    val ctx = LocalContext.current
    val l = remember(p.all, p.deep, p.sort, p.hidden, p.query) { p.shown() }
    val fmt = remember { SimpleDateFormat("yy-MM-dd HH:mm", Locale.KOREA) }
    val key = "${p.conn}|${p.path}"
    if (l.isEmpty() && !p.loading && p.error.isEmpty()) return Box(Modifier.fillMaxSize(), Alignment.Center) { Text(if (p.query.isNullOrEmpty()) "빈 폴더" else "찾는 파일 없음", color = MaterialTheme.colorScheme.onSurfaceVariant) }
    val grid = p.grid; val zoom = p.zoom; val big = zoom == Zoom.BIG; val tiny = zoom == Zoom.SMALL
    val art = remember(p.all) { Media.cover(p.all) }
    // 폴더에서 마지막에 듣던 파일
    val heard = remember(p.all, Last.tick) { p.path?.let { Last.get(p.conn, it) }?.let { h -> p.all.firstOrNull { it.path == h } }?.takeIf { p.all.count(ViewerActivity::isAudio) > 1 && OpenWith.of(it) == OpenWith.INSIDE } }
    val state = key(key, grid) { rememberLazyGridState(p.scroll[key]?.first ?: 0, p.scroll[key]?.second ?: 0) }
    DisposableEffect(key, grid) { onDispose { p.scroll[key] = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset } }
    Column(Modifier.fillMaxSize()) {
        if (heard != null && p.query == null && p.selected.isEmpty() && Play.kept?.let { it.conn == p.conn && it.entry?.path == heard.path } != true)
            Row(Modifier.fillMaxWidth().clickable { onOpen(heard) }.background(MaterialTheme.colorScheme.secondaryContainer).padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.PlayArrow, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
                val from = Resume.get(p.conn, heard.path)
                Text("이어듣기  " + heard.name.substringBeforeLast('.') + if (from > 0) "  ·  ${Play.clock(from)}" else "", Modifier.padding(start = 12.dp), MaterialTheme.colorScheme.onSecondaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        Box(Modifier.weight(1f)) {
            LazyVerticalGrid(if (grid) GridCells.Adaptive(if (big) 168.dp else if (tiny) 92.dp else 128.dp) else GridCells.Fixed(1), Modifier.fillMaxSize(), state, contentPadding = PaddingValues(if (grid) 8.dp else 0.dp)) {
                items(l, { it.path }) { e ->
                    val sel = e.path in p.selected
                    val m = Modifier.combinedClickable(onLongClick = { onFocus(); p.toggle(e) }) { onOpen(e) }
                    val note = if (e.isDir) (if (e.time > 0) fmt.format(Date(e.time)) else "") else Formatter.formatFileSize(ctx, e.size) + if (e.time > 0) "  ·  " + fmt.format(Date(e.time)) else ""
                    if (grid) Column(Modifier.padding(4.dp).clip(RoundedCornerShape(10.dp)).then(if (sel) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp)) else Modifier).background(MaterialTheme.colorScheme.surfaceContainerHighest).then(m)) {
                        Thumb(p.conn, e, Modifier.fillMaxWidth().height(if (big) 150.dp else if (tiny) 68.dp else 96.dp), if (big) 72 else if (tiny) 36 else 48, art, big)
                        Text(e.name, Modifier.padding(if (tiny) 6.dp else 8.dp, if (tiny) 4.dp else 6.dp).heightIn(min = if (tiny) 32.dp else 40.dp), maxLines = 2, overflow = TextOverflow.Ellipsis, style = if (tiny) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium)
                    } else Row(m.fillMaxWidth().background(if (sel) MaterialTheme.colorScheme.primaryContainer else Color.Transparent).padding(12.dp, if (big) 9.dp else if (tiny) 4.dp else 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(if (big) 76.dp else if (tiny) 30.dp else 44.dp).clip(RoundedCornerShape(6.dp)).clickable { onFocus(); p.toggle(e) }, Alignment.Center) { if (sel) Icon(Icons.Default.Check, "선택됨") else Thumb(p.conn, e, Modifier.fillMaxSize(), if (big) 48 else if (tiny) 22 else 28, art, big) }
                        val sub = if (p.deep != null) Paths.parent(e.path) else note
                        // 작게 볼 때는 한 줄에 다 넣는다
                        if (tiny) {
                            Text(e.name, Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            Text(sub, Modifier.widthIn(max = 220.dp).padding(end = 12.dp), MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        } else Column(Modifier.padding(start = 14.dp)) {
                            Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = if (big) MaterialTheme.typography.titleMedium else LocalTextStyle.current)
                            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Scrollbar(state)
        }
    }
}

private val memory = object : LruCache<String, Bitmap>(48 shl 20) { override fun sizeOf(k: String, v: Bitmap) = v.byteCount }
private val gate = Semaphore(4)
private val far = Semaphore(2)
private val thumbs by lazy { Thumbs(Core.ctx) }
private val larger by lazy { Thumbs(Core.ctx, 640) }   // 크게 볼 때

/** 받은 그림을 목록에 맞게 줄인다 */
private fun small(d: ByteArray, min: Int = 240): Bitmap? {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(d, 0, d.size, o)
    var s = 1; while (minOf(o.outWidth, o.outHeight) / (s * 2) >= min) s *= 2
    return BitmapFactory.decodeByteArray(d, 0, d.size, BitmapFactory.Options().apply { inSampleSize = s })
}
/** 폴더의 표지 그림. 파일마다 다시 읽지 않게 기억한다. */
private fun small(conn: String?, c: Entry): Bitmap? { val k = "$conn|${c.path}|${c.time}"; return memory.get(k) ?: (if (conn == null) thumbs.get(File(c.path)) else Core.again(conn) { x -> x.read(c.path).use { it.readBytes() } })?.let(::small)?.also { memory.put(k, it) } }

@Composable
private fun Thumb(conn: String?, e: Entry, mod: Modifier, icon: Int, art: Entry? = null, big: Boolean = false) {
    val mime = if (e.isDir) "" else HttpServer.mime(e.name)
    val key = "$conn|${e.path}|${e.time}"; val kept = if (big) "$key|big" else key; val min = if (big) 400 else 240; val maker = if (big) larger else thumbs
    val media = mime.startsWith("video/") || mime.startsWith("audio/")
    val can = media || mime.startsWith("image/") && !mime.contains("svg")
    val life = LocalLifecycleOwner.current.lifecycle
    // 표지가 없는 소리는 같은 폴더의 그림을 보여 준다
    val cover = art?.takeIf { mime.startsWith("audio/") && Paths.parent(it.path) == Paths.parent(e.path) }
    val bmp by produceState(memory.get(kept) ?: memory.get(key), kept, cover) {
        memory.get(kept)?.let { value = it; return@produceState }
        if (!can) return@produceState
        // 서버의 영상과 소리는 몇 개씩만, 이 화면이 보일 때만 읽어서 재생을 방해하지 않는다
        if (conn != null && media) kotlinx.coroutines.delay(300)
        value = (if (conn != null && media) far else gate).withPermit { life.withStarted { }; withContext(Dispatchers.IO) { val here = coroutineContext; runCatching {
            // 서버의 사진은 너무 크지 않은 것만 받아서 줄인다
            val b = if (conn == null) maker.get(File(e.path)) else if (media) maker.get("$key|${e.size}", mime.startsWith("video/"), e.size, { here.isActive }) { Core.again(conn) { it.reader(e.path) } } else if (e.size in 1..15_000_000) Core.again(conn) { fs -> fs.read(e.path).use { it.readBytes() } } else null
            if (b == null && cover != null) small(conn, cover) else b?.let { small(it, min) }?.also { memory.put(kept, it) }
        }.getOrNull() } } ?: value
    }
    Box(mod, Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(painterResource(when {
            e.isDir -> R.drawable.ic_folder; mime.startsWith("video/") -> R.drawable.ic_video; mime.startsWith("audio/") -> R.drawable.ic_audio
            mime.startsWith("image/") -> R.drawable.ic_image; Archive.isArchive(e.name) -> R.drawable.ic_zip; else -> R.drawable.ic_file
        }), null, Modifier.size(icon.dp), tint = if (e.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TrashList(p: Pane, ask: (Ask) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val l by produceState<List<Trash.Item>?>(null, p.tick) { value = withContext(Dispatchers.IO) { Trash.list() } }
    val items = l ?: return
    if (items.isEmpty()) return Box(Modifier.fillMaxSize(), Alignment.Center) { Text("비어 있음", color = MaterialTheme.colorScheme.onSurfaceVariant) }
    fun run(f: () -> Unit) = scope.launch { withContext(Dispatchers.IO) { runCatching(f) }.onFailure { Toast.makeText(ctx, Core.message(it), Toast.LENGTH_LONG).show() }; p.refresh() }
    Column {
        TextButton({ ask(Ask.EmptyTrash) }, Modifier.padding(horizontal = 8.dp)) { Text("휴지통 비우기") }
        val state = rememberLazyGridState()
        Box { LazyVerticalGrid(GridCells.Fixed(1), Modifier.fillMaxSize(), state) { items(items, { it.dir.path }) { t ->
            Row(Modifier.fillMaxWidth().padding(16.dp, 6.dp, 28.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(t.from, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton({ run { Trash.restore(t) } }) { Text("되돌리기") }
            }
        } }; Scrollbar(state) }
    }
}
