package com.serverus

import com.serverus.core.Subs
import com.serverus.core.Update
import com.serverus.fs.Entry
import org.junit.Assert.*
import org.junit.Test

class SubsTest {
    private val smi = """<SAMI><HEAD><STYLE TYPE="text/css"><!--
        P { margin-left:8pt; }
        .KRCC { Name:한국어; lang:ko-KR; SAMIType:CC; }
        .ENCC { Name:English; lang:en-US; }
        --></STYLE></HEAD><BODY>
        <SYNC Start=1000><P Class=KRCC>안녕<br>하세요 <font color="#ff0000">빨강</font>
        <SYNC Start=1000><P Class=ENCC>Hello
        <SYNC Start=2500><P Class=KRCC>&nbsp;
        <SYNC Start=3000><P Class=ENCC>&nbsp;
        <sync start=3661001><p class="KRCC"><span id=x>끝</span>
        </BODY></SAMI>"""

    @Test fun 언어마다_나눈다() {
        val l = Subs.smi(smi); assertEquals(listOf("한국어", "English"), l.map { it.first })
        assertEquals("1\n00:00:01,000 --> 00:00:02,500\n안녕\n하세요 <font color=\"#ff0000\">빨강</font>\n\n2\n01:01:01,001 --> 01:01:06,001\n끝\n\n", l[0].second)
        assertEquals("1\n00:00:01,000 --> 00:00:03,000\nHello\n\n", l[1].second)
    }
    @Test fun 클래스가_없어도_읽는다() { assertEquals(listOf("" to "1\n00:00:00,500 --> 00:00:05,500\n가\n\n"), Subs.smi("<SYNC Start=500>가")) }
    @Test fun 옛_한글과_유니코드() {
        for (c in listOf("MS949", "UTF-8", "UTF-16")) assertEquals(c, "똠방각하 펲시", Subs.decode("똠방각하 펲시".toByteArray(charset(c))))
        assertEquals("가", Subs.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "가".toByteArray())); assertEquals("", Subs.decode(ByteArray(0)))
        assertTrue("안녕" in Subs.tracks("a.smi", smi.toByteArray(charset("MS949")))[0].text)
    }
    @Test fun 가사() {
        assertEquals("1\n00:00:01,500 --> 00:00:03,000\n가\nA\n\n2\n00:01:02,030 --> 00:01:07,030\n가\n\n", Subs.lrc("[ti:제목]\n[00:01.50][01:02.03]가\n[00:01.50]<00:01.50>A\n[00:03]\n"))
        assertEquals("1\n00:00:01,000 --> 00:00:06,000\n나\n\n", Subs.lrc("[offset:+500]\n[00:01.5]나")); assertNull(Subs.lrc("글만 있음"))
    }
    @Test fun 짝_찾기() {
        fun e(n: String) = Entry(n, "/$n", false)
        val l = listOf("1.ko.srt", "10.srt", "1.smi", "1.txt", "12.smi", "1.mp4").map(::e)
        assertEquals(listOf("1.smi", "1.ko.srt"), Subs.match(e("1.mp4"), l).map { it.name })
    }
    @Test fun 버전_비교() {
        assertTrue(Update.newer("0.10.0", "0.9.9")); assertTrue(Update.newer("v1.0", "0.9")); assertFalse(Update.newer("0.2.0", "0.2.0")); assertFalse(Update.newer("0.1.1", "0.2.0"))
        val r = Update.parse("""{"tag_name":"v0.3.0","body":"글","assets":[{"name":"x.txt"},{"name":"S.apk","browser_download_url":"https://e/S.apk","size":5,"digest":"sha256:ab"}]}""")!!
        assertEquals(listOf("0.3.0", "https://e/S.apk", "5", "ab"), listOf(r.version, r.url, "${r.size}", r.sha256))
        assertNull(Update.parse("""{"tag_name":"v1","assets":[]}"""))
    }
}
