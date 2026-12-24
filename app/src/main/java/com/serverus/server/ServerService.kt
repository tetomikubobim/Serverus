package com.serverus.server

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.storage.StorageManager
import com.serverus.R
import com.serverus.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap

/**
 * 서버를 계속 살려 두는 서비스 (:server 프로세스).
 *  1) smbd 가 죽으면 바로 다시 켠다   2) 응답이 없으면 다시 켠다
 *  3) 이 프로세스가 죽으면 START_STICKY 와 10분 알람이 다시 켠다
 */
class ServerService : Service() {
    private lateinit var log: SvLog
    private lateinit var smb: SmbEngine
    private lateinit var worker: Handler
    private lateinit var thread: HandlerThread
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var cfg = Config()
    @Volatile private var active = false
    @Volatile private var shares: List<Share> = emptyList()
    @Volatile private var clients: List<String> = emptyList()
    @Volatile private var error = ""
    @Volatile private var restarts = 0
    private var fails = 0
    private var http: HttpServer? = null
    private var ftp: FtpEngine? = null
    private var sftp: SftpEngine? = null
    private var dlna: Dlna? = null
    private val problems = ConcurrentHashMap<String, String>()
    private val thumbs by lazy { Thumbs(this) }
    private val nsd = ArrayList<NsdManager.RegistrationListener>()
    private var probeFails = 0
    private val nets = ConcurrentHashMap<Network, Pair<String, List<String>>>()

    override fun onCreate() {
        super.onCreate()
        log = log(this)
        thread = HandlerThread("server").apply { start() }
        worker = Handler(thread.looper)
        smb = SmbEngine(this, log) { worker.post { onSmbExit() } }
        logLastDeath()
        watchNetwork()
        watchStorage()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        val action = intent?.action
        worker.post {
            when (action) {
                ACTION_STOP -> shutdown()
                ACTION_RELOAD -> if (active) startAll("설정 변경")
                else -> {
                    if (!Config.load(filesDir).enabled) shutdown()
                    else if (!active) startAll(if (action == null) "시스템이 서비스를 되살림" else "시작")
                }
            }
        }
        return START_STICKY
    }

    private fun startAll(why: String) {
        cfg = Config.load(filesDir)
        active = true
        holdLocks(true)
        WakeReceiver.schedule(this)
        shares = currentShares()
        log.add("$why — SMB 포트 ${cfg.smbPort}, 공유 ${shares.joinToString { it.name }}")
        startSmb()
        stopOthers()
        startOthers()
        advertise()
        worker.removeCallbacks(health)
        worker.postDelayed(health, 3000)
    }

    private fun startSmb() {
        if (!active) return
        error = runCatching { smb.start(cfg, shares); "" }.getOrElse {
            log.add("SMB 시작 실패: ${it.message}")
            it.message ?: "알 수 없는 오류"
        }
        if (error.isNotEmpty()) retryLater()
        notifyState()
    }

    /** SMB 말고 나머지. 하나가 안 되어도 다른 것은 뜬다. 꺼져 있는 것만 켜므로 30초마다 불러도 된다. */
    private fun startOthers() {
        val tree = { ShareTree(shares) }
        val keys = Keys(filesDir)
        fun up(name: String, on: Boolean, running: Boolean, f: () -> Unit) {
            if (!on || running) { problems.remove(name); return }
            runCatching(f).onSuccess { problems.remove(name); log.add("$name 켜짐") }
                .onFailure { e -> val m = e.message ?: e.toString(); if (problems.put(name, m) != m) log.add("$name 시작 실패: $m") }
        }
        up("HTTP/WebDAV", cfg.http || cfg.dlna, http?.running == true) {
            http = HttpServer(cfg.httpPort, cfg.user, cfg.password, tree, { assets.open("web/index.html").readBytes() }, thumbs::get,
                { MediaScannerConnection.scanFile(this, arrayOf(it.path), null, null) }).also { h -> h.extra = { r -> dlna?.handle(r) == true }; h.start() }
        }
        up("DLNA", cfg.dlna, dlna?.running == true) { 
            // 이 잠금이 없으면 안드로이드가 검색 요청(멀티캐스트)을 걸러 버린다
            multicast = applicationContext.getSystemService(WifiManager::class.java).createMulticastLock("serverus:dlna").apply { setReferenceCounted(false); acquire() }
            dlna = Dlna(cfg.httpPort, packageName + Build.MODEL, tree).also { it.start() }
         }
        up("FTP", cfg.ftp, ftp?.running == true) { ftp = FtpEngine(cfg.ftpPort, cfg.user, cfg.password, keys, tree).also { it.start() } }
        up("SFTP", cfg.sftp, sftp?.running == true) { sftp = SftpEngine(cfg.sftpPort, cfg.user, cfg.password, keys, filesDir, tree).also { it.start() } }
    }

