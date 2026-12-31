package com.serverus

import com.serverus.ui.Desk
import org.junit.Assert.assertEquals
import org.junit.Test

class DeskTest {
    private val none = listOf<String?>(null, null)

    @Test fun 평소에는_한_창이고_서버를_열면_옆에_생긴다() {
        val d = Desk()
        assertEquals(listOf(0), d.order)
        assertEquals(1, d.place(none, "a", true)); assertEquals(listOf(0, 1), d.order); assertEquals(1, d.focus)
        // 같은 서버와 다른 서버 모두 서버 창을 다시 쓰고, 이 기기 창은 그대로 둔다
        d.focus = 0
        assertEquals(1, d.place(listOf(null, "a"), "a", true))
        d.focus = 0
        assertEquals(1, d.place(listOf(null, "a"), "b", true)); assertEquals(1, d.focus)
        d.close(1); assertEquals(listOf(0), d.order); assertEquals(0, d.focus)
        d.close(0); assertEquals("마지막 창은 닫히지 않는다", listOf(0), d.order)
    }

    @Test fun 좁은_화면에서는_보던_창에서_연다() {
        val d = Desk()
        assertEquals(0, d.place(none, "a", false)); assertEquals(listOf(0), d.order)
    }

    @Test fun 바꾼_자리를_기억한다() {
        var kept = false
        val d = Desk { kept = it }
        d.place(none, "a", true); d.swap(listOf(null, "a"))
        assertEquals(listOf(1, 0), d.order); assertEquals(true, kept); assertEquals("고른 창은 그대로", 1, d.focus)
        // 닫았다 다시 열어도, 앱을 새로 켜도 서버가 왼쪽
        d.close(1); d.place(none, "a", true); assertEquals(listOf(1, 0), d.order)
        val e = Desk(kept); e.place(none, "a", true); assertEquals(listOf(1, 0), e.order)
        // 서버 창만 남긴 뒤 이 기기 창을 열면 오른쪽
        e.close(0); e.add(listOf(null, "a"), false); assertEquals(listOf(1, 0), e.order)
        e.swap(listOf(null, "a")); assertEquals(listOf(0, 1), e.order)
        // 둘 다 이 기기일 때도 바뀐다
        val f = Desk(); f.add(none, false); f.swap(none); assertEquals(listOf(1, 0), f.order); f.swap(none); assertEquals(listOf(0, 1), f.order)
    }
}
