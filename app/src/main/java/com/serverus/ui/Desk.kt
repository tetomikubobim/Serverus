package com.serverus.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 파일 탭에 어떤 창이 어떤 순서로 떠 있는지. 탭을 옮겨 다녀도 남는다. 창은 0 과 1 둘이고, 평소에는 하나만 연다.
 * flip 은 새로 여는 창(보통 서버)을 왼쪽에 둘지. conns 는 창마다 보고 있는 서버로, 이 기기면 null.
 */
class Desk(flip: Boolean = false, private val keep: (Boolean) -> Unit = {}) {
    var order by mutableStateOf(listOf(0))
    var focus by mutableIntStateOf(0)
    /** 붙여 넣으려고 집어 둔 파일 */
    var clip by mutableStateOf<Clip?>(null)
    private var left = flip

    /** 옆에 창을 하나 더 열고 그 번호를 돌려준다. 서버와 이 기기는 늘 정해 둔 쪽에 온다. */
    fun add(conns: List<String?>, server: Boolean): Int {
        val old = order[0]; val new = 1 - old
        val l = if (conns[old] != null && !server) !left else left
        order = if (l) listOf(new, old) else listOf(old, new)
        focus = new
        return new
    }

    /** 서버를 열 창. 이미 그 서버가 떠 있으면 그 창, 아니면 다른 서버가 뜬 창, 둘 다 아니면 옆에 새로 연다. */
    fun place(conns: List<String?>, id: String, dual: Boolean): Int {
        if (!dual) return focus
        val i = order.firstOrNull { conns[it] == id } ?: if (order.size == 1) return add(conns, true) else if (conns[focus] != null) focus else order.firstOrNull { conns[it] != null } ?: focus
        focus = i
        return i
    }

    fun close(i: Int) { if (order.size == 2) { order = order - i; focus = order[0] } }

    /** 좌우를 바꾸고, 다음에 열 때도 그쪽에 오게 기억한다 */
    fun swap(conns: List<String?>) {
        order = order.reversed()
        val a = conns[order[0]] != null; val b = conns[order[1]] != null
        left = if (a != b) a else !left
        keep(left)
    }
}
