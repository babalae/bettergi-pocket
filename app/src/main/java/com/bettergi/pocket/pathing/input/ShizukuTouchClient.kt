package com.bettergi.pocket.pathing.input

import android.os.SystemClock
import android.util.Log
import android.view.Display
import com.bettergi.pocket.input.ShizukuInputManager
import com.bettergi.pocket.input.TouchAction
import com.bettergi.pocket.input.TouchEventInjector
import com.bettergi.pocket.input.TouchFrame
import com.bettergi.pocket.input.TouchPointer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Shizuku 模式的触控实现：直接用 `injectInputEvent` 注入 MotionEvent，不经过 `:a11y` 进程。
 *
 * 与 [AccessibilityTouchClient] 的关键差异是触点状态由自己维护。`dispatchGesture` 每次派发都会
 * 取消上一次手势，所以要靠 `GestureComposer` 续接；注入事件没有这个约束，`ACTION_DOWN` 之后不发
 * 事件触点就一直按住。代价是**每次注入都必须携带全量触点**，只发变化的那一个会让其他触点被当成
 * 抬起。
 *
 * 触点表 [fingers] 的 key 是逻辑编号（`pad`、`drag`、按钮 id、临时手势），pointerId 从 0 开始
 * 分配并复用最小的已释放编号。所有方法都是同步的，直接跑在 `PathingWorker` 线程上。
 *
 * 失败语义：Shizuku 不可用（binder 死亡、权限被撤）时所有方法返回 `false`；[releaseAll] 仍然会
 * 清空本地触点表，避免残留状态。
 *
 * @param input 注入通道，单元测试传入记录式假实现
 * @param displayId 目标屏幕；默认屏即可（往游戏所在的虚拟屏注入试过，收益不抵复杂度，已回退）
 * @param screenWidth 屏幕宽度，用于拒绝越界的双指手势
 * @param screenHeight 屏幕高度，同样用于双指手势的边界检查
 */
