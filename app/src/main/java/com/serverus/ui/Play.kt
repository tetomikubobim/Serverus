package com.serverus.ui

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.serverus.R
import com.serverus.core.BlockStream
import com.serverus.core.Core
import com.serverus.core.Dac
import com.serverus.core.Media
import com.serverus.core.StreamProxy
import com.serverus.core.Subs
import com.serverus.fs.Entry
import com.serverus.fs.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InterruptedIOException
import java.nio.ByteBuffer

/** 영상을 어디까지 봤는지 */
object Resume {
    private val sp by lazy { Core.ctx.getSharedPreferences("resume", Context.MODE_PRIVATE) }
    private fun key(conn: String?, path: String) = "${conn.orEmpty()}|$path"
    fun get(conn: String?, path: String) = sp.getString(key(conn, path), null)?.substringBefore('|')?.toLongOrNull() ?: 0L
    fun put(conn: String?, path: String, at: Long, total: Long) {
        val k = key(conn, path); val e = sp.edit()
        // 거의 처음이거나 거의 끝이면 다음에는 처음부터
        if (at < 10_000 || total <= 0 || at > total - maxOf(10_000, total / 50)) e.remove(k) else e.putString(k, "$at|${System.currentTimeMillis()}")
        if (sp.all.size > 500) sp.all.entries.sortedBy { (it.value as String).substringAfter('|').toLong() }.take(100).forEach { e.remove(it.key) }
        e.apply()
    }
}

/** 폴더마다 마지막에 듣던 파일 */
object Last {
    private val sp by lazy { Core.ctx.getSharedPreferences("last", Context.MODE_PRIVATE) }
    /** 바뀌면 탐색기가 다시 읽는다 */
    var tick by mutableIntStateOf(0); private set
    private fun key(conn: String?, dir: String) = "${conn.orEmpty()}|$dir"
    fun get(conn: String?, dir: String): String? = sp.getString(key(conn, dir), null)?.substringAfter('|')
    /** e 가 null 이면 다 들은 것이라 지운다 */
    fun put(conn: String?, dir: String, e: Entry?) {
        val k = key(conn, dir); val o = sp.edit()
        if (e == null) o.remove(k) else o.putString(k, "${System.currentTimeMillis()}|${e.path}")
        if (sp.all.size > 300) sp.all.entries.sortedBy { (it.value as String).substringBefore('|').toLong() }.take(50).forEach { if (it.key != k) o.remove(it.key) }
        o.apply(); tick++
    }
}

/** 취침 타이머. 다른 파일을 틀거나 화면을 닫아도 이어지게 플레이어 밖에 둔다. */
object Sleep {
    /** 남은 분. 0 은 꺼짐, FILE 은 지금 파일이 끝날 때 */
    var left by mutableIntStateOf(0); private set
    const val FILE = -1
    private val scope = MainScope()
    private var job: Job? = null
    fun set(min: Int) {
        job?.cancel(); left = min
        if (min <= 0) return
        val end = SystemClock.elapsedRealtime() + min * 60_000L
        job = scope.launch {
            while (true) { val ms = end - SystemClock.elapsedRealtime(); if (ms <= 0) break; left = ((ms + 59_999) / 60_000).toInt(); delay(minOf(ms, 10_000)) }
            left = 0; Play.hush()
        }
    }
    /** 파일이 끝났을 때 여기서 멈춰야 하는지 */
    fun ended() = (left == FILE).also { if (it) left = 0 }
}

