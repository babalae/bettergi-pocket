package com.bettergi.pocket.input

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.bettergi.pocket.overlay.OverlayWindowController

class AccessibilityAutomationController(
    private val overlayController: OverlayWindowController,
) : AutomationController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val restorePassthrough = Runnable { overlayController.restoreClickPassthrough() }

    /** `false` 时不再派发新的点击（停止屏幕共享后队列里可能还有）。 */
    @Volatile
    private var accepting = true

    override fun execute(action: AutomationAction) {
        if (!accepting) return
        when (action) {
            is ClickAction -> executeClick(action)
        }
    }

    override fun pause() {
        // 不清主线程队列：里面还排着恢复悬浮窗穿透的任务，清掉会让悬浮窗一直处于可穿透状态。
        accepting = false
    }

    override fun resume() {
        accepting = true
    }

    private fun executeClick(action: ClickAction) {
        if (!InputAccessibilityService.isConnected()) {
            Log.w(TAG, "skip click, accessibility service is not connected")
            return
        }
        mainHandler.post {
            // 排队期间可能已经暂停，派发前再确认一次。
            if (!accepting) return@post
            val needPassthrough = overlayController.prepareClickPassthrough(action.x, action.y)
            val dispatched = InputAccessibilityService.click(action.x, action.y, action.durationMs)
            if (!dispatched) {
                if (needPassthrough) {
                    overlayController.restoreClickPassthrough()
                }
                Log.w(TAG, "dispatchGesture failed at ${action.x},${action.y}")
                return@post
            }
            if (needPassthrough) {
                mainHandler.removeCallbacks(restorePassthrough)
                mainHandler.postDelayed(restorePassthrough, action.durationMs + RESTORE_TOUCH_DELAY_MS)
            }
        }
    }

    private companion object {
        const val TAG = "BetterGI.Input"
        const val RESTORE_TOUCH_DELAY_MS = 40L
    }
}
