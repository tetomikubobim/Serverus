package com.serverus.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.serverus.R
import com.serverus.fs.Entry
import com.serverus.ui.MainActivity
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class Job(val title: String, private val work: (Job) -> Unit) : Progress {
    enum class State { WAIT, RUN, DONE, FAIL, CANCEL }
    @Volatile var state = State.WAIT
    @Volatile var total = 0L
    @Volatile var done = 0L
    @Volatile var files = 0
    @Volatile var filesDone = 0
    @Volatile var current = ""
    @Volatile var note = ""
    @Volatile var speed = 0L
    @Volatile override var cancelled = false
    private var markT = 0L; private var markB = 0L

    override fun total(bytes: Long, files: Int) { total = bytes; this.files = files }
    override fun file(name: String) { current = name; note = "" }
    override fun fileDone() { filesDone++ }
    override fun note(msg: String) { note = msg; speed = 0 }
    override fun moved(bytes: Long) {
        done += bytes
        val t = System.nanoTime()
        if (markT == 0L || bytes < 0) { markT = t; markB = done } else if (t - markT > 1_000_000_000) { speed = (done - markB) * 1_000_000_000 / (t - markT); markT = t; markB = done; note = "" }
    }

    fun run() {
        if (cancelled) { state = State.CANCEL; return }
        state = State.RUN; done = 0; filesDone = 0; note = ""; markT = 0
        state = try { work(this); State.DONE } catch (e: CancellationException) { State.CANCEL } catch (e: Throwable) { note = Core.message(e); State.FAIL }
        speed = 0
    }
}

/** 작업은 한 번에 하나씩 차례로 한다 (하드디스크는 동시에 여러 개를 하면 오히려 느리다) */
object Jobs {
    val list = CopyOnWriteArrayList<Job>()
    private val pool = Executors.newSingleThreadExecutor { Thread(it, "jobs") }
    val busy get() = list.any { it.state == Job.State.WAIT || it.state == Job.State.RUN }
    /** 끝날 때마다 늘어난다. 화면이 이걸 보고 새로 고친다. */
    val finished = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun add(title: String, work: (Job) -> Unit): Job = Job(title, work).also { list.add(it); submit(it) }
    fun retry(j: Job) { j.cancelled = false; j.state = Job.State.WAIT; submit(j) }
    private fun submit(j: Job) { WorkService.start(); pool.execute { j.run(); finished.value++ } }
    fun clear() { list.removeAll { it.state != Job.State.WAIT && it.state != Job.State.RUN } }

    fun copy(src: String?, items: List<Entry>, dst: String?, dir: String, clash: Clash, move: Boolean) =
        add((if (move) "이동: " else "복사: ") + label(items)) { j ->
            CopyEngine(Core::fs, Core::reset, j).run(src, items, dst, dir, clash, move)
            if (dst == null) scanMedia(items.map { com.serverus.fs.Paths.join(dir, it.name) })
        }

    fun label(l: List<Entry>) = l.first().name + if (l.size > 1) " 외 ${l.size - 1}개" else ""
    fun scanMedia(paths: List<String>) = MediaScannerConnection.scanFile(Core.ctx, paths.toTypedArray(), null, null)
}

/** 작업이나 스트리밍이 있는 동안 앱이 멈추지 않게 붙잡아 둔다 */
class WorkService : Service() {
    private val ui = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "serverus:work").apply { acquire() }
        wifi = applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "serverus:work").apply { acquire() }
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        startForeground(2, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        ui.removeCallbacksAndMessages(null)
        ui.post(object : Runnable {
            override fun run() {
                if (!Jobs.busy && !StreamProxy.busy) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
                getSystemService(NotificationManager::class.java).notify(2, note())
                ui.postDelayed(this, 1000)
            }
        })
        return START_NOT_STICKY
    }

    private fun note(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("work", "복사·재생", NotificationManager.IMPORTANCE_LOW))
        val j = Jobs.list.firstOrNull { it.state == Job.State.RUN }
        val b = Notification.Builder(this, "work").setSmallIcon(R.drawable.ic_stat).setOngoing(true)
            .setContentTitle(j?.title ?: "영상을 보내는 중")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        if (j != null) b.setProgress(1000, if (j.total > 0) (j.done * 1000 / j.total).toInt() else 0, j.total == 0L).setContentText(j.note.ifEmpty { j.current })
        return b.build()
    }

    override fun onDestroy() { ui.removeCallbacksAndMessages(null); wake?.release(); wifi?.release(); super.onDestroy() }
    override fun onBind(i: Intent?): IBinder? = null

    companion object { fun start() { runCatching { Core.ctx.startForegroundService(Intent(Core.ctx, WorkService::class.java)) } } }
}
