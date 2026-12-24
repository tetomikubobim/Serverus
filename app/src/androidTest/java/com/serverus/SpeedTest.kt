package com.serverus

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.serverus.fs.*
import com.serverus.server.Config
import org.junit.Test
import org.junit.runner.RunWith

/** 이 기기 안에서 서버 ↔ 접속 최고 속도 (네트워크 제외). 서버가 켜져 있어야 한다. */
@RunWith(AndroidJUnit4::class)
class SpeedTest {
    private val pin = CertPin({ null }) { _, _ -> }
    @Test fun 읽기() {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext; val c = Config.load(ctx.filesDir)
        val host = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("host", "127.0.0.1")
        com.serverus.server.ServerService.send(ctx, "ensure"); Thread.sleep(4000)
        val b = ByteArray(1 shl 20)
        for ((n, f) in listOf<Pair<String, () -> Vfs>>("SMB" to { SmbFs(host, c.smbPort, c.user, c.password) }, "WebDAV" to { DavFs("http://$host:${c.httpPort}", c.user, c.password, pin) }, "SFTP" to { SftpFs(host, c.sftpPort, c.user, c.password, pin) }, "FTP" to { FtpFs(host, c.ftpPort, c.user, c.password, false, pin) }))
            runCatching { f().use { fs -> val t = System.nanoTime(); var s = 0L; fs.read("/Internal/Download/ServerusTest/rand300.bin").use { i -> while (s < 60_000_000) { val k = i.read(b); if (k < 0) break; s += k } }; Log.i("SVSPEED", "$n 읽기 %.1f MB/s".format(s * 1e3 / (System.nanoTime() - t))) } }.onFailure { Log.i("SVSPEED", "$n 실패 $it") }
    }
}