/** 서버의 영상은 조각 읽기(BlockStream)로, 나머지(파일, 자막)는 기본 방법으로 읽는다 */
@OptIn(UnstableApi::class)
private class Source(private val other: DataSource, private val stream: () -> Pair<BlockStream, Long>?) : DataSource {
    private var cur: BlockStream.Cursor? = null
    private var left = 0L
    private var uri: Uri? = null
    override fun addTransferListener(l: TransferListener) = other.addTransferListener(l)
    override fun open(s: DataSpec): Long {
        if (s.uri.scheme != "sv") return other.open(s)
        uri = s.uri
        val (b, size) = stream() ?: throw DataSourceException(PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        if (s.position > size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        cur = b.cursor(s.position)
        left = if (s.length == C.LENGTH_UNSET.toLong()) size - s.position else minOf(s.length, size - s.position)
        return left
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val c = cur ?: return other.read(b, off, len)
        if (len == 0) return 0
        if (left <= 0) return C.RESULT_END_OF_INPUT
        val n = try { c.read(b, off, minOf(len.toLong(), left).toInt()) } catch (_: InterruptedException) { throw InterruptedIOException() }
        if (n < 0) return C.RESULT_END_OF_INPUT
        left -= n
        return n
    }
    override fun getUri() = uri ?: other.uri
    override fun getResponseHeaders(): Map<String, List<String>> = if (cur != null) emptyMap() else other.responseHeaders
    override fun close() { val c = cur; cur = null; uri = null; if (c != null) c.close() else other.close() }
}

/**
 * 자막을 통째로 들고 있는 이전 방식으로 읽는다.
 * Media3 1.8 의 새 방식은 자막이 떠 있는 도중으로 건너뛰거나 이어보기를 하면 그 자막을 놓친다.
 */
@OptIn(UnstableApi::class)
private class Renderers(c: Context, dac: Boolean) : DefaultRenderersFactory(c) {
    // 외장 DAC 에는 24비트 이상을 줄이지 않고 보낸다. 이때는 배속을 플레이어가 못 해서 안드로이드에 맡긴다.
    init { setEnableAudioFloatOutput(dac); setEnableAudioTrackPlaybackParams(dac) }
    override fun buildTextRenderers(c: Context, o: TextOutput, l: Looper, mode: Int, out: ArrayList<Renderer>) {
        super.buildTextRenderers(c, o, l, mode, out)
        out.filterIsInstance<TextRenderer>().forEach { it.experimentalSetLegacyDecodingEnabled(true) }
    }
}

/** 소리를 트는 동안 앱을 살려 두고 재생 알림을 띄운다. 플레이어는 뷰어 화면이 갖고 있다가, 틀어 둔 채 닫으면 Play.kept 로 넘긴다. */
@OptIn(UnstableApi::class)
class PlayService : MediaSessionService() {
    override fun onCreate() { super.onCreate(); setMediaNotificationProvider(DefaultMediaNotificationProvider(this).apply { setSmallIcon(R.drawable.ic_audio) }) }
    override fun onGetSession(c: MediaSession.ControllerInfo) = now
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int { super.onStartCommand(i, flags, id); now?.let(::addSession) ?: stopSelf(); return START_NOT_STICKY }
    /** 멈춘 채로 최근 앱에서 지우면 뒤에 남겨 둔 플레이어도 치운다 */
    override fun onDestroy() { super.onDestroy(); if (Play.kept?.playing == false) Play.drop() }
    companion object { var now: MediaSession? = null }
}

/** 알림과 이어폰의 다음/이전 단추를 뷰어의 넘기기로 잇는다. 플레이어에는 늘 파일 하나만 들어 있어 스스로는 넘길 줄 모른다. */
@OptIn(UnstableApi::class)
private class Remote(p: Player, private val step: (Int) -> Unit) : ForwardingSimpleBasePlayer(p) {
    override fun getState(): State = super.getState().let { s -> s.buildUpon().setAvailableCommands(s.availableCommands.buildUpon().addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS).build()).build() }
    override fun handleSeek(i: Int, at: Long, command: Int): ListenableFuture<*> = when (command) {
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> { step(1); Futures.immediateVoidFuture() }
        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> { step(-1); Futures.immediateVoidFuture() }
        else -> super.handleSeek(i, at, command)
    }
}

/** 뷰어가 쓰는 영상·소리 플레이어. 하나만 만들어 두고 넘길 때마다 다른 영상을 튼다. */
@OptIn(UnstableApi::class)
class Play(private val ctx: Context, val conn: String?, list: List<Entry>, val folder: List<Entry>) {
    class Choice(val label: String, val on: Boolean, val pick: () -> Unit)

