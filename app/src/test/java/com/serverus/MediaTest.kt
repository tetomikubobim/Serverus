package com.serverus

import com.serverus.core.Media
import com.serverus.core.Subs
import com.serverus.fs.Entry
import org.junit.Assert.*
import org.junit.Test

class MediaTest {
    private fun cover(vararg n: String) = Media.cover(n.map { Entry(it, "/$it", false, 10) })?.name

    @Test fun 표지_찾기() {
        assertEquals("Cover.JPG", cover("a.jpg", "folder.png", "Cover.JPG", "1.mp3"))
        assertEquals("scan.png", cover("scan.png", "1.mp3"))
        assertNull(cover("a.jpg", "b.jpg", "1.mp3")); assertNull(cover("1.mp3", ".cover.jpg"))
        assertNull(Media.cover(listOf(Entry("cover.jpg", "/cover.jpg", true, 10), Entry("folder.jpg", "/folder.jpg", false, 0))))
    }
    @Test fun 가사를_줄로() {
        assertEquals(listOf(1500L to "가\nA", 62030L to "나"), Media.lines(Subs.lrc("[00:01.50]가\n[00:01.50]A\n[00:03]\n[01:02.03]나")!!))
        assertEquals(listOf(1000L to "안녕", 3_600_000L to "끝"), Media.lines("WEBVTT\n\n00:01.000 --> 00:02.000 align:start\n<b>안녕</b>\n\n2\n01:00:00.000 --> 01:00:01.000\n끝"))
        assertEquals(emptyList<Any>(), Media.lines("글만 있음"))
    }
}
