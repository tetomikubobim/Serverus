package com.serverus.server

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.system.Os
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * 내장 Samba(smbd) 를 자식 프로세스로 돌린다.
 * 실행 파일은 nativeLibraryDir 에 있고, Samba 가 기대하는 폴더 모양은 files/u 아래 심볼릭 링크로 만든다.
 */
class SmbEngine(private val ctx: Context, private val log: SvLog, private val onExit: () -> Unit) {
    // Samba 바이너리에 박힌 경로와 글자까지 같아야 한다 (tools/build_samba.py 의 NEW)
    private val root = "/data/data/com.serverus/files/u"
    private val conf = "$root/var/smb.conf"
    private val unixUser: String = (Process.myUid() / 100000).let { u -> "u${u}_a${Process.myUid() % 100000 - 10000}" }

    @Volatile private var proc: java.lang.Process? = null
    @Volatile var startedAt = 0L; private set
    val running get() = proc?.isAlive == true

    private fun command(vararg args: String) = ProcessBuilder(*args).directory(File(root)).apply {
        environment()["LD_LIBRARY_PATH"] = "$root/lib:$root/lib/samba"
        environment()["TMPDIR"] = "$root/tmp"
        environment()["HOME"] = root
    }

    private fun prepare() {
        for (d in listOf("tmp", "etc", "var/private", "var/lock", "var/state", "var/cache", "var/run", "var/ncalrpc", "var/log/samba"))
            File(root, d).mkdirs()
        Os.chmod("$root/var/private", 0b111_000_000)
        for (d in listOf("lock", "state", "cache", "run", "ncalrpc")) Os.chmod("$root/var/$d", 0b111_101_101)
        // 앱을 업데이트하면 nativeLibraryDir 가 바뀌므로 매번 링크를 확인한다
        val lib = ctx.applicationInfo.nativeLibraryDir
        ctx.assets.open("samba.txt").bufferedReader().forEachLine { line ->
            val (rel, so) = line.split('\t')
            val link = File(root, rel)
            val target = "$lib/$so"
            if (runCatching { Os.readlink(link.path) }.getOrNull() != target) {
                link.parentFile!!.mkdirs()
                link.delete()
                Os.symlink(target, link.path)
            }
        }
    }

    private fun writeConf(cfg: Config, shares: List<Share>) {
        File(conf).writeText(SmbConf.build(root, cfg.smbPort, shares))
        File("$root/var/private/users.map").writeText("$unixUser = \"${cfg.user}\"\n")
    }

    private fun setPassword(cfg: Config) {
        val p = command("$root/bin/smbpasswd", "-L", "-c", conf, "-s", "-a", unixUser).redirectErrorStream(true).start()
        p.outputStream.use { it.write("${cfg.password}\n${cfg.password}\n".toByteArray()) }
        val out = p.inputStream.bufferedReader().readText().trim()
        if (!p.waitFor(20, TimeUnit.SECONDS) || p.exitValue() != 0) error("SMB 계정 등록 실패: $out")
    }

    @Synchronized
    fun start(cfg: Config, shares: List<Share>) {
        stop()
        prepare()
        writeConf(cfg, shares)
        setPassword(cfg)
        // smbd 는 끝날 때 자기 프로세스 그룹 전체에 SIGTERM 을 보낸다. --no-process-group 을 주면 앱과 같은 그룹이라 앱까지 죽는다.
        val p = command("$root/bin/smbd", "-F", "-s", conf)
            .redirectErrorStream(true).redirectOutput(File("$root/var/smbd.out")).start()
        proc = p
        startedAt = SystemClock.elapsedRealtime()
        Thread({
            val code = p.waitFor()
            if (proc === p) {
                proc = null
                log.add("SMB 서버가 종료됨 (코드 $code) ${lastOutput()}")
                onExit()
            }
        }, "smbd-wait").apply { isDaemon = true }.start()
    }

    /** 접속을 끊지 않고 공유 목록만 다시 읽힌다 */
    @Synchronized
    fun reload(cfg: Config, shares: List<Share>) {
        writeConf(cfg, shares)
        mainPid()?.let { Process.sendSignal(it, 1) }
    }

    /** 외장하드를 뽑기 전에 그 공유를 쓰는 접속을 정리한다 */
    fun closeShare(name: String) {
        runCatching {
            command("$root/bin/smbcontrol", "-s", conf, "smbd", "close-share", name)
                .redirectErrorStream(true).redirectOutput(File("/dev/null")).start().waitFor(3, TimeUnit.SECONDS)
        }
    }

    @Synchronized
    fun stop() {
        val p = proc
        proc = null
        if (p != null) {
            // 아직 따로 떨어져 나가지 않았으면 신호가 앱으로 번지므로, 뒷정리할 틈을 주지 않고 끝낸다
            val alone = mainPid()?.let { runCatching { File("/proc/$it/stat").readText().substringAfterLast(')').trim().split(' ')[2].toInt() == it }.getOrDefault(false) } == true
            if (alone) p.destroy() else p.destroyForcibly()
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly()
        }
        // 지난번에 앱만 죽고 남은 smbd 가 포트를 잡고 있을 수 있다
        ownSambaPids().forEach { Process.sendSignal(it, 9) }
    }

    private fun mainPid(): Int? = runCatching { File("$root/var/run/smbd.pid").readText().trim().toInt() }.getOrNull()

    private fun ownSambaPids(): List<Int> = File("/proc").list().orEmpty().mapNotNull { it.toIntOrNull() }.filter { pid ->
        pid != Process.myPid() && runCatching {
            Os.stat("/proc/$pid").st_uid == Process.myUid() &&
                File("/proc/$pid/cmdline").readText().substringBefore('\u0000').let { it.startsWith("$root/") || it.startsWith("smbd") }
        }.getOrDefault(false)
    }

    /** 접속 중인 기기. smbstatus 는 루트가 필요해서, smbd 가 프로세스 이름에 적어 두는 IP 를 읽는다. */
    fun clients(): List<String> = ownSambaPids().mapNotNull { pid ->
        runCatching { CLIENT.find(File("/proc/$pid/cmdline").readText())?.groupValues?.get(1) }.getOrNull()
    }.filter { it != "127.0.0.1" }

    private fun lastOutput() = runCatching { File("$root/var/smbd.out").readLines().takeLast(2).joinToString(" / ") }.getOrDefault("")

    companion object {
        private val CLIENT = Regex("""client \[([^]]+)]""")

        /** 포트가 열렸는지만이 아니라 SMB 응답까지 실제로 오는지 확인한다 */
        fun probe(port: Int, timeoutMs: Int = 5000): Boolean = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                s.soTimeout = timeoutMs
                s.getOutputStream().write(NEGOTIATE)
                val head = ByteArray(8)
                java.io.DataInputStream(s.getInputStream()).readFully(head)
                head[4] == 0xFE.toByte() && head[5] == 'S'.code.toByte() && head[6] == 'M'.code.toByte()
            }
        }.getOrDefault(false)

        /** SMB2 NEGOTIATE (방언 2.1 하나) */
        private val NEGOTIATE: ByteArray = run {
            val b = java.nio.ByteBuffer.allocate(4 + 64 + 36 + 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put(0).put(0).put(0).put((64 + 36 + 2).toByte())
            b.put(0xFE.toByte()).put("SMB".toByteArray())
            b.putShort(64)                       // StructureSize
            b.position(4 + 14); b.putShort(1)    // Credits
            b.position(4 + 64)
            b.putShort(36).putShort(1).putShort(1).putShort(0).putInt(0)
            b.position(4 + 64 + 36); b.putShort(0x0210)
            b.array()
        }
    }
}
