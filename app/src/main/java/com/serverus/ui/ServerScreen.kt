package com.serverus.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.serverus.core.Core
import com.serverus.core.Update
import com.serverus.server.Config
import com.serverus.server.IServer
import com.serverus.server.ServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private fun <T> JSONArray?.map(f: (JSONArray, Int) -> T): List<T> = if (this == null) emptyList() else (0 until length()).map { f(this, it) }

/** 화면이 보이는 동안만 서버 상태를 1초마다 읽는다. */
@Composable
private fun rememberStatus(): JSONObject? {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var status by remember { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(owner) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var server: IServer? = null
            val conn = object : ServiceConnection {
                override fun onServiceConnected(n: ComponentName, b: IBinder) { server = IServer.Stub.asInterface(b) }
                override fun onServiceDisconnected(n: ComponentName) { server = null }
            }
            // 재시작을 기다리는 서비스에 그냥 붙으면 안드로이드가 그 재시작을 취소한다. 켜져 있어야 하면 반드시 먼저 살리고 붙는다.
            fun attach() {
                if (Config.load(ctx.filesDir).enabled) runCatching { ServerService.send(ctx, ServerService.ACTION_ENSURE) }
                ctx.bindService(Intent(ctx, ServerService::class.java), conn, 0)
            }
            attach()
            var tick = 0
            try {
                while (true) {
                    status = withContext(Dispatchers.IO) { runCatching { server?.status()?.let(::JSONObject) }.getOrNull() }
                    // 서버를 껐다 켜면 서비스가 새로 생기는데, 붙어 있던 쪽은 옛것을 계속 본다. 켜져 있어야 하는데 꺼져 보이면 다시 붙는다.
                    if (status?.optBoolean("active") == true) tick = 0
                    else if (++tick % 2 == 0 && Config.load(ctx.filesDir).enabled) { ctx.unbindService(conn); server = null; attach() }
                    delay(1000)
                }
            } finally { ctx.unbindService(conn) }
        }
    }
    return status
}

