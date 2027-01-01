package com.serverus.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.os.Bundle
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.animation.core.animate
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.serverus.R
import com.serverus.core.Core
import com.serverus.fs.Entry
import com.serverus.fs.Refused
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** 사진과 영상을 한 화면에서 넘겨 본다. 소리는 소리끼리 넘긴다. 순서는 탐색기에서 보던 그대로다. */
class ViewerActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val old = Play.kept?.takeIf { intent.getBooleanExtra("now", false) || b?.getBoolean("audio") == true }
        val l = list; mine = l
        if (old == null && l.isEmpty()) return finish()   // 앱이 죽었다 살아나면 넘겨받은 목록이 없다
        if (old != null) Play.kept = null
        val p = old ?: Play(applicationContext, conn, l, folder); play = p
        if (b != null) p.begin = Play.KEEP   // 보던 화면이 되살아난 것이라 묻지 않고 이어서 튼다
        val dark = SystemBarStyle.dark(0); enableEdgeToEdge(dark, dark)
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        WindowCompat.getInsetsController(window, window.decorView).run { systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; hide(WindowInsetsCompat.Type.systemBars()) }
        setContent { AppTheme { Viewer(p, if (old != null) p.items.indexOf(p.entry) else b?.getInt("at") ?: at, { at = it }) { finish() } } }
        addContentView(catch, ViewGroup.LayoutParams(1, 1)); catch.requestFocus()
    }
    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putInt("at", at); o.putBoolean("audio", play?.entry?.let(::isAudio) == true) }
    override fun onDestroy() { super.onDestroy(); if (isFinishing && list === mine) list = emptyList() }
    /** 글쇠(코드, 누르고 있는 횟수). 처리했으면 true */
    var onKey: (Int, Int) -> Boolean = { _, _ -> false }
    private val held = HashSet<Int>()
    // 화면을 만진 뒤 처음 누른 방향키는 시스템이 초점을 옮기는 데 써 버린다. 보이지 않는 뷰가 초점을 쥐고 있으면 그대로 넘어온다.
    private val catch by lazy { View(this).apply { isFocusable = true; isFocusableInTouchMode = true; defaultFocusHighlightEnabled = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO } }
    override fun dispatchTouchEvent(e: MotionEvent): Boolean { if (e.actionMasked == MotionEvent.ACTION_DOWN && !catch.isFocused) catch.requestFocus(); return super.dispatchTouchEvent(e) }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_UP && held.remove(e.keyCode)) return true
        if (e.action == KeyEvent.ACTION_DOWN && !e.isAltPressed && !e.isCtrlPressed && !e.isMetaPressed && onKey(e.keyCode, e.repeatCount)) { held.add(e.keyCode); return true }
        return super.dispatchKeyEvent(e)
    }
    private var mine: List<Entry>? = null
    private var play: Play? = null

    companion object {
        private var conn: String? = null
        private var list: List<Entry> = emptyList()
        private var folder: List<Entry> = emptyList()
        private var at = 0

        fun isImage(e: Entry) = !e.isDir && Open.mime(e.name).let { it.startsWith("image/") && it != "image/svg+xml" }
        fun isVideo(e: Entry) = !e.isDir && Open.mime(e.name).startsWith("video/")
        fun isAudio(e: Entry) = !e.isDir && Open.mime(e.name).startsWith("audio/")

        /** 뒤에서 트는 소리의 화면 */
        fun now(ctx: Context): Intent = Intent(ctx, ViewerActivity::class.java).putExtra("now", true)

        /** shown: 화면에 보이던 순서, folder: 자막을 찾을 폴더 내용. 볼 수 없거나 다른 앱으로 열기로 한 파일이면 false */
        fun show(ctx: Context, conn: String?, shown: List<Entry>, e: Entry, folder: List<Entry>): Boolean {
            if (OpenWith.of(e) != OpenWith.INSIDE) return false
            // 뒤에서 트는 바로 그 파일이면 이어서 보여 주고, 다른 것을 틀면 앞의 것은 끝낸다. 사진은 들으면서 본다.
            if (Play.kept?.let { it.conn == conn && it.entry?.path == e.path } == true) { ctx.startActivity(now(ctx)); return true }
            if (!isImage(e)) Play.drop()
            list = shown.filter { OpenWith.of(it) == OpenWith.INSIDE && isAudio(it) == isAudio(e) }; this.conn = conn; this.folder = folder
            at = list.indexOfFirst { it.path == e.path }.coerceAtLeast(0)
            ctx.startActivity(Intent(ctx, ViewerActivity::class.java))
            return true
        }
    }
}

