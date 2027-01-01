package com.serverus.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.serverus.core.*
import com.serverus.fs.Entry
import com.serverus.fs.LocalFs
import com.serverus.fs.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

private const val FAR = "이 기기에 잠깐 받아서 한 뒤 서버에 올립니다. 큰 파일은 오래 걸립니다."

/** 지울지 묻는다. 탐색기와 뷰어가 같이 쓴다. done 은 지우기를 시작했을 때 부른다. */
@Composable
fun DeleteDialog(conn: String?, items: List<Entry>, close: () -> Unit, done: () -> Unit) {
    val red = MaterialTheme.colorScheme.error
    fun go(f: () -> Unit) { f(); close(); done() }
    AlertDialog(close, title = { Text(if (conn == null) "삭제할까요?" else "완전히 지울까요?") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(Jobs.label(items))
            Text(if (conn == null) "바로 삭제하면 되돌릴 수 없습니다" else "휴지통 없이 지워져 되돌릴 수 없습니다", color = red)
        }
    }, confirmButton = {
        Row {
            TextButton({ go { Jobs.delete(conn, items) } }) { Text(if (conn == null) "바로 삭제" else "삭제", color = red) }
            if (conn == null) TextButton({ go { Jobs.trash(items) } }) { Text("휴지통으로") }
        }
    }, dismissButton = { TextButton(close) { Text("닫기") } })
}

@Composable
fun UpdateDialog() {
    val r = Update.latest ?: return
    if (!Update.show) return
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    val s = Update.state; val busy = s is Update.State.Downloading || s is Update.State.Installing
    AlertDialog({ if (!busy) Update.later() }, title = { Text("새 버전 ${r.version}") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("지금 ${Update.current} · ${Formatter.formatFileSize(ctx, r.size)}", style = MaterialTheme.typography.bodySmall)
            // 릴리스 설명의 마크다운 기호를 걷어낸다
            val notes = r.notes.lines().filter { !it.startsWith("SHA-256") }.joinToString("\n") { it.trimStart('#', ' ').replace("**", "").replace("`", "").replace(Regex("^- "), "· ").replace(Regex("""\[([^]]*)]\([^)]*\)"""), "$1") }.trim()
            Text(notes, Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()))
            if (com.serverus.server.Config.load(ctx.filesDir).enabled) Text("설치하는 동안 서버가 잠깐 끊깁니다. 파일을 옮기는 중이면 끝난 뒤에 하세요.", color = MaterialTheme.colorScheme.error)
            when (s) {
                is Update.State.Downloading -> { LinearProgressIndicator({ s.part }, Modifier.fillMaxWidth()); Text("받는 중 ${(s.part * 100).toInt()}%") }
                Update.State.Installing -> Text("설치 화면에서 업데이트를 눌러 주세요")
                is Update.State.Failed -> Text(s.why, color = MaterialTheme.colorScheme.error)
                Update.State.Idle -> {}
            }
        }
    }, confirmButton = {
        if (!busy) Button({ scope.launch(Dispatchers.IO) { runCatching { Update.run(ctx.applicationContext, r) }.onFailure { Update.state = if (Update.cancelled) Update.State.Idle else Update.State.Failed(Update.message(it)) } } }) { Text("업데이트") }
    }, dismissButton = { TextButton({ if (busy) { Update.cancelled = true; Update.state = Update.State.Idle; Update.show = false } else Update.later() }) { Text(if (busy) "취소" else "나중에") } })
}

