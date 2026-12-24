package com.serverus.server

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** 부팅·앱 업데이트·정기 알람 때 서버가 꺼져 있으면 다시 켠다 */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!Config.load(ctx.filesDir).enabled) return
        schedule(ctx)
        runCatching { ServerService.send(ctx, ServerService.ACTION_ENSURE) }
            .onFailure { ServerService.log(ctx).add("서버 다시 켜기 실패: ${it.message}") }
    }

    companion object {
        private const val EVERY = 10 * 60_000L

        private fun pending(ctx: Context) = PendingIntent.getBroadcast(
            ctx, 1, Intent(ctx, WakeReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** 프로세스가 통째로 죽었을 때를 대비한 마지막 안전장치 */
        fun schedule(ctx: Context) = ctx.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + EVERY, pending(ctx))

        fun cancel(ctx: Context) = ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx))
    }
}
