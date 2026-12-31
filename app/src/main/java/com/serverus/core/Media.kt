package com.serverus.core

import com.serverus.fs.Entry

/** 소리 재생에 쓰는 계산. 안드로이드에 기대지 않아 단위 시험이 된다. */
object Media {
    private val COVERS = listOf("cover", "folder", "front", "album", "albumart")
    private val IMAGES = setOf("jpg", "jpeg", "png", "webp")

    /** 폴더에 든 표지 그림. 이름이 표지다운 것이 먼저고, 없으면 그림이 하나뿐일 때 그것 */
    fun cover(l: List<Entry>): Entry? {
        val p = l.filter { !it.isDir && !it.name.startsWith(".") && it.size in 1..20_000_000 && it.name.substringAfterLast('.', "").lowercase() in IMAGES }
        return p.filter { base(it) in COVERS }.minByOrNull { COVERS.indexOf(base(it)) } ?: p.singleOrNull()
    }
    private fun base(e: Entry) = e.name.substringBeforeLast('.').lowercase()

    private val CUE = Regex("""^\s*(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})\s*-->.*""")
    private val TAG = Regex("<[^>]*>")

    /** SRT 나 VTT 를 (시작 시각, 글) 로 나눈다 */
    fun lines(text: String): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>(); var at = -1L; val s = ArrayList<String>()
        fun flush() { if (at >= 0 && s.isNotEmpty()) out.add(at to s.joinToString("\n")); at = -1; s.clear() }
        for (x in text.lines()) {
            val m = CUE.find(x)
            if (m != null) { flush(); val (h, mi, se, ms) = m.destructured; at = ((h.toLongOrNull() ?: 0) * 3600 + mi.toLong() * 60 + se.toLong()) * 1000 + ms.padEnd(3, '0').toLong() }
            else if (x.isBlank()) flush()
            else if (at >= 0) x.replace(TAG, "").trim().let { if (it.isNotEmpty()) s.add(it) }
        }
        flush()
        return out.sortedBy { it.first }
    }
}
