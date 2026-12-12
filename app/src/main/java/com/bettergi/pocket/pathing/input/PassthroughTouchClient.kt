package com.bettergi.pocket.pathing.input

import android.os.Handler
import android.os.Looper
import com.bettergi.pocket.overlay.OverlayWindowController
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 地图追踪的触控先让开挡住落点的悬浮窗，再把笔画交给底层 [TouchClient]。
 *
 * 只有「让开落点」这一步必须在主线程：`updateViewLayout` 只是提交一次遍历，标志要等下一次
 * 主线程遍历才真正生效；而注入是同步 binder 调用（Shizuku 模式 `WAIT_FOR_FINISH`），如果在
 * 主线程做，DOWN 落下时标志还没生效、命中的仍是要让开的悬浮窗，悬浮窗的触摸处理又需要主线程，
 * 于是主线程等自己 —— 直接卡死。所以这里一律「主线程改标志并等一帧，工作线程注入」。
 */
class PassthroughTouchClient(
    private val overlay: OverlayWindowController,
    private val delegate: TouchClient = AccessibilityTouchClient,
) : TouchClient {
    private val main = Handler(Looper.getMainLooper())

    /** 让开状态只在锁内维护，注入线程和主线程都会读写。 */
    private val stateLock = Any()
    private var holdArmed = false
    private var dragArmed = false
    private var lastDragX = 0
    private var lastDragY = 0
    private val armedButtons = HashSet<String>()

    /** 主线程上不能做同步注入（例如 Shizuku binder 死亡回调），必要时把释放转到这个线程。 */
    private val releaseWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PassthroughRelease").apply { isDaemon = true }
    }

    override fun padHold(x: Int, y: Int): Boolean {
        val newlyArmed = onMain { synchronized(stateLock) {
            if (!holdArmed && overlay.prepareAreaPassthrough(x, y, x, y)) {
                holdArmed = true
                true
            } else {
                false
            }
        } } ?: return false
        if (newlyArmed && !awaitPassthroughCommit()) {
            clearHold()
            return false
        }
        val ok = delegate.padHold(x, y)
        if (newlyArmed && !ok) clearHold()
        return ok
    }

    override fun padRelease(): Boolean {
        val ok = delegate.padRelease()
        clearHold()
        return ok
    }

    override fun buttonDown(id: String, x: Int, y: Int): Boolean {
        val newlyArmed = onMain { synchronized(stateLock) {
            if (id !in armedButtons && overlay.prepareAreaPassthrough(x, y, x, y)) {
                armedButtons += id
                true
            } else {
                false
            }
        } } ?: return false
        if (newlyArmed && !awaitPassthroughCommit()) {
            clearButton(id)
            return false
        }
        val ok = delegate.buttonDown(id, x, y)
        if (newlyArmed && !ok) clearButton(id)
        return ok
    }

    override fun buttonUp(id: String): Boolean {
        val ok = delegate.buttonUp(id)
        clearButton(id)
        return ok
    }

    override fun tap(x: Int, y: Int, durationMs: Long): Boolean {
        val armed = onMain { overlay.prepareAreaPassthrough(x, y, x, y) } ?: return false
        if (armed && !awaitPassthroughCommit()) {
            scheduleRestore(0L)
            return false
        }
        val ok = delegate.tap(x, y, durationMs)
        if (armed) scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        return ok
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val armed = onMain { overlay.prepareAreaPassthrough(x1, y1, x2, y2) } ?: return false
        if (armed && !awaitPassthroughCommit()) {
            scheduleRestore(0L)
            return false
        }
        val ok = delegate.swipe(x1, y1, x2, y2, durationMs)
        if (armed) scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        return ok
    }

    override fun pinch(centerX: Int, centerY: Int, startSpan: Int, endSpan: Int, durationMs: Long): Boolean {
        val radius = (maxOf(startSpan, endSpan) + 1) / 2
        val armed = onMain {
            overlay.prepareAreaPassthrough(centerX - radius, centerY, centerX + radius, centerY)
        } ?: return false
        if (armed && !awaitPassthroughCommit()) {
            scheduleRestore(0L)
            return false
        }
        val ok = delegate.pinch(centerX, centerY, startSpan, endSpan, durationMs)
        if (armed) scheduleRestore(if (ok) durationMs + RESTORE_DELAY_MS else 0L)
        return ok
    }

    override fun dragBegin(x: Int, y: Int): Boolean {
        val newlyArmed = onMain { synchronized(stateLock) {
            lastDragX = x
            lastDragY = y
            if (!dragArmed && overlay.prepareAreaPassthrough(x, y, x, y)) {
                dragArmed = true
                true
            } else {
                false
            }
        } } ?: return false
        if (newlyArmed && !awaitPassthroughCommit()) {
            clearDrag()
            return false
        }
        val ok = delegate.dragBegin(x, y)
        if (newlyArmed && !ok) clearDrag()
        return ok
    }

    override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean {
        // 沿途落点可能落到悬浮窗上，只在第一次需要时让开；拖动本身在工作线程按帧注入。
        val newlyArmed = onMain { synchronized(stateLock) {
            var armed = false
            if (!dragArmed && overlay.prepareAreaPassthrough(lastDragX, lastDragY, x, y)) {
                dragArmed = true
                armed = true
            }
            lastDragX = x
            lastDragY = y
            armed
        } } ?: return false
        if (newlyArmed && !awaitPassthroughCommit()) {
            clearDrag()
            return false
        }
        val ok = delegate.dragStep(x, y, durationMs)
        if (!ok) clearDrag()
        return ok
    }

    override fun dragEnd(): Boolean {
        val ok = delegate.dragEnd()
        val armed = synchronized(stateLock) { dragArmed.also { dragArmed = false } }
        if (armed) scheduleRestore(RESTORE_DELAY_MS)
        return ok
    }

    override fun releaseAll(): Boolean {
        // 同步注入不能占主线程：Shizuku binder 死亡回调就在主线程，转到单独线程执行。
        if (Looper.myLooper() == main.looper) {
            releaseWorker.execute { releaseAllBlocking() }
            return true
        }
        return releaseAllBlocking()
    }

    override fun releaseAllAndWait(timeoutMs: Long): Boolean {
        if (Looper.myLooper() == main.looper) return releaseAll()
        var interrupted = Thread.interrupted()
        try {
            // 不占住应用主线程；实际抬手完成后再恢复悬浮窗的触摸拦截。
            val ok = delegate.releaseAllAndWait(timeoutMs)
            interrupted = Thread.interrupted() || interrupted
            restoreHolds()
            return ok
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun releaseAllBlocking(): Boolean {
        val ok = delegate.releaseAll()
        restoreHolds()
        return ok
    }

    private fun clearHold() {
        val armed = synchronized(stateLock) { holdArmed.also { holdArmed = false } }
        if (armed) scheduleRestore(0L)
    }

    private fun clearButton(id: String) {
        val armed = synchronized(stateLock) { armedButtons.remove(id) }
        if (armed) scheduleRestore(0L)
    }

    private fun clearDrag() {
        val armed = synchronized(stateLock) { dragArmed.also { dragArmed = false } }
        if (armed) scheduleRestore(0L)
    }

    /** 把已让开的次数一次性恢复；可能从工作线程调用，恢复动作发回主线程。 */
    private fun restoreHolds() {
        val armed = synchronized(stateLock) {
            var count = armedButtons.size
            armedButtons.clear()
            if (holdArmed) {
                holdArmed = false
                count++
            }
            if (dragArmed) {
                dragArmed = false
                count++
            }
            count
        }
        if (armed > 0) main.post { repeat(armed) { overlay.restoreClickPassthrough() } }
    }

    private fun scheduleRestore(delayMs: Long) {
        if (delayMs <= 0L) {
            main.post { overlay.restoreClickPassthrough() }
        } else {
            main.postDelayed({ overlay.restoreClickPassthrough() }, delayMs)
        }
    }

    /**
     * 在主线程提交让开落点；返回 `null` 表示主线程没能在超时内执行（此时调用方直接失败）。
     * 返回值是「这次是否新让开了落点」，只有新让开时才需要等工作线程等一帧让标志生效。
     */
    private fun onMain(block: () -> Boolean): Boolean? {
        if (Looper.myLooper() == main.looper) return block()
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        if (!main.post {
                try {
                    result.set(block())
                } finally {
                    latch.countDown()
                }
            }
        ) return null
        val completed = try {
            latch.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            // 停止会中断路线线程，主线程仍会执行已提交的让开动作；把取消交回 runtime 处理。
            Thread.currentThread().interrupt()
            false
        }
        return if (completed) result.get() else null
    }

    /** 窗口标志要等下一次主线程遍历才提交给 WindowManager，工作线程先等两帧再注入。 */
    private fun awaitPassthroughCommit(): Boolean {
        if (Looper.myLooper() == main.looper) return true
        val ready = CountDownLatch(1)
        main.postDelayed({ ready.countDown() }, PASSTHROUGH_COMMIT_MS)
        return try {
            ready.await(SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private companion object {
        const val RESTORE_DELAY_MS = 40L
        const val SYNC_TIMEOUT_MS = 3000L

        /** 两帧左右，够让窗口标志随下一次遍历提交给 WindowManager。 */
        const val PASSTHROUGH_COMMIT_MS = 64L
    }
}
