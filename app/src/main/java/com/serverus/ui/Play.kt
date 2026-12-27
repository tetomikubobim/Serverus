package com.serverus.ui

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import com.serverus.core.BlockStream
import com.serverus.core.Core
import com.serverus.core.StreamProxy
import com.serverus.core.Subs
import com.serverus.fs.Entry
import com.serverus.fs.Paths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InterruptedIOException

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
private class Renderers(c: Context) : DefaultRenderersFactory(c) {
    override fun buildTextRenderers(c: Context, o: TextOutput, l: Looper, mode: Int, out: ArrayList<Renderer>) {
        super.buildTextRenderers(c, o, l, mode, out)
        out.filterIsInstance<TextRenderer>().forEach { it.experimentalSetLegacyDecodingEnabled(true) }
    }
}

/** 뷰어가 쓰는 영상 플레이어. 하나만 만들어 두고 넘길 때마다 다른 영상을 튼다. */
@OptIn(UnstableApi::class)
class Play(private val ctx: Context, private val conn: String?, private val folder: List<Entry>, private val scope: CoroutineScope) {
    class Choice(val label: String, val on: Boolean, val pick: () -> Unit)

    @Volatile private var stream: Pair<BlockStream, Long>? = null
    val player: ExoPlayer = ExoPlayer.Builder(ctx, Renderers(ctx).setEnableDecoderFallback(true))
        .setMediaSourceFactory(DefaultMediaSourceFactory(DataSource.Factory { Source(DefaultDataSource.Factory(ctx).createDataSource()) { stream } }).experimentalParseSubtitlesDuringExtraction(false))
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true).build()

    var entry by mutableStateOf<Entry?>(null); private set
    var error by mutableStateOf(""); private set
    var playing by mutableStateOf(false); private set
    var waiting by mutableStateOf(false); private set
    var at by mutableLongStateOf(0L)
    var total by mutableLongStateOf(0L); private set
    var speed by mutableStateOf(1f); private set
    private var tracks by mutableStateOf(Tracks.EMPTY)
    /** 잠깐 띄울 안내 */
    var onNote: (String) -> Unit = {}
    var onEnd: () -> Unit = {}
    private var job: Job? = null

    init {
        // 영상 안에 자막이 여러 개면 한국어를 먼저 고른다
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setPreferredTextLanguage("ko").build()
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, e: Player.Events) {
                playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playbackState != Player.STATE_IDLE
                waiting = p.playbackState == Player.STATE_BUFFERING
                tick()
            }
            override fun onPlaybackStateChanged(s: Int) { if (s == Player.STATE_ENDED) { save(); onEnd() } }
            override fun onPlayerError(e: PlaybackException) {
                save()
                error = when (e.errorCode) {
                    in 2000..2999 -> "영상을 읽지 못했습니다. " + (e.cause?.let(Core::message) ?: "")
                    else -> "이 형식은 재생할 수 없습니다. 다른 앱으로 열어 보세요."
                }
            }
            override fun onTracksChanged(t: Tracks) {
                tracks = t
                if (t.containsType(C.TRACK_TYPE_AUDIO) && !t.isTypeSupported(C.TRACK_TYPE_AUDIO)) onNote("이 기기에서 못 읽는 소리 형식입니다. 다른 앱으로 열어 보세요.")
                if (t.containsType(C.TRACK_TYPE_VIDEO) && !t.isTypeSupported(C.TRACK_TYPE_VIDEO)) error = "이 기기에서 못 읽는 영상 형식입니다. 다른 앱으로 열어 보세요."
            }
        })
    }

    fun tick() { at = player.currentPosition.coerceAtLeast(0); total = player.duration.takeIf { it != C.TIME_UNSET } ?: 0 }

    fun open(e: Entry) {
        close()
        entry = e; waiting = true
        job = scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { prepare(e) } }
            ensureActive()
            r.onFailure { error = Core.message(it); waiting = false }.onSuccess { (item, s) ->
                stream = s
                val from = Resume.get(conn, e.path)
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverrides().build()
                player.setMediaItem(item, from); player.prepare(); player.play()
                if (from > 0) onNote("이어서 재생 ${clock(from)}")
            }
        }
    }

    private fun prepare(e: Entry): Pair<MediaItem, Pair<BlockStream, Long>?> {
        val s = if (conn == null) null else StreamProxy.Item(conn, e).blocks?.let { it to e.size }
        val uri = when { conn == null -> Uri.fromFile(File(e.path)); s != null -> Uri.Builder().scheme("sv").authority("s").appendPath(e.name).build(); else -> Uri.parse(StreamProxy.url(conn, e)) }
        // 자막이 잘못돼도 영상은 튼다
        val subs = runCatching {
            val dir = Paths.parent(e.path)
            val near = if (folder.firstOrNull()?.let { Paths.parent(it.path) } == dir) folder else Core.again(conn) { it.list(dir) }
            val out = File(ctx.cacheDir, "subs").apply { deleteRecursively(); mkdirs() }
            Subs.match(e, near).filter { it.size in 1..20_000_000 }.take(8).flatMap { f -> runCatching { Subs.tracks(f.name, Core.again(conn) { x -> x.read(f.path).use { it.readBytes() } }) }.getOrDefault(emptyList()) }.mapIndexed { i, t ->
                val f = File(out, "$i.${t.ext}").apply { writeText(t.text) }
                MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(f)).setLabel(t.label).setId("$i")
                    .setMimeType(when (t.ext) { "ass" -> MimeTypes.TEXT_SSA; "vtt" -> MimeTypes.TEXT_VTT; else -> MimeTypes.APPLICATION_SUBRIP })
                    .setSelectionFlags(if (i == 0) C.SELECTION_FLAG_DEFAULT else 0).build()
            }
        }.getOrDefault(emptyList())
        return MediaItem.Builder().setUri(uri).setSubtitleConfigurations(subs).build() to s
    }

    fun toggle() { if (player.playbackState == Player.STATE_ENDED) player.seekTo(0); if (playing) player.pause() else player.play() }
    fun seek(to: Long) { player.seekTo(to.coerceIn(0, maxOf(0, total))); tick() }
    fun rate(s: Float) { speed = s; player.setPlaybackSpeed(s) }
    fun save() { entry?.let { if (total > 0) Resume.put(conn, it.path, player.currentPosition, total) } }

    /** 고를 수 있는 자막이나 소리. 자막은 맨 앞에 '끄기' 가 있다. */
    fun choices(type: Int): List<Choice> {
        val g = tracks.groups.filter { it.type == type }
        val off = type in player.trackSelectionParameters.disabledTrackTypes
        fun set(f: androidx.media3.common.TrackSelectionParameters.Builder.() -> Unit) { player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply(f).build() }
        val l = g.flatMap { x -> (0 until x.length).filter { x.isTrackSupported(it) }.map { x to it } }.mapIndexed { n, (x, i) ->
            val f = x.getTrackFormat(i)
            val lang = f.language?.takeIf { it != "und" }?.let { java.util.Locale.forLanguageTag(it).getDisplayLanguage(java.util.Locale.KOREAN) }
            Choice(listOfNotNull(lang, f.label).joinToString(" · ").ifEmpty { "${n + 1}번" }, !off && x.isTrackSelected(i)) { set { setTrackTypeDisabled(type, false); setOverrideForType(TrackSelectionOverride(x.mediaTrackGroup, i)) } }
        }
        return if (type != C.TRACK_TYPE_TEXT || l.isEmpty()) l else listOf(Choice("끄기", l.none { it.on }) { set { setTrackTypeDisabled(type, true) } }) + l
    }

    fun close() {
        job?.cancel(); save()
        entry = null; error = ""; at = 0; total = 0; waiting = false; tracks = Tracks.EMPTY
        player.stop(); player.clearMediaItems(); stream = null
    }
    fun release() { close(); player.release() }

    companion object { fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60) } }
}