    private val scope = MainScope()
    /** 넘겨 볼 파일들. 소리는 화면 없이도 다음 곡으로 넘어가야 해서 플레이어가 갖고 있다. */
    val items = mutableStateListOf<Entry>().apply { addAll(list) }
    @Volatile private var stream: Pair<BlockStream, Long>? = null
    private var dac = Dac.on(ctx)
    /** DAC 을 꽂거나 빼면 새로 만들어 바뀐다 */
    var player: ExoPlayer by mutableStateOf(make()); private set
    private fun make() = ExoPlayer.Builder(ctx, Renderers(ctx, dac).setEnableDecoderFallback(true)).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000)
        .setMediaSourceFactory(DefaultMediaSourceFactory(DataSource.Factory { Source(DefaultDataSource.Factory(ctx).createDataSource()) { stream } }).experimentalParseSubtitlesDuringExtraction(false))
        .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_NETWORK).build()
    private val awake = ctx.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "serverus:next").apply { setReferenceCounted(false) }
    private var session: MediaSession? = null
    /** entry 가 플레이어에 실제로 들어갔는지. 다음 파일을 준비하는 동안 앞 파일의 위치를 새 파일 것으로 읽지 않게 한다. */
    private var ready = false
    /** 단추로 넘길 때 화면이 할 일. 영상은 화면이 넘겨야 한다. null 이면 스스로 넘긴다. */
    var onStep: ((Int) -> Unit)? = null

    var entry by mutableStateOf<Entry?>(null); private set
    var error by mutableStateOf(""); private set
    var playing by mutableStateOf(false); private set
    var waiting by mutableStateOf(false); private set
    var at by mutableLongStateOf(0L)
    /** 화면을 밀어 고르는 중인 자리 */
    var scrub by mutableStateOf<Long?>(null)
    var total by mutableLongStateOf(0L); private set
    var speed by mutableStateOf(1f); private set
    var shape: VideoSize by mutableStateOf(VideoSize.UNKNOWN); private set
    /** 소리 파일에 든 표지 그림. 없으면 폴더에 있는 표지 */
    val cover get() = inside ?: near
    private var inside by mutableStateOf<ByteArray?>(null)
    private var near by mutableStateOf<ByteArray?>(null)
    private var nearOf: Entry? = null
    /** 가사 전체: 시작 시각과 글 */
    var lyrics by mutableStateOf<List<Pair<Long, String>>>(emptyList()); private set

    var repeat by mutableIntStateOf(Core.num("repeat").coerceIn(0, 2)); private set
    var shuffle by mutableStateOf(Core.flag("shuffle", false)); private set
    /** 섞은 순서 */
    private var mix = emptyList<Entry>()
    /** 구간 반복의 시작과 끝 */
    var loopA by mutableStateOf<Long?>(null); private set
    var loopB by mutableStateOf<Long?>(null); private set
    private var loop: PlayerMessage? = null

    /** 다음에 여는 영상을 어디서 시작할지. 한 번 쓰면 ASK 로 돌아간다. */
    var begin = ASK
    /** 0 보다 크면 여기서 이어 볼지 묻는 중 */
    var asked by mutableLongStateOf(0L); private set
    /** 여는 사이에 취침 타이머가 끝나면 틀지 않는다 */
    private var hold = false
    private var tracks by mutableStateOf(Tracks.EMPTY)
    /** 잠깐 띄울 안내 */
    var onNote: (String) -> Unit = {}
    /** false 면 다음 것으로 넘어가지 말고 멈춘다 */
    var onEnd: (Boolean) -> Unit = {}
    private var job: Job? = null

    init { live.add(this); listen() }

    private fun listen() {
        // 영상 안에 자막이 여러 개면 한국어를 먼저 고른다
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setPreferredTextLanguage("ko").build()
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, e: Player.Events) {
                playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playbackState != Player.STATE_IDLE
                waiting = p.playbackState == Player.STATE_BUFFERING || entry != null && !ready && error.isEmpty()
                tick()
            }
            override fun onVideoSizeChanged(v: VideoSize) { shape = v }
            override fun onMediaMetadataChanged(m: MediaMetadata) { inside = m.artworkData }
            override fun onPlaybackStateChanged(s: Int) { if (s == Player.STATE_ENDED) ended() }
            override fun onPlayWhenReadyChanged(on: Boolean, why: Int) { if (on) asked = 0 else save() }
            override fun onPlayerError(e: PlaybackException) {
                save()
                error = when (e.errorCode) {
                    in 2000..2999 -> "파일을 읽지 못했습니다. " + (e.cause?.let(Core::message) ?: "")
                    else -> "이 형식은 재생할 수 없습니다. 다른 앱으로 열어 보세요."
                }
            }
            override fun onTracksChanged(t: Tracks) {
                tracks = t
                if (t.containsType(C.TRACK_TYPE_AUDIO) && !t.isTypeSupported(C.TRACK_TYPE_AUDIO, true)) onNote("이 기기에서 못 읽는 소리 형식입니다. 다른 앱으로 열어 보세요.")
                // 기기 사양표보다 큰 영상(4K 등)도 소프트웨어로 틀 수 있으니 막지 않는다
                if (t.containsType(C.TRACK_TYPE_VIDEO) && !t.isTypeSupported(C.TRACK_TYPE_VIDEO, true)) error = "이 기기에서 못 읽는 영상 형식입니다. 다른 앱으로 열어 보세요."
            }
        })
    }

    fun tick() { if (!ready) return; at = player.currentPosition.coerceAtLeast(0); total = player.duration.takeIf { it != C.TIME_UNSET } ?: 0 }

    /** 소리의 다음(1), 이전(-1) 파일. 화면이 꺼졌거나 닫혔어도 넘어간다. */
    fun step(d: Int) { val t = beside(d); if (t != null) open(t) else onNote(if (d > 0) "마지막입니다" else "처음입니다") }

    private fun line(): List<Entry> {
        if (!shuffle) return items
        if (mix.size != items.size) { val e = entry?.takeIf { it in items }; mix = listOfNotNull(e) + items.filter { it != e }.shuffled() }
        return mix
    }
    /** 섞기와 반복까지 따진 앞뒤 파일 */
    private fun beside(d: Int): Entry? {
        val l = line(); val t = l.indexOf(entry) + d
        if (t in l.indices) return l[t]
        if (repeat != ALL || l.isEmpty()) return null
        if (!shuffle) return l[(t + l.size) % l.size]
        mix = emptyList(); return line().let { if (d > 0) it.getOrNull(1) ?: it[0] else it.last() }
    }

    private fun ended() {
        save()
        val e = entry ?: return; val sound = ViewerActivity.isAudio(e); val a = loopA
        // 여기서 멈추면 다음에는 그다음 파일부터 듣게 한다
        fun rest(more: Boolean) { if (sound) Last.put(conn, Paths.parent(e.path), beside(1)); onEnd(more) }
        when {
            Sleep.ended() -> rest(false)
            a != null && loopB != null -> again(a)
            repeat == ONE -> again(0)
            sound && (repeat == ALL || Core.flag("autoNext", true)) -> beside(1)?.let(::open) ?: rest(true)
            else -> rest(true)
        }
    }
    fun again(from: Long) { player.seekTo(from); player.play() }

    fun repeat(n: Int) { repeat = n; Core.num("repeat", n) }
    fun shuffle(on: Boolean) { shuffle = on; mix = emptyList(); Core.flag("shuffle", false, on) }

    /** a 부터 b 까지 되풀이한다. 화면이 꺼져 있어도 되도록 플레이어에 맡긴다. */
    fun loop(a: Long?, b: Long?) {
        loop?.cancel(); loop = null; loopA = a; loopB = b
        if (a == null || b == null) return
        loop = player.createMessage { _, _ -> if (loopB == b) player.seekTo(a) }.setLooper(Looper.getMainLooper()).setPosition(b).setDeleteAfterDelivery(false).send()
        player.seekTo(a)
    }

    /** 이어 볼지 물은 것에 대한 답 */
    fun answer(resume: Boolean) { if (asked == 0L) return; asked = 0; if (!resume) player.seekTo(0); player.play() }

    /** 뷰어가 떠 있을 때 DAC 을 꽂거나 뺐으면 플레이어를 새로 만든다 */
    private fun swap() {
        if (kept === this || Dac.on(ctx) == dac) return
        save(); ready = false; dac = !dac
        val old = player; player = make(); listen(); player.setPlaybackSpeed(speed)
        session?.player = remote()
        old.release()
    }

    /** 화면은 닫혀도 소리는 계속 튼다. 끝까지 다 틀면 스스로 정리한다. */
    fun keep() { save(); onNote = {}; onStep = null; onEnd = { _ -> scope.launch { if (kept === this@Play) drop() } }; kept = this }

    fun open(e: Entry) {
        val sound = ViewerActivity.isAudio(e); val how = begin; begin = ASK; hold = false
        loop(null, null); swap()
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(if (sound) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        // 화면이 꺼진 채 다음 곡으로 넘어갈 때 플레이어를 비우면 재생 알림이 사라지고, 안드로이드가 다시 띄우지 못하게 막는다.
        // 그래서 소리끼리는 앞 곡을 멈춰만 두고 바꿔 끼운다. 준비하는 사이 기기가 잠들지 않게도 한다.
        if (sound && entry?.let(ViewerActivity::isAudio) == true) { job?.cancel(); save(); ready = false; player.pause(); error = ""; at = 0; total = 0; tracks = Tracks.EMPTY; lyrics = emptyList() } else close()
        entry = e; waiting = true
        if (sound) { awake.acquire(60_000); host(true); Last.put(conn, Paths.parent(e.path), e) } else host(false)
        job = scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { prepare(e) } }
            ensureActive()
            r.onFailure { error = Core.message(it); waiting = false }.onSuccess { (item, s, words) ->
                ready = true
                stream = s; if (sound) lyrics = words
                val saved = Resume.get(conn, e.path)
                val ask = !sound && how == ASK && saved > 0 && Core.flag("askStart", false)
                val from = if (sound || ask || how == KEEP || Core.num("start") == 0) saved else 0
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverrides().build()
                player.setMediaItem(item, from); player.prepare()
                if (ask) { player.pause(); asked = saved } else if (!hold) player.play()
                if (from > 0 && !ask) onNote("이어서 재생 ${clock(from)}")
            }
            if (awake.isHeld) awake.release()
            if (sound && r.isSuccess) art(e)
        }
    }

    /** 파일에 표지가 없으면 폴더의 그림을 쓴다. 소리가 늦게 나오지 않게 틀고 나서 찾는다. */
    private suspend fun art(e: Entry) {
        val b = withContext(Dispatchers.IO) { runCatching {
            val c = Media.cover(around(e))
            if (c == null) null else if (c == nearOf) near else picture(c).also { nearOf = c }
        }.getOrNull() }
        currentCoroutineContext().ensureActive()
        near = b; if (b == null) { nearOf = null; return }
        while (player.playbackState == Player.STATE_BUFFERING) delay(100)
        // 알림과 잠금화면에도 나오게 한다. 같은 파일이라 재생은 끊기지 않는다.
        val m = player.currentMediaItem
        if (inside == null && m != null) player.replaceMediaItem(0, m.buildUpon().setMediaMetadata(m.mediaMetadata.buildUpon().setArtworkData(b, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()).build())
    }
    private fun picture(c: Entry): ByteArray {
        val b = Core.again(conn) { x -> x.read(c.path).use { it.readBytes() } }
        if (b.size < 500_000) return b
        val p = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(b))) { d, i, _ -> d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE; var n = 1; while (maxOf(i.size.width, i.size.height) / n > 1600) n *= 2; d.setTargetSampleSize(n) }
        return ByteArrayOutputStream().also { p.compress(Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
    }
    /** 같은 폴더에 있는 파일들 */
    private fun around(e: Entry): List<Entry> { val dir = Paths.parent(e.path); return if (folder.firstOrNull()?.let { Paths.parent(it.path) } == dir) folder else Core.again(conn) { it.list(dir) } }

    private fun remote() = Remote(player) { d -> onStep?.invoke(d) ?: step(d) }
    /** 영상 화면이 보이는 동안만 이어폰과 키보드의 재생 단추를 받는다. 안 보일 때 눌러 소리만 나오는 일을 막는다. */
    fun front(on: Boolean) {
        if (on) { if (entry?.let(ViewerActivity::isVideo) == true) host(false) }
        else if (session != null && PlayService.now !== session) { session?.release(); session = null }
    }

    /** 재생 단추를 받을 세션을 만든다. 소리면 재생 알림을 맡을 서비스도 붙인다. 화면이 보일 때 불리므로 서비스를 띄울 수 있다. */
    private fun host(sound: Boolean) {
        if (session != null) return
        val back = PendingIntent.getActivity(ctx, 2, ViewerActivity.now(ctx).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(ctx, remote()).setId("play${System.nanoTime()}").setSessionActivity(back).build()
        if (!sound) return
        PlayService.now = session
        runCatching { ctx.startService(Intent(ctx, PlayService::class.java)) }
    }

    private fun prepare(e: Entry): Triple<MediaItem, Pair<BlockStream, Long>?, List<Pair<Long, String>>> {
        var words = emptyList<Pair<Long, String>>()
        val s = if (conn == null) null else StreamProxy.Item(conn, e).blocks?.let { it to e.size }
        val uri = when { conn == null -> Uri.fromFile(File(e.path)); s != null -> Uri.Builder().scheme("sv").authority("s").appendPath(e.name).build(); else -> Uri.parse(StreamProxy.url(conn, e)) }
        // 자막이 잘못돼도 영상은 튼다
        val subs = runCatching {
            val out = File(ctx.cacheDir, "subs").apply { deleteRecursively(); mkdirs() }
            Subs.match(e, around(e)).filter { it.size in 1..20_000_000 }.take(8).flatMap { f -> runCatching { Subs.tracks(f.name, Core.again(conn) { x -> x.read(f.path).use { it.readBytes() } }) }.getOrDefault(emptyList()) }.also { l -> words = l.firstNotNullOfOrNull { t -> Media.lines(t.text).ifEmpty { null } }.orEmpty() }.mapIndexed { i, t ->
                val f = File(out, "$i.${t.ext}").apply { writeText(t.text) }
                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f)).setLabel(t.label).setId("$i")
                    .setMimeType(when (t.ext) { "ass" -> MimeTypes.TEXT_SSA; "vtt" -> MimeTypes.TEXT_VTT; else -> MimeTypes.APPLICATION_SUBRIP })
                    .setSelectionFlags(if (i == 0) C.SELECTION_FLAG_DEFAULT else 0).build()
            }
        }.getOrDefault(emptyList())
        return MediaItem.Builder().setUri(uri).setMediaMetadata(MediaMetadata.Builder().setTitle(e.name.substringBeforeLast('.')).build()).setSubtitleConfigurations(subs).build().let { Triple(it, s, words) }
    }

    // 이어폰의 정지 단추로 멈췄으면 다시 준비해야 나온다
    fun toggle() { if (player.playbackState == Player.STATE_ENDED) player.seekTo(0); if (ready && player.playbackState == Player.STATE_IDLE) player.prepare(); if (playing) player.pause() else player.play() }
    // 길이를 모를 때 옮기면 처음으로 가 버린다
    fun seek(to: Long) { if (total > 0) player.seekTo(to.coerceIn(0, total)); tick() }
    fun skip(ms: Long) = seek(player.currentPosition + ms)
    fun rate(s: Float) { speed = s; player.setPlaybackSpeed(s) }
    /** 짧은 노래는 늘 처음부터 튼다 */
    fun save() { entry?.let { if (ready && total > 0 && (!ViewerActivity.isAudio(it) || total >= 600_000)) Resume.put(conn, it.path, player.currentPosition, total) } }

    /** 고를 수 있는 자막이나 소리. 자막은 맨 앞에 '끄기' 가 있다. */
    fun choices(type: Int): List<Choice> {
        val g = tracks.groups.filter { it.type == type }
        val off = type in player.trackSelectionParameters.disabledTrackTypes
        fun set(f: androidx.media3.common.TrackSelectionParameters.Builder.() -> Unit) { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply(f).build() }
        val l = g.flatMap { x -> (0 until x.length).filter { x.isTrackSupported(it, true) }.map { x to it } }.mapIndexed { n, (x, i) ->
            val f = x.getTrackFormat(i)
            val lang = f.language?.takeIf { it != "und" }?.let { java.util.Locale.forLanguageTag(it).getDisplayLanguage(java.util.Locale.KOREAN) }
            Choice(listOfNotNull(lang, f.label).joinToString(" · ").ifEmpty { "${n + 1}번" }, !off && x.isTrackSelected(i)) { set { setTrackTypeDisabled(type, false); setOverrideForType(TrackSelectionOverride(x.mediaTrackGroup, i)) } }
        }
        return if (type != C.TRACK_TYPE_TEXT || l.isEmpty()) l else listOf(Choice("끄기", l.none { it.on }) { set { setTrackTypeDisabled(type, true) } }) + l
    }

    fun close() {
        job?.cancel(); save(); ready = false; loop(null, null); asked = 0
        if (awake.isHeld) awake.release()
        inside = null; near = null; nearOf = null; lyrics = emptyList(); entry = null; error = ""; at = 0; total = 0; waiting = false; tracks = Tracks.EMPTY
        player.stop(); player.clearMediaItems(); stream = null
    }
    fun release() {
        close()
        session?.let { s -> if (PlayService.now === s) { PlayService.now = null; ctx.stopService(Intent(ctx, PlayService::class.java)) }; s.release() }
        session = null; player.release(); scope.cancel(); live.remove(this)
    }

    companion object {
        const val ALL = 1; const val ONE = 2
        /** 설정에 따라 묻기, 묻지 않고 설정대로, 늘 이어서 */
        const val ASK = 0; const val AUTO = 1; const val KEEP = 2
        private val live = LinkedHashSet<Play>()
        /** 취침 타이머가 끝나 모두 멈춘다 */
        fun hush() = live.forEach { it.hold = true; it.player.pause() }

        /** 화면을 닫은 뒤에도 뒤에서 트는 소리 */
        var kept by mutableStateOf<Play?>(null)
        fun drop() { val p = kept; kept = null; p?.release() }
        fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60) }
    }
}
