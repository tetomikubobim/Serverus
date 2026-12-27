package com.serverus.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.serverus.BuildConfig
import com.serverus.R
import com.serverus.fs.Refused
import com.serverus.ui.MainActivity
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * GitHub 릴리스에서 새 버전을 찾아 알리고, 누르면 받아서 설치 화면을 띄운다.
 * 설치하면 서버가 잠깐 끊기므로 저절로 설치하지는 않는다.
 */
object Update {
    class Release(val version: String, val notes: String, val url: String, val size: Long, val sha256: String?)
    sealed interface State { data object Idle : State; class Downloading(val part: Float) : State; data object Installing : State; class Failed(val why: String) : State }

    private const val API = "https://api.github.com/repos/tetomikubobim/Serverus/releases/latest"
    private const val JOB = 1
    private val sp by lazy { Core.ctx.getSharedPreferences("update", Context.MODE_PRIVATE) }
    private val http by lazy { OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build() }

    val current = BuildConfig.VERSION_NAME
    var latest by mutableStateOf<Release?>(null); private set
    /** 새 버전 안내 창을 띄울지 */
    var show by mutableStateOf(false)
    var state by mutableStateOf<State>(State.Idle)
    @Volatile var cancelled = false
    var auto: Boolean get() = sp.getBoolean("auto", true); set(v) { sp.edit().putBoolean("auto", v).apply(); schedule(Core.ctx) }

    private fun request(url: String, accept: String) = Request.Builder().url(url).header("Accept", accept).header("User-Agent", "Serverus").build()

