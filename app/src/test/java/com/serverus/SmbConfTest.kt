package com.serverus

import com.serverus.server.Config
import com.serverus.server.Share
import com.serverus.server.SmbConf
import org.junit.Assert.*
import org.junit.Test

class SmbConfTest {
    @Test fun 이름의_위험한_글자를_없앤다() {
        assertEquals("a b", SmbConf.shareName("a]b"))
        assertEquals("share", SmbConf.shareName("[]"))
        assertFalse(SmbConf.shareName("x\n[evil]").contains('\n'))
        assertEquals("삼성 USB", SmbConf.shareName("삼성 USB"))
    }

    @Test fun 겹치는_이름과_예약어() {
        val n = SmbConf.uniqueNames(listOf(Share("HDD", "/a"), Share("hdd", "/b"), Share("global", "/c"))).map { it.name }
        assertEquals(listOf("HDD", "hdd 2", "global 2"), n)
    }

    @Test fun 공유_설정() {
        val t = SmbConf.build("/r", 4450, listOf(Share("A", "/x/100%"), Share("B", "/y", true)))
        assertTrue(t.contains("smb ports = 4450"))
        assertTrue(t.contains("[A]\n  path = /x/100%%\n  read only = no"))
        assertTrue(t.contains("[B]\n  path = /y\n  read only = yes"))
    }

    @Test fun 설정_저장과_복원() {
        val c = Config(true, "me", "p\"w", 5000, false, true, listOf(Share("n", "/p", true)))
        assertEquals(c, Config.parse(c.toJson()))
        assertEquals(Config(), Config.parse("{}"))
    }
}
