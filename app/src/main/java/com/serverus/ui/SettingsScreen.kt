package com.serverus.ui

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.serverus.core.Core
import com.serverus.core.Update
import com.serverus.server.Config
import com.serverus.server.ServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 넓은 화면에서 창을 둘로 나눌지. 바꾸면 바로 반영되도록 상태로 둔다. */
object Look { private var on by mutableStateOf(Core.flag("dual", true)); var dual: Boolean get() = on; set(v) { on = v; Core.flag("dual", true, v) } }

/** 설정은 모두 여기서 바꾼다. 내 서버 탭은 켜고 끄기와 상태만 보여 준다. */
@SuppressLint("BatteryLife")
@Composable
fun SettingsScreen(panes: List<Pane>) {
    val ctx = LocalContext.current
    val active = rememberStatus()?.optBoolean("active") == true
    var cfg by remember { mutableStateOf(Config.load(ctx.filesDir)) }
    var user by remember { mutableStateOf(cfg.user) }
    var pass by remember { mutableStateOf(cfg.password) }
    // 알림에서 서버를 끄는 등 다른 곳에서 바뀐 값을 덮어쓰지 않도록 저장할 때마다 새로 읽는다
    fun change(f: (Config) -> Config) { val c = f(Config.load(ctx.filesDir)); Config.save(ctx.filesDir, c); cfg = c; if (active) ServerService.send(ctx, ServerService.ACTION_RELOAD) }

    Page { side -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(side, 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Title("설정")

        Section("사진, 영상, 소리") {
            With("영상 열기", OpenWith.VIDEO)
            With("사진 열기", OpenWith.IMAGE)
            With("소리 열기", OpenWith.AUDIO)
            var next by remember { mutableStateOf(Core.flag("autoNext", true)) }
            Toggle("다음 파일 이어서 재생", "", next) { next = it; Core.flag("autoNext", true, it) }
            Pick("영상 시작 위치", "start", listOf("이어보기", "처음부터"))
            var ask by remember { mutableStateOf(Core.flag("askStart", false)) }
            Toggle("이어볼지 매번 묻기", "", ask) { ask = it; Core.flag("askStart", false, it) }
            Pick("영상을 좌우로 밀면", "videoSwipe", listOf("앞뒤로 이동", "파일 넘기기"))
            var dac by remember { mutableStateOf(Core.flag("dac", true)) }
            Toggle("외장 DAC 고음질 출력", "소리가 이상하면 끄세요", dac) { dac = it; Core.flag("dac", true, it) }
        }

        Section("탐색기") {
            if (LocalConfiguration.current.screenWidthDp >= 840) Toggle("두 창으로 보기", "", Look.dual) { Look.dual = it }
            Toggle("숨김 파일 보기", "", panes.all { it.hidden }) { v -> panes.forEach { if (it.hidden != v) it.toggleHidden() } }
        }

        Section("서버 계정") {
            OutlinedTextField(user, { user = it.filter { c -> c.isLetterOrDigit() || c in "._-" } }, label = { Text("아이디") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(pass, { pass = it.filter { c -> c.code >= 32 } }, label = { Text("비밀번호") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            if (user.trim() != cfg.user || pass != cfg.password) Button(enabled = user.isNotBlank() && pass.isNotEmpty(), onClick = {
                change { it.copy(user = user.trim(), password = pass) }
            }) { Text("저장") }
        }

        Section("서버 종류") {
            Kind("SMB", "PC 드라이브 · 항상 켜짐", cfg.smbPort, true, null) { v -> change({ it.copy(smbPort = v) }) }
            Kind("HTTP / WebDAV", "브라우저 · 휴대폰 앱", cfg.httpPort, cfg.http, { v -> change({ it.copy(http = v) }) }) { v -> change({ it.copy(httpPort = v) }) }
            Kind("SFTP", "암호화 전송", cfg.sftpPort, cfg.sftp, { v -> change({ it.copy(sftp = v) }) }) { v -> change({ it.copy(sftpPort = v) }) }
            Kind("FTP / FTPS", "FTP 는 비밀번호가 암호화되지 않음", cfg.ftpPort, cfg.ftp, { v -> change({ it.copy(ftp = v) }) }) { v -> change({ it.copy(ftpPort = v) }) }
            Kind("DLNA", "같은 네트워크 누구나 로그인 없이 봄", null, cfg.dlna, { v -> change({ it.copy(dlna = v) }) }) {}
        }

        Section("권한") {
            var files by remember { mutableStateOf(false) }; var battery by remember { mutableStateOf(false) }; var notice by remember { mutableStateOf(false) }
            LifecycleResumeEffect(Unit) {
                files = Environment.isExternalStorageManager()
                battery = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
                notice = ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
                onPauseOrDispose { }
            }
            fun open(action: String) = ctx.startActivity(Intent(action, Uri.parse("package:" + ctx.packageName)))
            Allow("모든 파일 접근", "", files) { open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) }
            Allow("배터리 최적화 제외", "화면이 꺼져도 서버 유지", battery) { open(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) }
            Allow("알림", "서버 상태 · 새 버전", notice) { ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)) }
        }

        Section("앱") {
            val scope = rememberCoroutineScope()
            var said by remember { mutableStateOf("") }
            var auto by remember { mutableStateOf(Update.auto) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Serverus ${Update.current}"); if (said.isNotEmpty()) Text(said, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Button({ said = "확인하는 중…"; scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { Update.check() } }
                    said = r.exceptionOrNull()?.let { "확인 실패: " + Update.message(it) } ?: if (r.getOrNull() == null) "최신 버전입니다" else { Update.show = true; "새 버전 ${r.getOrNull()!!.version}" }
                } }, enabled = said != "확인하는 중…") { Text("업데이트 확인") }
            }
            Toggle("새 버전 알림", "", auto) { auto = it; Update.auto = it }
        }
    } }
}