@Composable
fun Dialogs(a: Ask, set: (Ask?) -> Unit, start: (Clip, Pane, Clash) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(a) { mutableStateOf(false) }
    var error by remember(a) { mutableStateOf("") }
    /** 짧은 일을 하고 성공하면 닫는다 */
    fun work(p: Pane?, f: () -> Unit) { busy = true; scope.launch { withContext(Dispatchers.IO) { runCatching(f) }.onSuccess { p?.selected = emptySet(); p?.refresh(); set(null) }.onFailure { error = Core.message(it); busy = false } } }

    @Composable
    fun box(title: String, ok: String, enabled: Boolean = true, onOk: () -> Unit, extra: @Composable () -> Unit = {}, no: Boolean = true, body: @Composable ColumnScope.() -> Unit) = AlertDialog(
        onDismissRequest = { if (!busy) set(null) }, modifier = Modifier.imePadding().widthIn(max = 620.dp),
        properties = DialogProperties(decorFitsSystemWindows = false, usePlatformDefaultWidth = false), title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) { body(); if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error) } },
        confirmButton = { Row { extra(); TextButton(onOk, enabled = enabled && !busy) { Text(if (busy) "하는 중…" else ok) } } },
        dismissButton = { if (no) TextButton({ set(null) }) { Text("닫기") } },
    )

    when (a) {
        is Ask.Paste -> box("같은 이름이 ${a.same}개 있습니다", "둘 다 두기", onOk = { set(null); start(a.clip, a.pane, Clash.KEEP_BOTH) }, extra = {
            TextButton({ set(null); start(a.clip, a.pane, Clash.SKIP) }) { Text("건너뛰기") }
            TextButton({ set(null); start(a.clip, a.pane, Clash.REPLACE) }) { Text("덮어쓰기") }
        }) { Text("폴더는 합치고, 겹치는 파일에만 적용합니다") }

        is Ask.Delete -> DeleteDialog(a.pane.conn, a.items, { set(null) }) { a.pane.selected = emptySet() }

        is Ask.NewFolder -> {
            var n by remember { mutableStateOf("") }
            val bad = if (n.isEmpty()) null else BatchRename.problem(listOf(n.trim()), a.pane.all.map { it.name })
            box("새 폴더", "만들기", n.isNotBlank() && bad == null, { work(a.pane) { Core.again(a.pane.conn) { it.mkdir(Paths.join(a.pane.path!!, n.trim())) } } }) {
                OutlinedTextField(n, { n = it }, label = { Text("이름") }, singleLine = true); bad?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }

        is Ask.Rename -> {
            val names = remember { a.items.sortedWith(Pane.NATURAL) }.map { it.name }
            val one = names.size == 1
            var text by remember { mutableStateOf(if (one) names[0] else "") }
            var with by remember { mutableStateOf("") }
            var number by remember { mutableStateOf(false) }
            var from by remember { mutableStateOf("1") }
            val new = when { one -> listOf(text.trim()); number -> BatchRename.number(names, text.trim(), from.toIntOrNull() ?: 1); else -> BatchRename.replace(names, text, with) }
            val others = a.pane.all.map { it.name } - names.toSet()
            val bad = BatchRename.problem(new, others)
            box(if (one) "이름 변경" else "${names.size}개 이름 변경", "바꾸기", bad == null && new != names, {
                work(a.pane) {
                    val fs = Core.fs(a.pane.conn); val by = a.items.associateBy { it.name }
                    val todo = names.zip(new).filter { it.first != it.second }
                    fun at(old: String, n: String) = Paths.join(Paths.parent(by.getValue(old).path), n)
                    // 바꿀 이름이 다른 원본과 겹치면(1→2, 2→3) 임시 이름을 거친다
                    val clash = todo.any { (_, n) -> names.any { it.equals(n, true) } }
                    if (!clash) todo.forEach { (o, n) -> fs.rename(by.getValue(o).path, at(o, n)) }
                    else { val t = System.nanoTime().toString(36); todo.forEachIndexed { i, (o, _) -> fs.rename(by.getValue(o).path, at(o, "$t-$i-$o")) }; todo.forEachIndexed { i, (o, n) -> fs.rename(at(o, "$t-$i-$o"), at(o, n)) } }
                }
            }) {
                if (!one) Row { FilterChip(!number, { number = false }, { Text("찾아 바꾸기") }); Spacer(Modifier.width(8.dp)); FilterChip(number, { number = true }, { Text("번호 붙이기") }) }
                OutlinedTextField(text, { text = it }, label = { Text(if (one) "새 이름" else if (number) "이름 ({n} 번호, {name} 원래 이름)" else "찾을 글자") }, singleLine = true)
                if (!one && number) OutlinedTextField(from, { from = it.filter(Char::isDigit).take(6) }, label = { Text("시작 번호") }, singleLine = true)
                if (!one && !number) OutlinedTextField(with, { with = it }, label = { Text("바꿀 글자") }, singleLine = true)
                if (!one) names.zip(new).take(5).forEach { (o, n) -> Text("$o → $n", style = MaterialTheme.typography.bodySmall) }
                if (new != names) bad?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }

        is Ask.Zip -> {
            var n by remember { mutableStateOf(if (a.items.size == 1) a.items[0].name.substringBeforeLast('.').ifEmpty { a.items[0].name } else Paths.name(a.pane.path!!)) }
            var seven by remember { mutableStateOf(false) }
            var pw by remember { mutableStateOf("") }
            val name = n.trim() + if (seven) ".7z" else ".zip"
            val bad = if (n.isBlank()) "" else BatchRename.problem(listOf(name), a.pane.all.map { it.name })
            box("압축", "만들기", bad == null, {
                Jobs.zip(a.pane.conn, a.items, a.pane.path!!, name, pw.takeIf { seven && it.isNotEmpty() })
                a.pane.selected = emptySet(); set(null)
            }) {
                OutlinedTextField(n, { n = it }, label = { Text("파일 이름") }, suffix = { Text(if (seven) ".7z" else ".zip") }, singleLine = true)
                Row { FilterChip(!seven, { seven = false }, { Text("ZIP") }); Spacer(Modifier.width(8.dp)); FilterChip(seven, { seven = true }, { Text("7z") }) }
                if (seven) OutlinedTextField(pw, { pw = it }, label = { Text("암호 (선택)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                else Text("암호는 7z 만 걸 수 있습니다", style = MaterialTheme.typography.bodySmall)
                if (a.pane.conn != null) Text(FAR, style = MaterialTheme.typography.bodySmall)
                if (!bad.isNullOrEmpty()) Text(bad, color = MaterialTheme.colorScheme.error)
            }
        }

        is Ask.Unzip -> {
            var pw by remember { mutableStateOf("") }
            box("압축 풀기", "풀기", onOk = { Jobs.unzip(a.pane.conn, a.items, pw.ifEmpty { null }); a.pane.selected = emptySet(); set(null) }, extra = {
                if (a.items.size == 1) TextButton({ set(null); Open.open(ctx, a.pane.conn, a.items[0], emptyList()) }) { Text("다른 앱으로") }
            }) {
                Text(Jobs.label(a.items) + if (a.items.size > 1) "\n파일마다 새 폴더를 만들어 풉니다" else "\n같은 위치의 새 폴더에 풉니다")
                if (a.pane.conn != null) Text(FAR, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(pw, { pw = it }, label = { Text("암호 (걸려 있을 때만)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
            }
        }

        is Ask.Info -> {
            val sum by produceState(Triple(0L, 0, true)) {
                withContext(Dispatchers.IO) { runCatching {
                    var b = 0L; var n = 0; var mark = 0L; val todo = ArrayDeque(a.items)
                    while (todo.isNotEmpty()) { ensureActive(); val e = todo.removeFirst(); if (e.isDir) todo.addAll(Core.again(a.pane.conn) { it.list(e.path) }) else { b += e.size; n++ }; if (System.nanoTime() - mark > 200_000_000) { mark = System.nanoTime(); value = Triple(b, n, true) } }
                    value = Triple(b, n, false)
                } }
            }
            box("정보", "닫기", onOk = { set(null) }, no = false) {
                Text(Jobs.label(a.items))
                a.items.singleOrNull()?.let { Text(it.path); if (it.time > 0) Text("바뀐 날짜 " + DateFormat.getDateTimeInstance().format(Date(it.time))) }
                Text("${Formatter.formatFileSize(ctx, sum.first)} (${"%,d".format(sum.first)} 바이트), 파일 ${sum.second}개" + if (sum.third) " 세는 중…" else "")
            }
        }

        is Ask.EmptyTrash -> box("휴지통을 비울까요?", "비우기", onOk = { Jobs.emptyTrash(); set(null) }) { Text("되돌릴 수 없습니다") }

        is Ask.Server -> {
            val c = a.c; val f = a.found
            var proto by remember { mutableStateOf(c?.proto ?: f?.proto ?: Proto.SMB) }
            var name by remember { mutableStateOf(c?.name ?: f?.name ?: "") }
            var host by remember { mutableStateOf(c?.host ?: f?.host ?: "") }
            var port by remember { mutableStateOf("${c?.port ?: f?.port ?: proto.port}") }
            var user by remember { mutableStateOf(c?.user ?: "") }
            var pw by remember { mutableStateOf(c?.password ?: "") }
            var path by remember { mutableStateOf(c?.path ?: "/") }
            val p = port.toIntOrNull()?.takeIf { it in 1..65535 }
            box(if (c == null) "서버 추가" else "서버 수정", "저장", host.isNotBlank() && p != null, {
                val h = host.trim().substringAfter("://").trim('/', '\\')
                val n = Conn(c?.id ?: java.util.UUID.randomUUID().toString(), name.trim().ifEmpty { h }, proto, h, p!!, user.trim(), pw, "/" + path.trim().trim('/'))
                work(null) { Core.connect(n).use { it.list(n.path) }; Core.put(n) }
            }, extra = { if (c != null) TextButton({ Core.remove(c); set(null) }) { Text("목록에서 빼기") } }) {
                var open by remember { mutableStateOf(false) }
                Box {
                    OutlinedButton({ open = true }) { Text("종류: ${proto.label}") }
                    DropdownMenu(open, { open = false }) { Proto.entries.forEach { x -> DropdownMenuItem({ Text(x.label) }, { open = false; if (port == "${proto.port}") port = "${x.port}"; proto = x }) } }
                }
                val next = KeyboardOptions(imeAction = ImeAction.Next)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(host, { host = it }, Modifier.weight(2f), label = { Text("주소") }, singleLine = true, keyboardOptions = next.copy(keyboardType = KeyboardType.Uri))
                    OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, Modifier.weight(1f), label = { Text("포트") }, singleLine = true, isError = p == null, keyboardOptions = next.copy(keyboardType = KeyboardType.Number))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(user, { user = it }, Modifier.weight(1f), label = { Text("아이디") }, singleLine = true, keyboardOptions = next)
                    OutlinedTextField(pw, { pw = it }, Modifier.weight(1f), label = { Text("비밀번호") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, keyboardOptions = next.copy(keyboardType = KeyboardType.Password))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(name, { name = it }, Modifier.weight(1f), label = { Text("표시할 이름") }, singleLine = true, keyboardOptions = next)
                    OutlinedTextField(path, { path = it }, Modifier.weight(1f), label = { Text("처음 열 폴더") }, singleLine = true)
                }
                if ("다릅니다" in error) TextButton({ Core.forgetPin(Conn(name = "", proto = proto, host = host.trim(), port = p ?: 0, user = "", password = "")); error = "" }) { Text("새 인증서 받아들이기") }
            }
        }
    }
}
