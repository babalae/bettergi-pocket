package com.bettergi.pocket.input

import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * Shizuku 模式的自动点击（剧情跳过、自动拾取）。
 *
 * 点击复用地图追踪的触摸客户端（有地图追踪时）或自己的一份注入客户端（story 变体）：
 * 注入设备只有一条触点流，两个互不相识的客户端同时注入会抢 pointerId、让系统把后一个 DOWN
 * 当成重复按下。点击在独立线程上串行执行，识别线程不会被按住的时长挡住。
 */
class ShizukuAutomationController(
    private val tap: (x: Int, y: Int, durationMs: Long) -> Boolean,
) : AutomationController {
    private val thread = HandlerThread("ShizukuClick").apply { start() }
    private val handler = Handler(thread.looper)

    override fun execute(action: AutomationAction) {
        when (action) {
            is ClickAction -> handler.post {
                if (!tap(action.x, action.y, action.durationMs)) {
                    Log.w(TAG, "skip click failed at ${action.x},${action.y}")
                }
            }
        }
    }

    override fun close() {
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "BetterGI.Input"
    }
}