@Composable
private fun With(title: String, key: String) = Pick(title, key, OpenWith.entries.map { it.label })

/** 여럿 가운데 하나를 고른다. 고른 번호를 key 에 저장한다. */
@Composable
private fun Pick(title: String, key: String, names: List<String>) {
    var now by remember { mutableIntStateOf(Core.num(key).coerceIn(names.indices)) }
    val row: @Composable (Modifier) -> Unit = { m -> SingleChoiceSegmentedButtonRow(m) {
        names.forEachIndexed { i, n -> SegmentedButton(now == i, { now = i; Core.num(key, i) }, SegmentedButtonDefaults.itemShape(i, names.size), icon = {}) { Text(n, maxLines = 1) } }
    } }
    if (LocalConfiguration.current.screenWidthDp >= 600) Row(verticalAlignment = Alignment.CenterVertically) { Text(title, Modifier.weight(1f)); row(Modifier.width(360.dp)) } else { Text(title); row(Modifier.fillMaxWidth()) }
}

@Composable
private fun Line(title: String, note: String, end: @Composable () -> Unit) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
    Column(Modifier.weight(1f)) { Text(title); if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    end()
}

@Composable
private fun Toggle(title: String, note: String, on: Boolean, set: (Boolean) -> Unit) = Line(title, note) { Switch(on, set) }

@Composable
private fun Allow(title: String, note: String, ok: Boolean, ask: () -> Unit) = Line(title, note) { if (ok) Text("허용됨", color = MaterialTheme.colorScheme.secondary) else Button(ask) { Text("허용하기") } }

@Composable
private fun Kind(name: String, note: String, port: Int?, on: Boolean, onToggle: ((Boolean) -> Unit)?, onPort: (Int) -> Unit) {
    var text by remember(port) { mutableStateOf("${port ?: ""}") }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(name)
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (port != null) {
            val p = text.toIntOrNull()?.takeIf { it in 1024..65535 }
            if (text != "$port") TextButton({ onPort(p!!) }, enabled = p != null) { Text("적용") }
            OutlinedTextField(text, { text = it.filter(Char::isDigit).take(5) }, label = { Text("포트") }, isError = p == null, singleLine = true, modifier = Modifier.width(110.dp))
        }
        if (onToggle != null) Switch(on, onToggle) else Spacer(Modifier.width(52.dp))   // 끌 수 없는 것은 스위치를 두지 않고 자리만 맞춘다
    }
}