@SuppressLint("BatteryLife")
@Composable
fun ServerScreen() {
    val ctx = LocalContext.current
    val status = rememberStatus()
    var cfg by remember { mutableStateOf(Config.load(ctx.filesDir)) }
    var user by remember { mutableStateOf(cfg.user) }
    var pass by remember { mutableStateOf(cfg.password) }
    var files by remember { mutableStateOf(false) }
    var battery by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        files = Environment.isExternalStorageManager()
        battery = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
        onPauseOrDispose { }
    }
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun open(action: String) = ctx.startActivity(Intent(action, Uri.parse("package:" + ctx.packageName)))
    fun save(c: Config) { Config.save(ctx.filesDir, c); cfg = c }
    val active = status?.optBoolean("active") == true

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("로컬 서버", style = MaterialTheme.typography.headlineMedium)
                Text(
                    when {
                        !active -> "꺼짐"
                        status?.optBoolean("smb") == true -> "켜짐 · ${status.optLong("upSeconds").let { "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) }}"
                        else -> "시작하는 중"
                    },
                    color = if (active) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(cfg.enabled, enabled = files && pass.isNotEmpty(), onCheckedChange = { on ->
                if (on && Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
                save(cfg.copy(enabled = on, user = user.trim(), password = pass))
                ServerService.send(ctx, if (on) ServerService.ACTION_ENSURE else ServerService.ACTION_STOP)
            })
        }

        if (!files) Need("파일을 공유하려면 '모든 파일 접근' 권한이 필요합니다.", "허용하기") { open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) }
        if (!battery) Need("배터리 최적화에서 빼야 화면이 꺼져도 안 끊깁니다.", "제외하기") { open(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) }
        status?.optString("error")?.takeIf { it.isNotEmpty() }?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        Section("계정") {
            OutlinedTextField(user, { user = it.filter { c -> c.isLetterOrDigit() || c in "._-" } }, label = { Text("아이디") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(pass, { pass = it.filter { c -> c.code >= 32 } }, label = { Text("비밀번호") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            if (user.trim() != cfg.user || pass != cfg.password) Button(enabled = user.isNotBlank() && pass.isNotEmpty(), onClick = {
                save(cfg.copy(user = user.trim(), password = pass))
                if (active) ServerService.send(ctx, ServerService.ACTION_RELOAD)
            }) { Text("저장") }
        }

        Section("서버 종류") {
            fun change(c: Config) { save(c); if (active) ServerService.send(ctx, ServerService.ACTION_RELOAD) }
            Kind("SMB", "PC 드라이브 연결용 · 서버를 켜면 같이 켜짐", cfg.smbPort, true, null) { change(cfg.copy(smbPort = it)) }
            Kind("HTTP / WebDAV", "브라우저, 휴대폰 앱", cfg.httpPort, cfg.http, { change(cfg.copy(http = it)) }) { change(cfg.copy(httpPort = it)) }
            Kind("SFTP", "암호화 전송", cfg.sftpPort, cfg.sftp, { change(cfg.copy(sftp = it)) }) { change(cfg.copy(sftpPort = it)) }
            Kind("FTP / FTPS", "일반 FTP 는 비밀번호가 암호화되지 않음", cfg.ftpPort, cfg.ftp, { change(cfg.copy(ftp = it)) }) { change(cfg.copy(ftpPort = it)) }
            Kind("DLNA", "켜면 같은 네트워크의 누구나 로그인 없이 사진·영상을 볼 수 있음", null, cfg.dlna, { change(cfg.copy(dlna = it)) }) {}
        }

        if (active && status != null) {
            status.optJSONArray("problems").map { a, i -> a.getString(i) }.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
            val port = status.optInt("port")
            val shares = status.optJSONArray("shares").map { a, i -> a.getJSONObject(i).getString("name") }
            Section("접속 주소") {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        status.optJSONArray("addresses").map { a, i -> a.getJSONObject(i) }.forEach {
                            Text("${it.getString("kind")}  ${it.getString("ip")}")
                            if (cfg.http) Text("    http://${it.getString("ip")}:${cfg.httpPort}/", fontFamily = FontFamily.Monospace)
                        }
                        val ip = status.optJSONArray("addresses")?.optJSONObject(0)?.optString("ip") ?: "태블릿IP"
                        Text("Windows 연결 명령", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        shares.forEach { Text("net use * \"\\\\$ip\\$it\" * /user:${cfg.user} /TCPPORT:$port", fontFamily = FontFamily.Monospace) }
                    }
                }
            }
            Section("접속 중인 기기") {
                val c = status.optJSONArray("clients").map { a, i -> a.getString(i) }
                Text(if (c.isEmpty()) "없음" else c.joinToString("\n"))
                Text("자동 복구 ${status.optInt("restarts")}회", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Section("앱") {
            val scope = rememberCoroutineScope()
            var said by remember { mutableStateOf("") }
            var auto by remember { mutableStateOf(Update.auto) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Serverus ${Update.current}"); if (said.isNotEmpty()) Text(said, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Button({ said = "확인하는 중…"; scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { Update.check() } }
                    said = r.exceptionOrNull()?.let { "확인하지 못했습니다: " + Update.message(it) } ?: if (r.getOrNull() == null) "최신 버전입니다" else { Update.show = true; "새 버전 ${r.getOrNull()!!.version}" }
                } }, enabled = said != "확인하는 중…") { Text("업데이트 확인") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("하루에 한 번 확인해서 새 버전을 알림", Modifier.weight(1f)); Switch(auto, { auto = it; Update.auto = it }) }
        }

        if (active && status != null) {
            Section("기록") {
                Text(status.optJSONArray("log").map { a, i -> a.getString(i) }.asReversed().joinToString("\n"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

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

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun Need(text: String, button: String, onClick: () -> Unit) = Section("권한 필요") {
    Text(text)
    Button(onClick) { Text(button) }
}
