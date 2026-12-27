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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.serverus.server.Config
import com.serverus.server.IServer
import com.serverus.server.ServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private fun <T> JSONArray?.map(f: (JSONArray, Int) -> T): List<T> = if (this == null) emptyList() else (0 until length()).map { f(this, it) }

/** 화면이 보이는 동안만 서버 상태를 1초마다 읽는다. */
@Composable
fun rememberStatus(): JSONObject? {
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
fun ServerScreen(settings: () -> Unit) {
    val ctx = LocalContext.current
    val status = rememberStatus()
    var cfg by remember { mutableStateOf(Config.load(ctx.filesDir)) }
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
            Switch(cfg.enabled, enabled = files && cfg.password.isNotEmpty(), onCheckedChange = { on ->
                if (on && Build.VERSION.SDK_INT >= 33) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
                save(Config.load(ctx.filesDir).copy(enabled = on))
                ServerService.send(ctx, if (on) ServerService.ACTION_ENSURE else ServerService.ACTION_STOP)
            })
        }

        if (cfg.password.isEmpty()) Need("서버를 켜려면 아이디와 비밀번호를 먼저 정해야 합니다.", "설정 열기", "계정 필요", settings)
        if (!files) Need("파일을 공유하려면 '모든 파일 접근' 권한이 필요합니다.", "허용하기") { open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) }
        if (!battery) Need("배터리 최적화에서 빼야 화면이 꺼져도 안 끊깁니다.", "제외하기") { open(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS) }
        status?.optString("error")?.takeIf { it.isNotEmpty() }?.let { Text(it, color = MaterialTheme.colorScheme.error) }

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

        if (active && status != null) {
            Section("기록") {
                Text(status.optJSONArray("log").map { a, i -> a.getString(i) }.asReversed().joinToString("\n"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun Need(text: String, button: String, title: String = "권한 필요", onClick: () -> Unit) = Section(title) {
    Text(text)
    Button(onClick) { Text(button) }
}
