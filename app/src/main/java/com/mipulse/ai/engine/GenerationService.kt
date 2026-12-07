package com.mipulse.ai.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * 生成期间的前台保活。8 Elite 的省电策略会在锁屏后冻结后台线程，
 * 不挂前台服务时，长回答经常在中途「断气」。
 */
class GenerationService : Service() {

    private val channelId = "mipulse_gen"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1001, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "本地推理", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("澎湃智聊正在本地生成")
            .setContentText("模型全部在本机运行，可切到后台")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.mipulse.ai.STOP"

        fun start(ctx: Context): Boolean = runCatching {
                val i = Intent(ctx, GenerationService::class.java)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            }.isSuccess

        fun stop(ctx: Context) {
            runCatching {
                ctx.stopService(Intent(ctx, GenerationService::class.java))
            }
        }
    }
}