private const val LOCKED = "잠김. 화면을 눌러 자물쇠를 푸세요"
private val BAR = Color(0xD9101418)

/** 자막과 가사의 글자 크기(%). 영상과 소리를 따로 기억한다. */
private object TextSize {
    val all = listOf("작게" to 75, "보통" to 100, "크게" to 140, "아주 크게" to 190)
    private val now = mutableStateMapOf<Boolean, Int>()
    private fun key(audio: Boolean) = if (audio) "lyricSize" else "textSize"
    fun get(audio: Boolean) = now.getOrElse(audio) { Core.num(key(audio)).takeIf { it > 0 } ?: 100 }
    fun set(audio: Boolean, v: Int) { now[audio] = v; Core.num(key(audio), v) }
}

@Composable
private fun Viewer(play: Play, start: Int, onPage: (Int) -> Unit, close: () -> Unit) {
    val act = LocalContext.current as Activity
    val scope = rememberCoroutineScope()
    val conn = play.conn; val folder = play.folder; val items = play.items
    val pager = rememberPagerState(start.coerceIn(items.indices)) { items.size }
    val turns = remember { mutableStateMapOf<String, Int>() }
    var bars by remember { mutableStateOf(!ViewerActivity.isImage(items[start.coerceIn(items.indices)])) }
    var touched by remember { mutableIntStateOf(0) }
    var zoomed by remember { mutableStateOf(false) }
    var locked by remember { mutableStateOf(false) }
    var fit by remember { mutableIntStateOf(0) }
    var note by remember { mutableStateOf("") }
    var ask by remember { mutableStateOf(false) }
    var barH by remember { mutableIntStateOf(0) }
    var words by remember { mutableStateOf(false) }   // 가사 전체 보기
    var auto by remember { mutableStateOf(Core.flag("autoNext", true)) }
    val e = items.getOrNull(pager.settledPage) ?: return
    val audio = ViewerActivity.isAudio(e)
    val video = ViewerActivity.isVideo(e) || audio   // 플레이어로 트는 것
    val slide = audio || video && Core.num("videoSwipe") == 0   // 좌우로 밀면 앞뒤로 이동
    val lyrics = words && audio && play.lyrics.isNotEmpty()

    fun step(d: Int) {
        // 화면이 꺼져 있으면 넘기기 화면이 움직이지 않으므로, 소리는 먼저 틀고 화면이 따라오게 한다
        if (audio) return play.step(d)
        val t = pager.settledPage + d
        if (t in items.indices) scope.launch { pager.animateScrollToPage(t) } else note = if (d > 0) "마지막입니다" else "처음입니다"
    }
    fun turn() {
        if (!video) turns[e.path] = ((turns[e.path] ?: 0) + 1) % 4
        else act.requestedOrientation = if (act.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }
    (act as ViewerActivity).onKey = { code, n ->
        val side = when (code) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
        val up = when (code) { KeyEvent.KEYCODE_DPAD_DOWN -> -1; KeyEvent.KEYCODE_DPAD_UP -> 1; else -> 0 }
        val space = code == KeyEvent.KEYCODE_SPACE
        val jump = when (code) { KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> -1; KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> 1; else -> 0 }
        val next = when (code) { KeyEvent.KEYCODE_MEDIA_PREVIOUS -> -1; KeyEvent.KEYCODE_MEDIA_NEXT -> 1; else -> 0 }
        fun show() { bars = true; touched++ }
        fun skip(d: Int) { if (n % 4 == 0) { play.skip(d * 10_000L); note = if (d < 0) "−10초" else "+10초"; show() } }
        when {
            // 미디어 단추는 화면을 잠가도 듣는다. 사진을 보며 음악을 듣는 중이면 음악 쪽으로 넘긴다.
            next != 0 && (video || Play.kept == null) -> { if (n == 0) step(next); true }
            video && jump != 0 -> { skip(jump); true }
            video && code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (n == 0) play.toggle(); show(); true }
            video && code == KeyEvent.KEYCODE_MEDIA_PLAY -> { if (n == 0 && !play.playing) play.toggle(); show(); true }
            video && (code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_STOP) -> { play.player.pause(); show(); true }
            side == 0 && up == 0 && !space -> false
            locked -> { note = LOCKED; true }
            side != 0 && !video -> { if (n == 0) step(side); true }
            !video -> false
            // 누르고 있으면 너무 빨리 지나가지 않게 띄엄띄엄 옮긴다
            side != 0 -> { skip(side); true }
            up != 0 -> {
                val am = act.getSystemService(AudioManager::class.java)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, up, 0)
                note = "음량 ${am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}%"; true
            }
            else -> { if (n == 0) play.toggle(); show(); true }
        }
    }
    play.onNote = { note = it }
    play.onStep = if (audio) null else ::step
    play.onEnd = { more ->
        // 드라마를 이어 보게 다음 영상으로. 사이에 낀 사진은 건너뛴다.
        val all = play.repeat == Play.ALL
        val n = (pager.settledPage + 1..items.lastIndex).firstOrNull { ViewerActivity.isVideo(items[it]) } ?: if (all) items.indexOfFirst(ViewerActivity::isVideo) else null
        if (audio || !more || n == null || !auto && !all) bars = true
        else if (n == pager.settledPage) play.again(0)
        else { play.begin = Play.AUTO; scope.launch { pager.scrollToPage(n) } }
    }

    LaunchedEffect(e.path) { onPage(pager.settledPage); zoomed = false; if (!video) play.close() else if (play.entry != e) play.open(e) }
    LaunchedEffect(play.entry) { val i = items.indexOf(play.entry); if (audio && i >= 0 && i != pager.settledPage) pager.scrollToPage(i) }
    LaunchedEffect(play.playing, video, audio) { if (play.playing && video && !audio) act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    LaunchedEffect(video) { while (video) { delay(400); play.tick() } }
    LaunchedEffect(note) { if (note.isNotEmpty()) { delay(2500); note = "" } }
    // 재생 중에는 잠시 뒤 메뉴를 숨긴다
    LaunchedEffect(bars, touched, play.playing, video) { if (bars && video && !audio && play.playing) { delay(4000); bars = false } }
    LifecycleStartEffect(Unit) { play.front(true); onStopOrDispose { play.save(); if (play.entry?.let(ViewerActivity::isAudio) != true) { play.player.pause(); play.front(false) } } }
    DisposableEffect(Unit) { onDispose { if (play.playing && play.entry?.let(ViewerActivity::isAudio) == true) play.keep() else play.release() } }
    BackHandler(lyrics && !locked) { words = false }
    BackHandler(locked) { note = LOCKED }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1, pageSpacing = 12.dp, userScrollEnabled = !zoomed && !locked && !slide, key = { items[it].path }) { n ->
            val x = items[n]; val current = pager.settledPage == n
            if (!ViewerActivity.isImage(x)) VideoPage(play, current && play.entry == x, fit, locked, slide, lyrics, if (bars && !locked) barH else 0, { note = it }, { bars = true; touched++ }) { bars = !bars; touched++ }
            else ImagePage(conn, x, turns[x.path] ?: 0, current, { if (current) zoomed = it }) { bars = !bars }
        }
        if (lyrics) Lyrics(play, locked, with(LocalDensity.current) { (if (bars && !locked) barH else 0).toDp() }) { bars = !bars; touched++ }
        if (video && play.waiting && play.error.isEmpty()) CircularProgressIndicator(Modifier.align(Alignment.Center))
        if (note.isNotEmpty()) Text(note, Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 80.dp).background(BAR, RoundedCornerShape(10.dp)).padding(16.dp, 8.dp), Color.White)
        if (video && play.error.isNotEmpty()) Column(Modifier.align(Alignment.Center).padding(24.dp).background(BAR, RoundedCornerShape(14.dp)).padding(20.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
            Text(play.error, color = Color.White)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { OutlinedButton({ play.begin = Play.KEEP; play.open(e) }) { Text("다시 시도") }; Button({ Open.open(act, conn, e, folder, true) }) { Text("다른 앱으로 열기") } }
        }

        if (bars && locked) FilledTonalButton({ locked = false; touched++ }, Modifier.align(Alignment.CenterStart).safeDrawingPadding().padding(24.dp)) { Icon(Icons.Default.Lock, null); Spacer(Modifier.width(8.dp)); Text("잠금 풀기") }
        if (bars && !locked) {
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().background(BAR).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "닫기", tint = Color.White) }
                Text(e.name, Modifier.weight(1f).padding(horizontal = 6.dp), Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${pager.settledPage + 1}/${items.size}", Modifier.padding(horizontal = 8.dp), MaterialTheme.colorScheme.primary)
                IconButton({ turn(); touched++ }) { Icon(painterResource(R.drawable.ic_rotate), if (video) "화면 돌리기" else "사진 돌리기", tint = Color.White) }
                IconButton({ ask = true }) { Icon(Icons.Default.Delete, "삭제", tint = Color.White) }
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "메뉴", tint = Color.White) }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("다른 앱으로 열기") }, { menu = false; play.player.pause(); Open.open(act, conn, e, folder, true) })
                        if (conn == null) DropdownMenuItem({ Text("공유") }, { menu = false; Open.share(act, listOf(e)) })
                        DropdownMenuItem({ Text("끝나면 다음 파일 재생") }, { auto = !auto; Core.flag("autoNext", true, auto) }, trailingIcon = { if (auto) Icon(Icons.Default.Check, "켜짐") })
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { barH = it.height }.background(BAR).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)).padding(horizontal = 14.dp)) {
                if (video) VideoBar(play, audio, words, { words = !words; touched++ }, { note = it }, { touched++ }, ::step, { locked = true; bars = false; note = "잠갔습니다" }) { fit = (fit + 1) % 3; note = listOf("화면에 맞춤", "꽉 채우기", "늘리기")[fit]; touched++ }
                else if (items.size > 1) {
                    var drag by remember { mutableStateOf<Float?>(null) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ step(-1) }) { Icon(painterResource(R.drawable.ic_prev), "이전", tint = Color.White) }
                        Slider(drag ?: pager.currentPage.toFloat(), { drag = it }, Modifier.weight(1f), valueRange = 0f..items.lastIndex.toFloat(), onValueChangeFinished = { drag?.let { d -> scope.launch { pager.scrollToPage(d.roundToInt()) } }; drag = null })
                        Text(drag?.let { "${it.roundToInt() + 1}" } ?: "", Modifier.widthIn(min = 36.dp).padding(horizontal = 6.dp), Color.White)
                        IconButton({ step(1) }) { Icon(painterResource(R.drawable.ic_next), "다음", tint = Color.White) }
                    }
                }
            }
        }
    }
    if (play.asked > 0) AlertDialog({ play.answer(true) }, title = { Text("이어서 볼까요?") }, text = { Text("${Play.clock(play.asked)}까지 봤습니다") },
        confirmButton = { Button({ play.answer(true) }) { Text("이어보기") } }, dismissButton = { TextButton({ play.answer(false) }) { Text("처음부터") } })
    if (ask) DeleteDialog(conn, listOf(e), { ask = false }) {
        if (video) play.close()
        if (items.size == 1) close() else items.remove(e)
    }
}

