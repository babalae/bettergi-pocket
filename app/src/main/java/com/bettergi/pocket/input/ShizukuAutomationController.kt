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
 *
 * 一次识别可能连发两个点击（先点底部跳过、再点聊天图标），队列因此会短暂积压；
 * 停止屏幕共享时必须 [pause]，否则「共享已停、识别已停，但排队的点击还会注入」。
 */
class ShizukuAutomationController(
    private val tap: (x: Int, y: Int, durationMs: Long) -> Boolean,
    private val releaseAll: () -> Boolean = { true },
) : AutomationController {
    private val thread = HandlerThread("ShizukuClick").apply { start() }
    private val handler = Handler(thread.looper)

    /** `false` 时不再执行队列里的点击；队列本身用 [pause] 清空。 */
    @Volatile
    private var accepting = true

    @Volatile
    private var closed = false

    override fun execute(action: AutomationAction) {
        if (!accepting || closed) return
        when (action) {
            is ClickAction -> handler.post {
                // 排队期间可能已经暂停，执行前再确认一次。
                if (!accepting || closed) return@post
                if (!tap(action.x, action.y, action.durationMs)) {
                    Log.w(TAG, "skip click failed at ${action.x},${action.y}")
                }
            }
        }
    }

    override fun pause() {
        if (closed) return
        accepting = false
        // 清掉还没执行的点击；正在执行的 tap 无法中断，等它结束后再补一次抬手。
        handler.removeCallbacksAndMessages(null)
        handler.post {
            if (!releaseAll()) Log.w(TAG, "暂停后释放触点失败")
        }
    }

    override fun resume() {
        if (closed) return
        accepting = true
    }

    override fun close() {
        closed = true
        accepting = false
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "BetterGI.Input"
    }
}
