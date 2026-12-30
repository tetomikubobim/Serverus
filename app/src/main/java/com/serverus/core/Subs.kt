package com.serverus.core

import com.serverus.fs.Entry
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 자막 파일을 플레이어가 읽을 수 있는 모양으로 바꾼다. 안드로이드에 기대지 않아 단위 시험이 된다. */
object Subs {
    /** 플레이어에 넘길 자막 하나. ext 는 srt, ass, vtt 가운데 하나 */
    data class Track(val label: String, val ext: String, val text: String)

    private val EXT = setOf("srt", "smi", "ass", "ssa", "vtt", "lrc")
    private fun ext(n: String) = n.substringAfterLast('.', "").lowercase()

    /** 영상과 짝이 되는 자막. "1.mp4" 에 "10.srt" 가 붙지 않게 이름 다음 글자를 보고, 이름이 똑같은 것을 앞에 둔다. */
    fun match(video: Entry, l: List<Entry>, exts: Set<String> = EXT): List<Entry> {
        val b = video.name.substringBeforeLast('.').lowercase()
        return l.filter { e -> val n = e.name.lowercase(); !e.isDir && ext(n) in exts && n.startsWith(b) && !n[b.length].isLetterOrDigit() }.sortedBy { it.name.length }
    }

    /** 옛 한글 자막은 거의 CP949 다. UTF-8 로 틀림없이 읽히면 UTF-8 로 본다. */
    fun decode(b: ByteArray): String {
        fun at(i: Int) = b.getOrElse(i) { 0 }.toInt() and 255
        if (at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) return String(b, 3, b.size - 3, Charsets.UTF_8)
        if (at(0) == 0xFF && at(1) == 0xFE) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (at(0) == 0xFE && at(1) == 0xFF) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        return runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString() }
            .getOrElse { String(b, KOREAN) }
    }
    private val KOREAN: Charset by lazy { listOf("MS949", "x-windows-949", "windows-949", "EUC-KR").firstNotNullOf { runCatching { Charset.forName(it) }.getOrNull() } }

    fun tracks(name: String, bytes: ByteArray): List<Track> {
        val t = decode(bytes)
        return when (val x = ext(name)) {
            "smi" -> smi(t).map { (lang, srt) -> Track(if (lang.isEmpty()) name else "$lang · $name", "srt", srt) }
            "lrc" -> listOfNotNull(lrc(t)?.let { Track(name, "srt", it) })
            "ssa" -> listOf(Track(name, "ass", t))
            else -> listOf(Track(name, x, t))
        }
    }

    private val SYNC = Regex("""<SYNC\s+Start\s*=\s*"?\s*(-?\d+)[^>]*>""", RegexOption.IGNORE_CASE)
    private val P = Regex("""<P\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val CLASS = Regex("""Class\s*=\s*["']?([^\s"'>]+)""", RegexOption.IGNORE_CASE)
    private val STYLE = Regex("""\.([\w-]+)\s*\{([^}]*)\}""")
    private val NAME = Regex("""Name\s*:\s*["']?([^;"'}]+)""", RegexOption.IGNORE_CASE)
    private val BR = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val OTHER = Regex("""<(?!/?(?:b|i|u|font)\b)[^>]*>""", RegexOption.IGNORE_CASE)
    private val TAG = Regex("<[^>]*>")

    /** SMI 를 언어마다 SRT 하나로 바꾼다. SMI 에는 끝 시각이 없어서 다음 자막이 나올 때까지 띄운다. */
    fun smi(raw: String): List<Pair<String, String>> {
        val names = STYLE.findAll(raw).associate { m -> m.groupValues[1].lowercase() to (NAME.find(m.groupValues[2])?.groupValues?.get(1)?.trim() ?: m.groupValues[1]) }
        val byClass = LinkedHashMap<String, ArrayList<Pair<Long, String>>>()
        val syncs = SYNC.findAll(raw).toList()
        syncs.forEachIndexed { i, s ->
            val body = raw.substring(s.range.last + 1, syncs.getOrNull(i + 1)?.range?.first ?: raw.length).replace(Regex("(?s)<!--.*?-->"), "")
            val ps = P.findAll(body).toList()
            val parts = if (ps.isEmpty()) listOf("" to body) else ps.mapIndexed { k, p -> (CLASS.find(p.groupValues[1])?.groupValues?.get(1)?.lowercase() ?: "") to body.substring(p.range.last + 1, ps.getOrNull(k + 1)?.range?.first ?: body.length) }
            for ((c, x) in parts) byClass.getOrPut(c) { ArrayList() }.add(maxOf(0, s.groupValues[1].toLongOrNull() ?: continue) to clean(x))
        }
        return byClass.mapNotNull { (c, l) ->
            srt(l)?.let { (if (byClass.size == 1) "" else names[c] ?: c) to it }
        }
    }

    /** 시작 시각만 있는 자막을 다음 것이 나올 때까지 띄우는 SRT 로 만든다. 보여 줄 것이 없으면 null */
    private fun srt(l: List<Pair<Long, String>>): String? {
        val e = l.sortedBy { it.first }; var n = 0
        val s = buildString {
            e.forEachIndexed { i, (at, text) ->
                val end = e.getOrNull(i + 1)?.first ?: (at + 5000)
                if (text.isNotEmpty() && end > at) append("${++n}\n${time(at)} --> ${time(end)}\n$text\n\n")
            }
        }
        return if (n == 0) null else s
    }

    private val STAMP = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")
    private val OFFSET = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)

    /** 가사(LRC). 한 줄에 시각이 여러 개일 수 있고, 같은 시각의 줄(원문과 번역)은 함께 띄운다. */
    fun lrc(raw: String): String? {
        val shift = OFFSET.find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0
        val l = raw.lines().flatMap { line ->
            val text = line.replace(STAMP, "").replace(TAG, "").trim()
            STAMP.findAll(line).map { m -> val (a, b, c) = m.destructured; maxOf(0, a.toLong() * 60_000 + b.toLong() * 1000 + c.padEnd(3, '0').toLong() - shift) to text }.toList()
        }
        return srt(l.groupBy({ it.first }, { it.second }).map { (at, t) -> at to t.filter { it.isNotEmpty() }.joinToString("\n") })
    }

    private fun clean(s: String): String {
        val t = s.replace(Regex("[\r\n]+"), " ").replace(BR, "\n").replace(OTHER, "").replace("&nbsp;", " ", true).replace("&nbsp", " ", true)
        if (t.replace(TAG, "").isBlank()) return ""
        return t.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
    }
    private fun time(ms: Long) = "%02d:%02d:%02d,%03d".format(java.util.Locale.US, ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