/** 아래쪽 재생 막대 */
@Composable
private fun VideoBar(play: Play, audio: Boolean, words: Boolean, showWords: () -> Unit, say: (String) -> Unit, touch: () -> Unit, step: (Int) -> Unit, lock: () -> Unit, fit: () -> Unit) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val at = drag?.toLong() ?: play.scrub ?: play.at
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(Play.clock(at), color = Color.White)
        Slider(drag ?: at.toFloat().coerceIn(0f, maxOf(1f, play.total.toFloat())), { drag = it; touch() }, Modifier.weight(1f).padding(horizontal = 12.dp), enabled = play.total > 0, valueRange = 0f..maxOf(1f, play.total.toFloat()), onValueChangeFinished = { drag?.let { play.seek(it.toLong()) }; drag = null })
        Text(Play.clock(play.total), color = Color.White)
    }
    val buttons = @Composable {
        IconButton({ play.skip(-10_000); touch() }) { Icon(painterResource(R.drawable.ic_back10), "10초 뒤로", tint = Color.White) }
        IconButton({ step(-1) }) { Icon(painterResource(R.drawable.ic_prev), "이전", tint = Color.White) }
        IconButton({ play.toggle(); touch() }, Modifier.padding(horizontal = 18.dp).size(56.dp)) { Icon(if (play.playing) painterResource(R.drawable.ic_pause) else androidx.compose.ui.graphics.vector.rememberVectorPainter(Icons.Default.PlayArrow), if (play.playing) "일시 정지" else "재생", Modifier.size(40.dp), Color.White) }
        IconButton({ step(1) }) { Icon(painterResource(R.drawable.ic_next), "다음", tint = Color.White) }
        IconButton({ play.skip(10_000); touch() }) { Icon(painterResource(R.drawable.ic_fwd10), "10초 앞으로", tint = Color.White) }
    }
    val tools = @Composable {
        if (audio && play.lyrics.isNotEmpty()) TextButton(showWords) { Text(if (words) "가사 접기" else "가사 전체") }
        val text = play.choices(C.TRACK_TYPE_TEXT)
        Picker("자막", text, touch)
        if (text.isNotEmpty()) Picker("글자 크기", TextSize.all.map { (n, v) -> Play.Choice(n, v == TextSize.get(audio)) { TextSize.set(audio, v) } }, touch)
        Picker("소리", play.choices(C.TRACK_TYPE_AUDIO).takeIf { it.size > 1 }.orEmpty(), touch)
        Picker("배속 ${"%.2f".format(play.speed).trimEnd('0').trimEnd('.')}x", listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f).map { s -> Play.Choice("${s}x", s == play.speed) { play.rate(s) } }, touch)
        val a = play.loopA; val b = play.loopB
        Picker(if (b != null) "구간 반복" else if (a != null) "구간 끝 정하기" else listOf("반복", "전체 반복", "한 파일 반복")[play.repeat] + if (audio && play.shuffle) " · 섞기" else "", buildList {
            listOf("반복 안 함", "폴더 전체 반복", "이 파일만 반복").forEachIndexed { i, n -> add(Play.Choice(n, play.repeat == i) { play.repeat(i) }) }
            if (audio) add(Play.Choice("섞어 듣기", play.shuffle) { play.shuffle(!play.shuffle) })
            add(Play.Choice("여기를 구간 시작으로" + (a?.let { " (${Play.clock(it)})" } ?: ""), a != null) { play.loop(play.player.currentPosition, null); say("구간 시작 ${Play.clock(play.player.currentPosition)}") })
            if (a != null) add(Play.Choice("여기를 구간 끝으로" + (b?.let { " (${Play.clock(it)})" } ?: ""), b != null) { val t = play.player.currentPosition; if (t < a + 1000) say("구간 끝은 시작보다 뒤여야 합니다") else { play.loop(a, t); say("${Play.clock(a)} ~ ${Play.clock(t)} 반복") } })
            if (a != null) add(Play.Choice("구간 반복 끄기", false) { play.loop(null, null) })
        }, touch)
        Picker(when (Sleep.left) { 0 -> "타이머"; Sleep.FILE -> "이 파일까지"; else -> "타이머 ${Sleep.left}분" }, buildList {
            add(Play.Choice("끄기", Sleep.left == 0) { Sleep.set(0) })
            listOf(15, 30, 45, 60, 90).forEach { m -> add(Play.Choice("${m}분 뒤 멈춤", false) { Sleep.set(m); say("${m}분 뒤에 멈춥니다") }) }
            add(Play.Choice("이 파일이 끝나면 멈춤", Sleep.left == Sleep.FILE) { Sleep.set(Sleep.FILE); say("이 파일이 끝나면 멈춥니다") })
        }, touch)
        if (!audio) TextButton(fit) { Text("비율") }
        TextButton(lock) { Text("잠금") }
    }
    // 가로로 넓으면 한 줄로 합쳐 영상을 덜 가린다
    val wide = LocalConfiguration.current.screenWidthDp
    if (wide >= 600) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (wide >= 1100) Spacer(Modifier.weight(1f)); buttons(); Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.End) { tools() }
    } else {
        Row(Modifier.fillMaxWidth(), Arrangement.Center, Alignment.CenterVertically) { buttons() }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.Center) { tools() }
    }
}