class ShizukuTouchClient(
    private val input: TouchEventInjector = ShizukuInputManager,
    private val displayId: () -> Int = { Display.DEFAULT_DISPLAY },
    private val screenWidth: () -> Int = { Int.MAX_VALUE },
    private val screenHeight: () -> Int = { Int.MAX_VALUE },
) : TouchClient {
    private class Finger(val pointerId: Int, var x: Float, var y: Float)

    private val lock = Any()

    /** 逻辑触点 → 触点状态；顺序即事件里的触点顺序，新增触点追加在末尾。 */
    private val fingers = LinkedHashMap<String, Finger>()

    /** 本组手势第一次 DOWN 的时间，同一组手势内保持不变。 */
    private var downTime = 0L

    private var gestureSequence = 0

    /** 上次抬手没送到系统时置位：本地触点表与系统不一致，下一次按下前先整体清掉。 */
    private var releaseFailed = false

    override fun padHold(x: Int, y: Int): Boolean = hold(PAD_ID, x, y)

    override fun padRelease(): Boolean = release(PAD_ID)

    override fun buttonDown(id: String, x: Int, y: Int): Boolean = hold(id, x, y)

    override fun buttonUp(id: String): Boolean = release(id)

    override fun dragBegin(x: Int, y: Int): Boolean = hold(DRAG_ID, x, y)

    override fun dragEnd(): Boolean = release(DRAG_ID)

    /**
     * 更新拖动触点并注入 MOVE。
     *
     * 无障碍链路的一步是一条 [durationMs] 长的匀速笔画，系统按帧拆成多帧 MOVE；Shizuku 直接注入
     * 时如果一步只发一帧，游戏会把它当成「瞬间甩动」，惯性让视角多转一截（转向过冲）。所以位移
     * 较大时按约 40 像素/帧拆成几帧、在 [durationMs] 内均匀送出，速度曲线与无障碍笔画接近；
     * 小位移（走路时的微调）仍是一帧，行为和原来一致。
     */
    override fun dragStep(x: Int, y: Int, durationMs: Long): Boolean {
        if (x < 0 || y < 0) return false
        val from = synchronized(lock) {
            val finger = fingers[DRAG_ID] ?: return false
            finger.x to finger.y
        }
        val targetX = x.toFloat()
        val targetY = y.toFloat()
        val deltaX = targetX - from.first
        val deltaY = targetY - from.second
        // 按横纵里较大的位移判断要不要拆帧：视角是横滑，缩放滑条是纵滑。
        val distance = abs(deltaX).coerceAtLeast(abs(deltaY))
        if (distance < SMOOTH_MIN_PIXELS) {
            return synchronized(lock) {
                val finger = fingers[DRAG_ID] ?: return false
                finger.x = targetX
                finger.y = targetY
                dispatchLocked(TouchAction.Move, 0, fingers.values.toList())
            }
        }
        val frames = ceil(distance / MAX_PIXELS_PER_FRAME).toInt().coerceIn(2, MAX_SMOOTH_FRAMES)
        val frameMs = (durationMs.coerceAtLeast(1L) / frames).coerceAtLeast(MIN_FRAME_MS)
        var ok = true
        var interrupted = false
        for (frame in 1..frames) {
            if (!sleepFor(frameMs)) {
                interrupted = true
                break
            }
            val t = frame.toFloat() / frames
            if (!moveToOne(DRAG_ID, from.first + deltaX * t, from.second + deltaY * t)) {
                ok = false
                break
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return ok && !interrupted
    }

    /** 单指点按：DOWN → 按住 [durationMs] → UP，期间不打扰已按住的摇杆或按钮。 */
    override fun tap(x: Int, y: Int, durationMs: Long): Boolean {
        if (x < 0 || y < 0) return false
        val key = gestureKey("tap")
        if (!hold(key, x, y)) return false
        val held = holdFor(key, durationMs.coerceAtLeast(1L))
        val released = release(key)
        return held && released
    }

    /** 单指滑动：DOWN → 约 60 fps 插值 MOVE → UP。 */
    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) return false
        val key = gestureKey("swipe")
        if (!hold(key, x1, y1)) return false
        val duration = durationMs.coerceAtLeast(1L)
        val steps = interpolationSteps(duration)
        var ok = true
        var interrupted = false
        for (step in 1..steps) {
            if (!sleepFor(duration / steps)) {
                interrupted = true
                break
            }
            val t = step.toFloat() / steps
            if (!moveToOne(key, lerp(x1, x2, t), lerp(y1, y2, t))) {
                ok = false
                break
            }
        }
        ok = release(key) && ok
        if (interrupted) Thread.currentThread().interrupt()
        return ok && !interrupted
    }

    /** 双指开合：两根手指同时按下，插值 MOVE 到目标间距，再依次抬起。 */
    override fun pinch(
        centerX: Int,
        centerY: Int,
        startSpan: Int,
        endSpan: Int,
        durationMs: Long,
    ): Boolean {
        if (startSpan <= 0 || endSpan <= 0) return false
        val start = startSpan / 2f
        val end = endSpan / 2f
        val radius = maxOf(start, end)
        // 双指要完整落在屏幕内，否则会注入越界坐标。
        if (centerY < 0 || centerY >= screenHeight()) return false
        if (centerX - radius < 0f || centerX + radius >= screenWidth()) return false
        val leftKey = gestureKey("pinchL")
        val rightKey = gestureKey("pinchR")
        if (!hold(leftKey, (centerX - start).roundToInt(), centerY)) return false
        if (!hold(rightKey, (centerX + start).roundToInt(), centerY)) {
            release(leftKey)
            return false
        }
        val duration = durationMs.coerceAtLeast(1L)
        val steps = interpolationSteps(duration)
        var ok = true
        var interrupted = false
        for (step in 1..steps) {
            if (!sleepFor(duration / steps)) {
                interrupted = true
                break
            }
            val t = step.toFloat() / steps
            val half = lerp(start, end, t)
            if (!moveTwo(leftKey, centerX - half, rightKey, centerX + half, centerY.toFloat())) {
                ok = false
                break
            }
        }
        ok = release(rightKey) && ok
        ok = release(leftKey) && ok
        if (interrupted) Thread.currentThread().interrupt()
        return ok && !interrupted
    }

    /**
     * 抬起所有触点。
     *
     * 多指不能只发一个带全部触点的 ACTION_UP：框架要求逐指 [TouchAction.PointerUp]，最后剩下的
     * 那个才是 [TouchAction.Up]，否则部分触点会留在系统里变成幽灵触摸。
     *
     * 抬手失败时**保留未确认的触点**并返回 `false`：调用方据此知道「还没释放干净」，下一次
     * [releaseAll] 会重试。清空表会让幽灵触点从此失去追踪，[releaseAllAndWait] 也会虚报成功。
     */
    override fun releaseAll(): Boolean = synchronized(lock) {
        if (fingers.isEmpty()) {
            // 空表但之前有未确认的释放，说明系统侧可能还按着，不能报成功。
            return releaseFailed.not()
        }
        var ok = true
        while (fingers.size > 1) {
            val ordered = fingers.values.toList()
            val key = fingers.keys.last()
            val lifted = fingers[key] ?: break
            if (!dispatchLocked(TouchAction.PointerUp, ordered.indexOf(lifted), ordered)) {
                ok = false
                break
            }
            fingers.remove(key)
        }
        if (ok && fingers.size == 1) {
            val key = fingers.keys.first()
            val last = fingers.getValue(key)
            if (dispatchLocked(TouchAction.Up, 0, listOf(last))) {
                fingers.remove(key)
            } else {
                ok = false
            }
        }
        releaseFailed = !ok
        if (fingers.isEmpty()) downTime = 0L
        if (!ok) Log.w(TAG, "releaseAll 有抬手事件被系统拒绝，保留 ${fingers.size} 个未确认触点等待重试")
        ok
    }

    /** 注入事件本身就是同步的，抬手完成即返回。 */
    override fun releaseAllAndWait(timeoutMs: Long): Boolean = releaseAll()

    private fun hold(key: String, x: Int, y: Int): Boolean {
        if (x < 0 || y < 0) return false
        val fx = x.toFloat()
        val fy = y.toFloat()
        return synchronized(lock) {
            // 上一次抬手失败时本地表和系统可能已经不一致，先整体清一遍再重新按。
            if (releaseFailed) flushUnreliable()
            val existing = fingers[key]
            if (existing != null) {
                // 摇杆换方向时只是移动同一个触点，不是重新按下；重复同一落点不重复注入。
                if (existing.x == fx && existing.y == fy) return true
                existing.x = fx
                existing.y = fy
                return dispatchLocked(TouchAction.Move, 0, fingers.values.toList())
            }
            val finger = Finger(nextPointerIdLocked(), fx, fy)
            fingers[key] = finger
            val ordered = fingers.values.toList()
            val index = ordered.size - 1
            val action = if (index == 0) {
                downTime = SystemClock.uptimeMillis()
                TouchAction.Down
            } else {
                TouchAction.PointerDown
            }
            val ok = dispatchLocked(action, index, ordered)
            if (!ok) {
                // 按下没送到系统：本地也不留触点，否则后续 MOVE/UP 会指向不存在的指针。
                fingers.remove(key)
                if (fingers.isEmpty()) downTime = 0L
            }
            ok
        }
    }

    private fun release(key: String): Boolean = synchronized(lock) {
        val ordered = fingers.values.toList()
        val finger = fingers[key]
        if (finger == null) {
            // 没有按下的触点也要成功：重复抬手不算失败。
            true
        } else {
            val index = ordered.indexOf(finger)
            val action = if (ordered.size <= 1) TouchAction.Up else TouchAction.PointerUp
            // PointerUp 的事件仍要带上正在抬起的这个触点，actionIndex 指向它。
            val ok = dispatchLocked(action, index, ordered)
            if (ok) {
                fingers.remove(key)
                if (fingers.isEmpty()) downTime = 0L
            } else {
                // 抬手没送到系统：标记触点表不可信，下一次按下前先整体清掉，避免带着幽灵触点注入。
                releaseFailed = true
                Log.w(TAG, "抬手失败，触点表标记为不可信（$key，${ordered.size} 个按住）")
            }
            ok
        }
    }

    /**
     * 抬手结果不可信时尽力重试一次；`releaseFailed` 由 [releaseAll] 自己维护，这里不预先清标记。
     * 调用方必须已持有 [lock]。
     */
    private fun flushUnreliable() {
        if (fingers.isEmpty()) {
            // 没有待确认的触点就无从重试；清掉标记，避免之后每次按下都做无意义的 flush。
            releaseFailed = false
            return
        }
        releaseAll()
    }

    private fun moveToOne(key: String, x: Float, y: Float): Boolean = synchronized(lock) {
        val finger = fingers[key]
        if (finger == null) {
            false
        } else {
            finger.x = x
            finger.y = y
            dispatchLocked(TouchAction.Move, 0, fingers.values.toList())
        }
    }

    private fun moveTwo(
        firstKey: String,
        firstX: Float,
        secondKey: String,
        secondX: Float,
        y: Float,
    ): Boolean = synchronized(lock) {
        val first = fingers[firstKey]
        val second = fingers[secondKey]
        if (first == null || second == null) {
            false
        } else {
            first.x = firstX
            first.y = y
            second.x = secondX
            second.y = y
            dispatchLocked(TouchAction.Move, 0, fingers.values.toList())
        }
    }

    private fun dispatchLocked(action: TouchAction, actionIndex: Int, pointers: List<Finger>): Boolean {
        if (pointers.isEmpty()) return true
        if (downTime == 0L) downTime = SystemClock.uptimeMillis()
        return input.inject(
            TouchFrame(
                action = action,
                actionIndex = actionIndex.coerceIn(0, pointers.size - 1),
                downTime = downTime,
                eventTime = SystemClock.uptimeMillis(),
                displayId = displayId(),
                pointers = pointers.map { TouchPointer(it.pointerId, it.x, it.y) },
            ),
        )
    }

    /** 复用最小的已释放 pointerId，保持事件里的编号紧凑。 */
    private fun nextPointerIdLocked(): Int {
        val used = fingers.values.mapTo(HashSet()) { it.pointerId }
        var id = 0
        while (id in used) id++
        return id
    }

    private fun gestureKey(prefix: String): String = synchronized(lock) {
        gestureSequence += 1
        "$prefix#$gestureSequence"
    }

    /** 按住时按小片等待，触点被别人（例如 binder 死亡后的 releaseAll）清掉就提前结束。 */
    private fun holdFor(key: String, durationMs: Long): Boolean {
        val deadline = System.nanoTime() + durationMs * NANOS_PER_MILLI
        var interrupted = false
        while (true) {
            val alive = synchronized(lock) { fingers.containsKey(key) }
            if (!alive) break
            val remainingMs = (deadline - System.nanoTime()) / NANOS_PER_MILLI
            if (remainingMs <= 0) break
            if (!sleepFor(remainingMs.coerceAtMost(SLEEP_SLICE_MS))) {
                interrupted = true
                break
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return !interrupted
    }

    /** @return `false` 表示线程被中断，调用方应先抬手再退出 */
    private fun sleepFor(durationMs: Long): Boolean {
        if (durationMs <= 0) return true
        return try {
            Thread.sleep(durationMs)
            true
        } catch (_: InterruptedException) {
            false
        }
    }

    private fun interpolationSteps(durationMs: Long): Int =
        ceil(durationMs.toDouble() / FRAME_MS).toInt().coerceIn(1, MAX_INTERPOLATION_STEPS)

    private companion object {
        const val TAG = "BetterGI.Shizuku"
        const val PAD_ID = "pad"
        const val DRAG_ID = "drag"

        /** 按住点按时用来检查触点是否已被清掉的等待片长度。 */
        const val SLEEP_SLICE_MS = 20L

        /** 插值步进按 60 fps 估算。 */
        const val FRAME_MS = 16L
        const val MAX_INTERPOLATION_STEPS = 60
        const val NANOS_PER_MILLI = 1_000_000L

        /** 拖动一步的平滑参数：小于这个位移不拆帧，单帧最多这个像素数。 */
        const val SMOOTH_MIN_PIXELS = 24.0f
        const val MAX_PIXELS_PER_FRAME = 40.0f
        const val MAX_SMOOTH_FRAMES = 5
        const val MIN_FRAME_MS = 8L

        fun lerp(from: Float, to: Float, t: Float): Float = from + (to - from) * t

        /** 手指起点终点都用整型像素时用这个重载。 */
        fun lerp(from: Int, to: Int, t: Float): Float = from + (to - from) * t
    }
}