    private fun stopOthers() {
        dlna?.stop(); http?.stop(); ftp?.stop(); sftp?.stop()
        multicast?.release(); multicast = null
        dlna = null; http = null; ftp = null; sftp = null
        problems.clear()
    }

    /** 다른 기기의 "로컬 서버 찾기" 에 보이게 한다 */
    private fun advertise(on: Boolean = true) {
        val m = getSystemService(NsdManager::class.java)
        nsd.forEach { runCatching { m.unregisterService(it) } }
        nsd.clear()
        if (!on) return
        val l = buildList {
            add("_smb._tcp" to cfg.smbPort)
            if (cfg.http) add("_webdav._tcp" to cfg.httpPort)
            if (cfg.ftp) add("_ftp._tcp" to cfg.ftpPort)
            if (cfg.sftp) add("_sftp-ssh._tcp" to cfg.sftpPort)
        }
        for ((type, p) in l) {
            val r = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) {}
                override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
                override fun onServiceUnregistered(i: NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
            }
            runCatching { m.registerService(NsdServiceInfo().apply { serviceName = "Serverus ${Build.MODEL}"; serviceType = type; port = p }, NsdManager.PROTOCOL_DNS_SD, r); nsd.add(r) }
        }
    }

    private fun onSmbExit() {
        if (!active) return
        // 1분 넘게 잘 돌다가 죽었으면 바로 살린다
        if (SystemClock.elapsedRealtime() - smb.startedAt > 60_000) fails = 0
        retryLater()
    }

    private val restart = Runnable { restarts++; log.add("SMB 다시 시작"); startSmb() }

    private fun retryLater() {
        val wait = longArrayOf(200, 1000, 3000, 10_000, 30_000)[fails.coerceAtMost(4)]
        fails++
        worker.removeCallbacks(restart)
        worker.postDelayed(restart, wait)
    }

    private val health = object : Runnable {
        override fun run() {
            if (!active) return
            if (smb.running) {
                if (SmbEngine.probe(cfg.smbPort)) {
                    probeFails = 0
                    if (error.isNotEmpty()) error = ""
                } else if (++probeFails >= 2) {
                    probeFails = 0
                    log.add("SMB 응답 없음 → 다시 시작")
                    restarts++
                    startSmb()
                }
            }
            clients = (smb.clients() + http?.clients.orEmpty().filter { it != "127.0.0.1" }).distinct()
            startOthers()
            thumbs.trim()
            notifyState()
            worker.postDelayed(this, if (probeFails > 0) 3000 else 30_000)
        }
    }

    private fun shutdown() {
        if (active) log.add("서버 끔")
        active = false
        worker.removeCallbacksAndMessages(null)
        WakeReceiver.cancel(this)
        stopOthers()
        advertise(false)
        smb.stop()
        holdLocks(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        val dirty = active
        active = false
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) }
        runCatching { unregisterReceiver(storageReceiver) }
        // 이미 정상적으로 껐으면 다시 치우지 않는다. 바로 다시 켠 새 서비스의 smbd 까지 끄게 된다.
        worker.post { if (dirty) { stopOthers(); advertise(false); smb.stop(); holdLocks(false) }; thread.quitSafely() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder = object : IServer.Stub() {
        override fun status(): String = JSONObject()
            .put("active", active).put("smb", smb.running).put("error", error).put("restarts", restarts)
            .put("port", cfg.smbPort)
            .put("problems", JSONArray(problems.map { "${it.key}: ${it.value}" }))
            .put("upSeconds", if (smb.running) (SystemClock.elapsedRealtime() - smb.startedAt) / 1000 else 0)
            .put("addresses", JSONArray(nets.values.sortedBy { RANK.indexOf(it.first) }.flatMap { (kind, ips) -> ips.map { JSONObject().put("kind", kind).put("ip", it) } }))
            .put("shares", JSONArray(SmbConf.uniqueNames(shares).map { JSONObject().put("name", it.name).put("path", it.path) }))
            .put("clients", JSONArray(clients)).put("log", JSONArray(log.tail(80))).toString()
    }

    // ── 저장소 ──────────────────────────────────────────────

    private fun currentShares(): List<Share> = buildList {
        if (cfg.shareInternal) add(Share("Internal", Environment.getExternalStorageDirectory().path))
        if (cfg.shareExternal) for (v in getSystemService(StorageManager::class.java).storageVolumes) {
            val dir = v.directory ?: continue
            if (v.isPrimary || v.state != Environment.MEDIA_MOUNTED) continue
            add(Share(v.getDescription(this@ServerService) ?: dir.name, dir.path))
        }
        // 뽑힌 하드에 있는 폴더는 다시 꽂힐 때까지 뺀다
        addAll(cfg.extraShares.filter { File(it.path).isDirectory })
    }

    private val storageReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val path = i.data?.path ?: return
            worker.post {
                if (!active) return@post
                val old = shares
                val now = currentShares().filterNot { i.action == Intent.ACTION_MEDIA_EJECT && (it.path == path || it.path.startsWith("$path/")) }
                if (now == old) return@post
                val names = SmbConf.uniqueNames(old)
                shares = now
                smb.reload(cfg, now)
                old.forEachIndexed { k, s -> if (s !in now) { log.add("저장소 분리: ${names[k].name}"); smb.closeShare(names[k].name) } }
                now.filter { it !in old }.forEach { log.add("저장소 연결: ${it.name}") }
                notifyState()
            }
        }
    }

    private fun watchStorage() = registerReceiver(storageReceiver, IntentFilter().apply {
        addAction(Intent.ACTION_MEDIA_MOUNTED); addAction(Intent.ACTION_MEDIA_EJECT); addAction(Intent.ACTION_MEDIA_UNMOUNTED)
        addAction(Intent.ACTION_MEDIA_REMOVED); addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
        addDataScheme("file")
    })

    // ── 네트워크 ────────────────────────────────────────────
    // smbd 는 모든 주소(0.0.0.0, ::)에서 기다리므로 Wi-Fi ↔ 유선랜으로 바뀌어도 다시 켤 필요가 없다.
    // 여기서는 화면에 보여 줄 주소를 갱신하고, 바뀐 직후 응답을 한 번 확인한다.

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
            val cap = getSystemService(ConnectivityManager::class.java).getNetworkCapabilities(n)
            val kind = when {
                cap == null -> "네트워크"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "Tailscale/VPN"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "유선랜"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                else -> return
            }
            val ips = lp.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
            if (nets.put(n, kind to ips) != kind to ips) changed("$kind 연결 ${ips.joinToString()}")
        }

        override fun onLost(n: Network) { nets.remove(n)?.let { changed("${it.first} 끊김") } }
    }

    private fun changed(msg: String) {
        if (!active) return
        log.add(msg)
        worker.post { dlna?.rejoin() }
        worker.removeCallbacks(health)
        worker.postDelayed(health, 1500)
    }

    private fun watchNetwork() = getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
        NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED).build(), netCallback
    )

    // ── 절전 방지·알림 ──────────────────────────────────────

    @Suppress("DEPRECATION")
    private fun holdLocks(on: Boolean) {
        if (on) {
            if (wake == null) wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "serverus:server").apply { setReferenceCounted(false); acquire() }
            if (wifi == null) wifi = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "serverus:wifi").apply { setReferenceCounted(false); acquire() }
        } else {
            wake?.release(); wake = null
            wifi?.release(); wifi = null
        }
    }

    private fun notifyState() {
        if (active) getSystemService(NotificationManager::class.java).notify(1, notification())
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("server", "서버 상태", NotificationManager.IMPORTANCE_LOW))
        val text = when {
            !active -> "준비 중"
            error.isNotEmpty() -> error
            else -> (nets.values.flatMap { it.second }.joinToString().ifEmpty { "네트워크 없음" }) + " · 접속 ${clients.size}"
        }
        return Notification.Builder(this, "server").setSmallIcon(R.drawable.ic_stat).setOngoing(true)
            .setContentTitle(if (active) "서버 켜짐" else "Serverus").setContentText(text)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build()
    }

    /** 지난번에 왜 죽었는지 남긴다. 끊김 원인을 추측하지 않으려고. */
    private fun logLastDeath() {
        val prefs = getSharedPreferences("server", MODE_PRIVATE)
        val seen = prefs.getLong("lastExit", 0)
        val exits = getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 10)
            .filter { it.processName.endsWith(":server") && it.timestamp > seen }
        for (e in exits.sortedBy { it.timestamp })
            log.add("이전 종료: ${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(e.timestamp)} 이유=${e.reason} 상태=${e.status} 중요도=${e.importance} ${e.description ?: ""}")
        exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("lastExit", it).apply() }
    }

    companion object {
        private val RANK = listOf("유선랜", "Wi-Fi", "네트워크", "Tailscale/VPN")
        const val ACTION_ENSURE = "ensure"
        const val ACTION_STOP = "stop"
        const val ACTION_RELOAD = "reload"

        fun log(ctx: Context) = SvLog(File(ctx.filesDir, "server.log"))

        fun send(ctx: Context, action: String) {
            ctx.startForegroundService(Intent(ctx, ServerService::class.java).setAction(action))
        }
    }
}