@Composable
private fun Picker(name: String, l: List<Play.Choice>, touch: () -> Unit) {
    if (l.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    // 고르는 동안 메뉴가 사라지지 않게 한다
    LaunchedEffect(open) { while (open) { touch(); delay(2000) } }
    Box {
        TextButton({ open = true }) { Text(name) }
        DropdownMenu(open, { open = false }) { l.forEach { c -> DropdownMenuItem({ Text(c.label) }, { open = false; c.pick() }, trailingIcon = { if (c.on) Icon(Icons.Default.Check, "선택됨") }) } }
    }
}

/** 두 번 탭: 왼쪽 10초 뒤로, 오른쪽 10초 앞으로, 가운데 멈춤. 위아래로 밀기: 왼쪽 밝기, 오른쪽 음량. slide 면 좌우로 밀어 앞뒤로 옮긴다. */
@OptIn(UnstableApi::class)
@Composable
private fun VideoPage(play: Play, on: Boolean, fit: Int, locked: Boolean, slide: Boolean, plain: Boolean, bar: Int, note: (String) -> Unit, show: () -> Unit, onTap: () -> Unit) {
    val act = LocalContext.current as Activity
    val tap by rememberUpdatedState(onTap); val say by rememberUpdatedState(note); val seen by rememberUpdatedState(show)
    val sound = play.entry?.takeIf { on && ViewerActivity.isAudio(it) }
    Box(Modifier.fillMaxSize().clipToBounds()
        .pointerInput(on, locked) {
            detectTapGestures(onDoubleTap = if (!on || locked) null else ({ o ->
                when { o.x < size.width * .35f -> { play.skip(-10_000); say("−10초") }; o.x > size.width * .65f -> { play.skip(10_000); say("+10초") }; else -> play.toggle() }
            })) { tap() }
        }
        .pointerInput(on, locked) {
            if (!on || locked) return@pointerInput
            val am = act.getSystemService(AudioManager::class.java); val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            var left = false; var v = 0f; var ok = false
            detectVerticalDragGestures(onDragStart = { o ->
                // 맨 위와 맨 아래는 시스템 막대를 꺼내는 자리라 비워 둔다
                ok = o.y > size.height * .08f && o.y < size.height * .92f
                left = o.x < size.width / 2
                v = if (!left) am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
                    else act.window.attributes.screenBrightness.takeIf { it >= 0 } ?: (Settings.System.getInt(act.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
            }) { c, d ->
                if (!ok) return@detectVerticalDragGestures
                c.consume(); v = (v - d / (size.height * .7f)).coerceIn(0f, 1f)
                if (left) act.window.attributes = act.window.attributes.apply { screenBrightness = v.coerceAtLeast(.01f) } else am.setStreamVolume(AudioManager.STREAM_MUSIC, (v * max).roundToInt(), 0)
                say((if (left) "밝기 " else "음량 ") + "${(v * 100).roundToInt()}%")
            }
        }
        .pointerInput(on, locked, slide) {
            if (!on || !slide || locked) return@pointerInput
            var from = 0L; var to = 0L; var x = 0f
            // 미는 동안 재생 막대를 꺼내 어디로 가는지 보여 준다
            try { detectHorizontalDragGestures(onDragStart = { from = play.player.currentPosition; to = from; x = 0f; seen() }, onDragEnd = { play.seek(to); play.scrub = null }, onDragCancel = { play.scrub = null }) { c, d ->
                c.consume(); x += d
                // 끝에서 끝까지 밀면 2분, 긴 소리는 전체의 1/5, 긴 영상은 1/20
                to = (from + (x / size.width * maxOf(120_000, play.total / if (play.entry?.let(ViewerActivity::isAudio) == true) 5 else 20)).toLong()).coerceIn(0, maxOf(0, play.total))
                play.scrub = to; seen()
                say("${Play.clock(to)}  (${if (to < from) "−" else "+"}${Play.clock(kotlin.math.abs(to - from))})")
            } } finally { play.scrub = null }
        }, Alignment.Center) {
        val art by produceState<Drawable?>(null, sound != null, play.cover) { value = play.cover?.takeIf { sound != null }?.let { b -> withContext(Dispatchers.IO) { runCatching { ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(b))) { d, i, _ -> var n = 1; while (maxOf(i.size.width, i.size.height) / n > 1600) n *= 2; d.setTargetSampleSize(n) } }.getOrNull() } } }
        val pic = (art as? BitmapDrawable)?.bitmap?.takeIf { sound != null }?.let { remember(it) { it.asImageBitmap() } }
        // 표지는 화면을 꽉 채우고, 남는 자리는 흐린 표지로 메운다. 가사가 위에 보이도록 플레이어보다 먼저 그린다.
        if (pic != null) {
            if (Build.VERSION.SDK_INT >= 31) Image(pic, null, Modifier.fillMaxSize().blur(48.dp), alpha = .4f, contentScale = ContentScale.Crop)
            Image(pic, "표지", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        var area by remember { mutableStateOf(IntSize.Zero) }
        if (on) AndroidView({ c ->
            PlayerView(c).apply {
                useController = false; artworkDisplayMode = PlayerView.ARTWORK_DISPLAY_MODE_OFF; isClickable = false; setShutterBackgroundColor(android.graphics.Color.BLACK)
                subtitleView?.setStyle(CaptionStyleCompat(android.graphics.Color.WHITE, 0, 0, CaptionStyleCompat.EDGE_TYPE_OUTLINE, android.graphics.Color.BLACK, null))
            }
        }, Modifier.fillMaxSize().onSizeChanged { area = it }, onRelease = { it.player = null }) { v ->
            v.setShutterBackgroundColor(if (sound != null) 0 else android.graphics.Color.BLACK); v.videoSurfaceView?.visibility = if (sound != null) View.GONE else View.VISIBLE
            v.player = play.player
            v.resizeMode = listOf(AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectRatioFrameLayout.RESIZE_MODE_ZOOM, AspectRatioFrameLayout.RESIZE_MODE_FILL)[fit]
            // 막대가 나와 있으면 자막을 그 위로 올린다
            val vs = play.shape; val full = area.height.toFloat()
            if (full <= 0) return@AndroidView   // 크기가 정해지면 다시 불린다
            val h = if (fit == 0 && vs.width > 0) minOf(full, area.width * vs.height / (vs.width * 1f)) else full
            // VTT 처럼 자리를 정해 둔 자막은 아래 여백을 무시하므로 자막 칸 자체를 줄이고, 글자가 같이 작아지지 않게 맞춘다
            val pad = (bar - (full - h) / 2).coerceIn(0f, h * .6f)
            val k = TextSize.get(sound != null) / 100f
            v.subtitleView?.run { visibility = if (plain) View.GONE else View.VISIBLE; setPadding(0, 0, 0, pad.roundToInt()); setApplyEmbeddedFontSizes(k == 1f); setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * k * h / (h - pad)) }
        } else CircularProgressIndicator(color = Color.DarkGray)
        if (sound != null && pic == null) Column(Modifier.align(BiasAlignment(0f, -.4f)).fillMaxWidth().padding(horizontal = 32.dp), Arrangement.spacedBy(20.dp), Alignment.CenterHorizontally) {
            Icon(painterResource(R.drawable.ic_audio), null, Modifier.size(110.dp), MaterialTheme.colorScheme.primary)
            Text(sound.name.substringBeforeLast('.'), color = Color.White, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** 가사 전체. 지금 줄을 따라가고, 줄을 누르면 거기로 옮긴다. */
@Composable
private fun Lyrics(play: Play, locked: Boolean, bar: Dp, onTap: () -> Unit) {
    val l = play.lyrics; val size = TextSize.get(true) / 100f
    val now = l.indexOfLast { it.first <= play.at + 200 }
    val state = rememberLazyListState(now.coerceAtLeast(0))
    val drag by state.interactionSource.collectIsDraggedAsState()
    var follow by remember { mutableStateOf(true) }
    val tap by rememberUpdatedState(onTap)
    // 손으로 넘겨 보는 동안에는 따라가지 않는다
    LaunchedEffect(drag) { if (drag) follow = false else if (!follow) { delay(4000); follow = true } }
    LaunchedEffect(now, follow, l) { if (follow) state.animateScrollToItem(now.coerceAtLeast(0)) }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xCC000000)).pointerInput(Unit) { detectTapGestures { tap() } }.safeDrawingPadding().padding(top = 56.dp, bottom = bar)) {
        LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(24.dp, maxHeight * .35f)) {
            itemsIndexed(l) { i, (at, text) ->
                Text(text, Modifier.fillMaxWidth().clickable(enabled = !locked) { play.seek(at); follow = true }.padding(vertical = 10.dp), if (i == now) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = .65f), (20 * size).sp, lineHeight = (28 * size).sp, textAlign = TextAlign.Center)
            }
        }
    }
}

private val gate = Semaphore(3)
private const val MAX = 4096   // 이보다 크면 화면에 못 올리는 기기가 있다

private suspend fun picture(conn: String?, e: Entry): Drawable = gate.withPermit { withContext(Dispatchers.IO) {
    val src = if (conn == null) ImageDecoder.createSource(File(e.path)) else {
        if (e.size > 150_000_000) throw Refused("너무 큰 사진입니다. 다른 앱으로 열어 보세요")
        ImageDecoder.createSource(ByteBuffer.wrap(Core.again(conn) { fs -> fs.read(e.path).use { i ->
            val o = java.io.ByteArrayOutputStream(maxOf(1024, e.size.toInt())); val b = ByteArray(1 shl 17)
            while (true) { ensureActive(); val n = i.read(b); if (n < 0) break; o.write(b, 0, n) }
            o.toByteArray()
        } }))
    }
    ImageDecoder.decodeDrawable(src) { d, info, _ -> var n = 1; while (maxOf(info.size.width, info.size.height) / n > MAX) n *= 2; d.setTargetSampleSize(n) }
} }

@Composable
private fun ImagePage(conn: String?, e: Entry, turn: Int, current: Boolean, onZoom: (Boolean) -> Unit, onTap: () -> Unit) {
    var again by remember { mutableIntStateOf(0) }
    val r by produceState<Result<Drawable>?>(null, e.path, again) {
        value = null
        value = try { Result.success(picture(conn, e)) } catch (x: CancellationException) { throw x } catch (x: Throwable) { Result.failure(x) }
    }
    val d = r?.getOrNull()
    if (d == null) return Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onTap() } }, Alignment.Center) {
        val x = r?.exceptionOrNull()
        if (x == null) CircularProgressIndicator() else Column(Modifier.padding(24.dp), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally) {
            Text(if (x is ImageDecoder.DecodeException) "읽을 수 없는 사진입니다" else Core.message(x), color = Color.LightGray)
            OutlinedButton({ again++ }) { Text("다시 시도") }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = constraints.maxWidth; val h = constraints.maxHeight; val side = turn % 2 == 1
        val iw = d.intrinsicWidth.coerceAtLeast(1); val ih = d.intrinsicHeight.coerceAtLeast(1)
        val s = minOf(w / (if (side) ih else iw).toFloat(), h / (if (side) iw else ih).toFloat())
        Zoomable(current, w, h, turn, (if (side) ih else iw) * s, (if (side) iw else ih) * s, onZoom, onTap) {
            // 돌린 사진도 원래 모양 그대로 그린 다음 돌린다
            val m = with(LocalDensity.current) { Modifier.requiredSize((iw * s).toDp(), (ih * s).toDp()) }.graphicsLayer { rotationZ = turn * 90f }
            if (d is BitmapDrawable) Image(remember(d) { d.bitmap.asImageBitmap() }, e.name, m, contentScale = ContentScale.FillBounds)
            else AndroidView({ ImageView(it) }, m) { v -> v.setImageDrawable(d); (d as? AnimatedImageDrawable)?.let { if (current) it.start() else it.stop() } }
        }
    }
}