    fun parse(json: String): Release? {
        val o = JSONObject(json); val a = o.getJSONArray("assets")
        val apk = (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
        return Release(o.getString("tag_name").removePrefix("v"), (if (o.isNull("body")) "" else o.optString("body")).replace("\r", ""), apk.getString("browser_download_url"), apk.getLong("size"),
            apk.optString("digest").takeIf { it.startsWith("sha256:") }?.substringAfter(':'))
    }

    fun newer(a: String, b: String): Boolean {
        fun n(s: String) = s.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val x = n(a); val y = n(b)
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }

    /** 새 버전이 있으면 돌려준다 */
    fun check(): Release? = http.newCall(request(API, "application/vnd.github+json")).execute().use { r ->
        if (!r.isSuccessful) throw Refused(if (r.code == 403 || r.code == 429) "GitHub 요청 한도를 넘었습니다. 잠시 뒤 다시 해 보세요." else "GitHub 오류 ${r.code}")
        val found = parse(r.body!!.string())?.takeIf { newer(it.version, current) }
        sp.edit().putLong("checked", System.currentTimeMillis()).putString("found", found?.version).apply { if (found == null) remove("notified") }.apply()
        latest = found
        found
    }

    /** 앱을 열었을 때. 하루 안에 확인했으면 건너뛰지만, 뒤에서 찾아 둔 새 버전이 있으면 내용을 다시 받아 온다. 실패는 알리지 않는다. */
    fun checkQuietly() {
        val found = sp.getString("found", null)?.takeIf { newer(it, current) && it != sp.getString("skip", "") }
        if (!auto || found == null && System.currentTimeMillis() - sp.getLong("checked", 0) < 24 * 3600_000L) return
        runCatching { check() }; offer()
    }
    /** 알고 있는 새 버전이 있으면 안내 창을 띄운다 */
    fun offer() { if (latest != null && latest?.version != sp.getString("skip", "")) show = true }

    /** 접속 실패 안내. 상대가 내 서버가 아니라 GitHub 이므로 주소가 아니라 인터넷을 보라고 한다. */
    fun message(e: Throwable) = if (e is java.net.UnknownHostException || e is java.net.SocketException || e is java.net.SocketTimeoutException) "GitHub 에 연결하지 못했습니다. 인터넷 연결을 확인하세요." else Core.message(e)

    /** '나중에' 를 누른 버전은 다시 저절로 뜨지 않는다. 직접 확인하면 나온다. */
    fun later() { show = false; state = State.Idle; sp.edit().putString("skip", latest?.version).apply() }

    /** 받아서 확인한 뒤 시스템 설치 화면을 띄운다 */
    fun run(c: Context, r: Release) {
        cancelled = false; state = State.Downloading(0f)
        val f = File(File(c.cacheDir, "update").apply { deleteRecursively(); mkdirs() }, "update.apk")
        val sum = MessageDigest.getInstance("SHA-256")
        http.newCall(request(r.url, "application/octet-stream")).execute().use { s ->
            if (!s.isSuccessful) throw Refused("새 버전을 받지 못했습니다 (${s.code})")
            s.body!!.byteStream().use { i -> f.outputStream().use { o ->
                val b = ByteArray(1 shl 16); var done = 0L; var shown = 0
                while (true) {
                    if (cancelled) throw Refused("취소했습니다")
                    val n = i.read(b); if (n < 0) break
                    o.write(b, 0, n); sum.update(b, 0, n); done += n
                    val p = (done * 100 / r.size.coerceAtLeast(1)).toInt(); if (p != shown) { shown = p; state = State.Downloading((p / 100f).coerceAtMost(1f)) }
                }
            } }
        }
        if (f.length() != r.size || (r.sha256 != null && sum.digest().joinToString("") { "%02x".format(it) } != r.sha256)) { f.delete(); throw Refused("받은 파일이 손상됐습니다. 다시 해 보세요.") }
        val p = c.packageManager.getPackageArchiveInfo(f.path, 0) ?: throw Refused("설치 파일을 읽을 수 없습니다")
        if (p.packageName != c.packageName) throw Refused("다른 앱의 설치 파일입니다")
        if (p.longVersionCode <= BuildConfig.VERSION_CODE) throw Refused("이미 설치된 버전입니다")
        state = State.Installing
        val installer = c.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(c.packageName); setSize(f.length()) })
        installer.openSession(id).use { s ->
            s.openWrite("apk", 0, f.length()).use { o -> f.inputStream().use { it.copyTo(o) }; s.fsync(o) }
            // 설치 결과를 시스템이 채워 넣으므로 바꿀 수 있는 것이어야 한다
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, InstallReceiver::class.java), flags).intentSender)
        }
        f.delete()
    }

    fun schedule(c: Context) {
        val js = c.getSystemService(JobScheduler::class.java)
        if (!auto) return js.cancel(JOB)
        if (js.getPendingJob(JOB) == null) js.schedule(JobInfo.Builder(JOB, ComponentName(c, UpdateJob::class.java)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPeriodic(24 * 3600_000L).setPersisted(true).build())
    }

    /** 같은 버전은 한 번만 알린다 */
    fun notify(c: Context, r: Release) {
        if (r.version == sp.getString("notified", "") || r.version == sp.getString("skip", "")) return
        val nm = c.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel("update", "새 버전 알림", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(c, 1, Intent(c, MainActivity::class.java).putExtra("update", true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(3, Notification.Builder(c, "update").setSmallIcon(R.drawable.ic_stat).setContentTitle("Serverus ${r.version}").setContentText("새 버전이 나왔습니다. 눌러서 업데이트하세요.").setContentIntent(open).setAutoCancel(true).setGroup("update").build())
        sp.edit().putString("notified", r.version).apply()
    }
}

class UpdateJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        Thread { runCatching { Update.check()?.let { Update.notify(this, it) } }; jobFinished(p, false) }.start()
        return true
    }
    override fun onStopJob(p: JobParameters) = false
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                c.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Update.state = Update.State.Idle
            PackageInstaller.STATUS_FAILURE_ABORTED -> Update.state = Update.State.Failed("설치를 취소했습니다")
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> Update.state = Update.State.Failed("서명이 다르거나 이 기기에 맞지 않는 파일입니다")
            PackageInstaller.STATUS_FAILURE_STORAGE -> Update.state = Update.State.Failed("저장 공간이 부족합니다")
            else -> Update.state = Update.State.Failed("설치하지 못했습니다")
        }
    }
}
