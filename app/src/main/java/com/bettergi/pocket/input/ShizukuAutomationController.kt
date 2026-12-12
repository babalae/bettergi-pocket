package com.bettergi.pocket.input

import android.util.Log

/**
 * Shizuku 模式的自动点击（剧情跳过、自动拾取）。
 *
 * 点击复用地图追踪的 [com.bettergi.pocket.pathing.input.PassthroughTouchClient]：注入设备只有
 * 一条触点流，两个互不相识的客户端同时注入会抢 pointerId、让系统把后一个 DOWN 当成重复按下。
 * 交给同一个客户端后，悬浮窗穿透、主线程/路线线程的切换也一并复用了。
 */
class ShizukuAutomationController(
    private val tap: (x: Int, y: Int, durationMs: Long) -> Boolean,
) : AutomationController {
    override fun execute(action: AutomationAction) {
        when (action) {
            is ClickAction -> if (!tap(action.x, action.y, action.durationMs)) {
                Log.w(TAG, "skip click, shizuku tap failed at ${action.x},${action.y}")
            }
        }
    }

    private companion object {
        const val TAG = "BetterGI.Input"
    }
}