/** 두 손가락 확대, 두 번 탭 확대, 확대 중 이동 (Gemi Viewer 와 같은 방식) */
@Composable
private fun Zoomable(current: Boolean, w: Int, h: Int, turn: Int, cw: Float, ch: Float, onZoom: (Boolean) -> Unit, onTap: () -> Unit, content: @Composable () -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var off by remember { mutableStateOf(Offset.Zero) }
    val scope = rememberCoroutineScope()
    val tap by rememberUpdatedState(onTap); val zoom by rememberUpdatedState(onZoom)
    fun clamp(o: Offset, s: Float): Offset { val x = (cw * s - w).coerceAtLeast(0f) / 2; val y = (ch * s - h).coerceAtLeast(0f) / 2; return Offset(o.x.coerceIn(-x, x), o.y.coerceIn(-y, y)) }
    fun set(s: Float, center: Offset, pan: Offset) {
        val n = s.coerceIn(1f, 8f); val c = center - Offset(w / 2f, h / 2f)
        off = clamp((off - c) * (n / scale) + c + pan, n); scale = n; zoom(n > 1.01f)
    }
    LaunchedEffect(current, turn, w, h) { scale = 1f; off = Offset.Zero; if (current) zoom(false) }
    Box(Modifier.fillMaxSize().clipToBounds()
        .pointerInput(w, h, turn) { detectTapGestures(onDoubleTap = { p -> val to = if (scale > 1.01f) 1f else 2.5f; scope.launch { animate(scale, to) { v, _ -> set(v, p, Offset.Zero) } } }) { tap() } }
        .pointerInput(w, h, turn) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                var panning = false; var moved = Offset.Zero
                do {
                    val e = awaitPointerEvent(); val pan = e.calculatePan(); val fingers = e.changes.count { it.pressed }
                    if (fingers >= 2) { set(scale * e.calculateZoom(), e.calculateCentroid(), pan); panning = true; e.changes.forEach { if (it.positionChanged()) it.consume() } }
                    else if (fingers == 1 && scale > 1.01f) {
                        moved += pan; if (!panning && moved.getDistance() > viewConfiguration.touchSlop) panning = true
                        if (panning) { off = clamp(off + pan, scale); e.changes.forEach { it.consume() } }
                    }
                } while (e.changes.any { it.pressed })
            }
        }, Alignment.Center) {
        Box(Modifier.graphicsLayer { scaleX = scale; scaleY = scale; translationX = off.x; translationY = off.y }, Alignment.Center) { content() }
    }
}
