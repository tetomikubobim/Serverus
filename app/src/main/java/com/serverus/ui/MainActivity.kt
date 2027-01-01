package com.serverus.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.lifecycleScope
import com.serverus.R
import com.serverus.core.Core
import com.serverus.core.Update
import com.serverus.server.Config
import com.serverus.server.ServerService

@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(darkColorScheme(
    primary = Color(0xFF6CC3E8), onPrimary = Color(0xFF00344A), primaryContainer = Color(0xFF14506B), onPrimaryContainer = Color(0xFFE4E9ED),
    secondary = Color(0xFF2BB673), secondaryContainer = Color(0xFF14506B), onSecondaryContainer = Color(0xFFE4E9ED),
    background = Color(0xFF101418), surface = Color(0xFF101418), surfaceContainer = Color(0xFF171D22), surfaceContainerHigh = Color(0xFF1C2329), surfaceContainerHighest = Color(0xFF1C2329),), content = content)

class MainActivity : ComponentActivity() {
    private lateinit var panes: List<Pane>
    private lateinit var desk: Desk

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 소리를 틀어 둔 채 앱 아이콘을 누르면 새 화면을 얹지 않고 듣던 화면으로 돌아간다
        if (!isTaskRoot && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) return finish()
        val dark = SystemBarStyle.dark(0)
        enableEdgeToEdge(dark, dark)
        panes = listOf(Pane("0", lifecycleScope), Pane("1", lifecycleScope))
        desk = Desk(Core.flag("flip", false)) { Core.flag("flip", false, it) }
        savedInstanceState?.getIntArray("order")?.let { o -> desk.order = o.toList(); desk.focus = savedInstanceState.getInt("focus") }
        savedInstanceState?.let { b -> panes.forEachIndexed { i, p -> b.getString("p$i")?.let { p.go(b.getString("c$i"), it) } } }
        fromNotice(intent)
        Thread { Update.checkQuietly() }.start()
        if (savedInstanceState == null) com.serverus.core.Jobs.tidy()
        setContent {
            AppTheme { Surface(Modifier.fillMaxSize()) { Root() } }
        }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); fromNotice(i) }

    /** 새 버전 알림을 눌러 들어왔으면 안내 창을 띄운다 */
    private fun fromNotice(i: Intent?) {
        if (i?.getBooleanExtra("update", false) != true) return
        i.removeExtra("update")
        if (Update.latest != null) Update.show = true else Thread { if (runCatching { Update.check() }.getOrNull() != null) Update.show = true }.start()
    }

    /** '강제 중지' 를 당하면 안드로이드가 자동 복구를 막으므로, 앱을 열 때 켜져 있어야 할 서버를 다시 켠다 */
    override fun onResume() {
        super.onResume()
        Update.offer()
        if (Config.load(filesDir).enabled) runCatching { ServerService.send(this, ServerService.ACTION_ENSURE) }
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putIntArray("order", desk.order.toIntArray()); o.putInt("focus", desk.focus); panes.forEachIndexed { i, p -> o.putString("p$i", p.path); o.putString("c$i", p.conn) } }

    @Composable
    private fun Root() {
        var tab by remember { mutableIntStateOf(0) }
        var allowed by remember { mutableStateOf(Environment.isExternalStorageManager()) }
        LifecycleResumeEffect(Unit) { allowed = Environment.isExternalStorageManager(); panes.forEach { it.refresh() }; onPauseOrDispose { } }
        // 새 버전 알림을 띄우려면 필요하다. 한 번만 묻는다.
        val push = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
        LaunchedEffect(allowed) { if (allowed && Build.VERSION.SDK_INT >= 33 && !Core.flag("askedNotify", false)) { Core.flag("askedNotify", false, true); push.launch(Manifest.permission.POST_NOTIFICATIONS) } }
        UpdateDialog()
        val wide = LocalConfiguration.current.screenWidthDp >= 840
        val dual = wide && Look.dual
        val tabs = listOf("파일" to painterResource(R.drawable.ic_folder), "작업" to painterResource(R.drawable.ic_swap), "내 서버" to painterResource(R.drawable.ic_disk), "연결" to painterResource(R.drawable.ic_cloud), "설정" to rememberVectorPainter(Icons.Default.Settings))
        val body: @Composable (Modifier) -> Unit = { m -> Column(m) { Box(Modifier.weight(1f)) { when (tab) {
            0 -> if (allowed) ExplorerScreen(panes, dual, desk) { moveTaskToBack(true) } else Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.spacedBy(14.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                Text("파일을 보려면 '모든 파일 접근' 을 허용하세요")
                Button({ startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }) { Text("허용하기") }
            }
            3 -> {
                BackHandler { tab = 0 }
                ServersScreen { c -> panes[desk.place(panes.map { it.conn }, c.id, dual)].go(c.id, c.path); tab = 0 }
            }
            1 -> JobsScreen()
            4 -> { BackHandler { tab = 0 }; SettingsScreen(panes) }
            else -> ServerScreen { tab = 4 }
        } }; Play.kept?.let { NowBar(it) } } }
        if (wide) Row(Modifier.fillMaxSize().safeDrawingPadding()) {
            NavigationRail { Spacer(Modifier.weight(1f)); tabs.forEachIndexed { i, (t, ic) -> NavigationRailItem(tab == i, { tab = i }, { Icon(ic, null) }, label = { Text(t) }) }; Spacer(Modifier.weight(1f)) }
            body(Modifier.weight(1f))
        } else Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            body(Modifier.weight(1f))
            NavigationBar(windowInsets = WindowInsets(0)) { tabs.forEachIndexed { i, (t, ic) -> NavigationBarItem(tab == i, { tab = i }, { Icon(ic, null) }, label = { Text(t) }) } }
        }
    }
}

/** 화면을 닫고 뒤에서 트는 소리. 누르면 그 화면으로 돌아간다. */
@Composable
private fun NowBar(p: Play) = Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest) {
    val ctx = LocalContext.current
    Row(Modifier.fillMaxWidth().clickable { ctx.startActivity(ViewerActivity.now(ctx)) }.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_audio), null, tint = MaterialTheme.colorScheme.primary)
        Text(p.entry?.name.orEmpty().substringBeforeLast('.'), Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton({ p.step(-1) }) { Icon(painterResource(R.drawable.ic_prev), "이전") }
        IconButton({ p.toggle() }) { Icon(if (p.playing) painterResource(R.drawable.ic_pause) else rememberVectorPainter(Icons.Default.PlayArrow), if (p.playing) "일시 정지" else "재생") }
        IconButton({ p.step(1) }) { Icon(painterResource(R.drawable.ic_next), "다음") }
        IconButton({ Play.drop() }) { Icon(Icons.Default.Close, "재생 끝내기") }
    }
}
