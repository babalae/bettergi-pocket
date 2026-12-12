package com.bettergi.pocket.service

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 重启游戏助手：先让系统销毁旧实例（下次按新设置重建），确认旧实例退干净后再拉起。
 *
 * 不能在 `stopService` 后立刻重新启动：新的启动命令会让同一个实例继续存活，`dataSync`
 * 前台服务没有真正停下，系统会抛 `ForegroundServiceDidNotStopInTimeException` 直接杀掉应用。
 * 这里等 [TriggerForegroundService.isRunning] 变成 false（`onDestroy` 里置位）再启动。
 */
object AssistantRestart {
    private const val TAG = "BetterGI.Restart"

    /** 最长等待旧实例销毁的时间，超时后仍然尝试拉起。 */
    private const val STOP_TIMEOUT_MS = 3000L
    private const val POLL_MS = 100L

    /** 确认旧实例已退出后，再留一点余量。 */
    private const val START_DELAY_MS = 200L

    fun restart(context: Context) {
        val app = context.applicationContext
        app.stopService(Intent(app, TriggerForegroundService::class.java))
        val handler = Handler(Looper.getMainLooper())
        val deadline = System.currentTimeMillis() + STOP_TIMEOUT_MS
        val start = object : Runnable {
            override fun run() {
                if (TriggerForegroundService.isRunning() && System.currentTimeMillis() < deadline) {
                    handler.postDelayed(this, POLL_MS)
                    return
                }
                handler.postDelayed({ startService(app) }, START_DELAY_MS)
            }
        }
        handler.post(start)
    }

    private fun startService(app: Context) {
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, TriggerForegroundService::class.java).apply {
                    action = TriggerForegroundService.ACTION_START
                },
            )
        } catch (e: Exception) {
            // 切到后台时系统可能拒绝启动前台服务，用户重新打开应用即可。
            Log.w(TAG, "重启游戏助手失败", e)
        }
    }
}
