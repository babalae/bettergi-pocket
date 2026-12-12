package com.bettergi.pocket.pathing.input

import com.bettergi.pocket.input.TouchAction
import com.bettergi.pocket.input.TouchEventInjector
import com.bettergi.pocket.input.TouchFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 触点表与事件序列的纯逻辑测试。注入通道换成记录式假实现，因此不依赖 Android 运行时，
 * 也就不需要真机或 Robolectric 就能验证「每次事件都带全量触点」这条核心约束。
 */
class ShizukuTouchClientTest {

    private class RecordingInjector : TouchEventInjector {
        val frames = mutableListOf<TouchFrame>()
        var accept = true

        override fun inject(frame: TouchFrame): Boolean {
            frames += frame
            return accept
        }

        fun last(): TouchFrame = frames.last()
    }

    private fun newClient(injector: RecordingInjector) =
        ShizukuTouchClient(injector, displayId = { 0 }, screenWidth = { Int.MAX_VALUE })

    @Test
    fun `pad hold then button down sends pointer down with both pointers`() {
        val injector = RecordingInjector()
        val client = newClient(injector)

        assertTrue(client.padHold(100, 200))
        assertTrue(client.buttonDown("attack", 300, 400))

        val down = injector.frames[0]
        assertEquals(TouchAction.Down, down.action)
        assertEquals(1, down.pointers.size)
        assertEquals(100f, down.pointers[0].x, 0f)
        assertEquals(200f, down.pointers[0].y, 0f)

        val pointerDown = injector.last()
        assertEquals(TouchAction.PointerDown, pointerDown.action)
        // 新触点追加在末尾，actionIndex 指向它；事件必须同时带上已按住的摇杆。
        assertEquals(1, pointerDown.actionIndex)
        assertEquals(listOf(0, 1), pointerDown.pointers.map { it.id })
        assertEquals(100f, pointerDown.pointers[0].x, 0f)
        assertEquals(300f, pointerDown.pointers[1].x, 0f)
        assertEquals(400f, pointerDown.pointers[1].y, 0f)
        assertEquals(down.downTime, pointerDown.downTime)
    }

    @Test
    fun `pad hold on a new direction moves the same pointer`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(100, 200)
        injector.frames.clear()

        assertTrue(client.padHold(120, 260))

        val move = injector.last()
        assertEquals(TouchAction.Move, move.action)
        // 换方向不是重新按下，仍只有一个 pointerId。
        assertEquals(1, move.pointers.size)
        assertEquals(0, move.pointers[0].id)
        assertEquals(120f, move.pointers[0].x, 0f)
        assertEquals(260f, move.pointers[0].y, 0f)
    }

    @Test
    fun `repeated pad hold at the same point does not inject`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(100, 200)
        injector.frames.clear()

        assertTrue(client.padHold(100, 200))

        assertTrue(injector.frames.isEmpty())
    }

    @Test
    fun `drag step sends move with the full pointer snapshot`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(10, 20)
        client.dragBegin(50, 60)
        injector.frames.clear()

        // 小位移不拆帧：走路时的视角微调和原来完全一样。
        assertTrue(client.dragStep(60, 70, 80L))

        assertEquals(1, injector.frames.size)
        val move = injector.last()
        assertEquals(TouchAction.Move, move.action)
        assertEquals(2, move.pointers.size)
        assertEquals(10f, move.pointers[0].x, 0f)
        assertEquals(20f, move.pointers[0].y, 0f)
        assertEquals(60f, move.pointers[1].x, 0f)
        assertEquals(70f, move.pointers[1].y, 0f)
    }

    @Test
    fun `large drag step is split into paced moves`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.dragBegin(50, 60)
        injector.frames.clear()

        // 200 像素按 40 像素/帧拆 5 帧，最后一帧必须落在目标点。
        assertTrue(client.dragStep(250, 60, 80L))

        assertEquals(5, injector.frames.size)
        assertEquals(TouchAction.Move, injector.last().action)
        val xs = injector.frames.map { it.pointers.last().x }
        assertTrue(xs.zipWithNext().all { (a, b) -> b > a })
        assertEquals(250f, xs.last(), 0f)
    }

    @Test
    fun `release all lifts every pointer and reuses pointer id zero`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(1, 2)
        client.buttonDown("attack", 3, 4)

        assertTrue(client.releaseAll())

        // 多指不能只发一个带全部触点的 UP：先逐指 PointerUp，最后才是 Up。
        val actions = injector.frames.map { it.action }
        assertEquals(TouchAction.PointerUp, actions[actions.size - 2])
        assertEquals(TouchAction.Up, actions.last())
        assertEquals(1, injector.last().pointers.size)

        injector.frames.clear()
        assertTrue(client.padHold(5, 6))
        assertEquals(TouchAction.Down, injector.last().action)
        assertEquals(0, injector.last().pointers.single().id)
    }

    @Test
    fun `tap presses and releases one pointer`() {
        val injector = RecordingInjector()
        val client = newClient(injector)

        assertTrue(client.tap(100, 200, 1L))

        assertEquals(listOf(TouchAction.Down, TouchAction.Up), injector.frames.map { it.action })
        assertEquals(injector.frames[0].downTime, injector.frames[1].downTime)
        assertEquals(0, injector.frames[0].pointers.single().id)
    }

    @Test
    fun `pinch keeps two pointers and finishes with both lifted`() {
        val injector = RecordingInjector()
        val client = newClient(injector)

        assertTrue(client.pinch(500, 500, 100, 200, 16L))

        val frames = injector.frames
        assertEquals(TouchAction.Down, frames[0].action)
        assertEquals(TouchAction.PointerDown, frames[1].action)
        assertEquals(450f, frames[1].pointers[0].x, 0f)
        assertEquals(550f, frames[1].pointers[1].x, 0f)
        val lastMove = frames.last { it.action == TouchAction.Move }
        assertEquals(400f, lastMove.pointers[0].x, 0.5f)
        assertEquals(600f, lastMove.pointers[1].x, 0.5f)
        assertEquals(TouchAction.PointerUp, frames[frames.size - 2].action)
        assertEquals(TouchAction.Up, frames.last().action)
        assertTrue(frames.all { it.pointers.size <= 2 })
    }

    @Test
    fun `failed down leaves no local pointer`() {
        val injector = RecordingInjector().apply { accept = false }
        val client = newClient(injector)

        assertFalse(client.padHold(10, 10))

        injector.accept = true
        injector.frames.clear()
        assertTrue(client.padHold(11, 11))
        // 按下失败时本地已回滚，下一次仍是全新的 ACTION_DOWN、pointerId 0。
        assertEquals(TouchAction.Down, injector.last().action)
        assertEquals(0, injector.last().pointers.single().id)
    }

    @Test
    fun `failed release all keeps pointers and a retry lifts them`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(10, 10)
        injector.accept = false

        assertFalse(client.releaseAll())

        // 失败时不清表、也不虚报成功：空转一次仍然失败。
        assertFalse(client.releaseAll())

        injector.accept = true
        injector.frames.clear()
        assertTrue(client.releaseAll())
        assertEquals(TouchAction.Up, injector.last().action)
        assertEquals(1, injector.last().pointers.size)
        // 确认释放之后再调用就是干净成功。
        assertTrue(client.releaseAll())
        assertTrue(injector.frames.last().action == TouchAction.Up)
    }

    @Test
    fun `failed release all keeps every pointer of a multi touch gesture`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(10, 10)
        client.buttonDown("attack", 20, 20)
        injector.accept = false

        assertFalse(client.releaseAll())

        injector.accept = true
        injector.frames.clear()
        assertTrue(client.releaseAll())
        // 两根手指：先 PointerUp 再 Up，和正常释放一致。
        assertEquals(TouchAction.PointerUp, injector.frames.first().action)
        assertEquals(TouchAction.Up, injector.frames.last().action)
        assertTrue(client.releaseAll())
    }

    @Test
    fun `failed single release keeps the pointer for a later retry`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(10, 10)
        injector.accept = false

        assertFalse(client.padRelease())

        // 抬手没送出去时保留触点，下一次 releaseAll 还能把它清掉，不会产生本地追踪不到的幽灵触点。
        injector.accept = true
        injector.frames.clear()
        assertTrue(client.releaseAll())
        assertEquals(TouchAction.Up, injector.last().action)
        assertEquals(1, injector.last().pointers.size)
    }

    @Test
    fun `next press after a failed release resets the pointer table`() {
        val injector = RecordingInjector()
        val client = newClient(injector)
        client.padHold(10, 10)
        injector.accept = false
        assertFalse(client.padRelease())

        // 触点表不可信时，下一次按下先整体清一遍，再从 pointerId 0 重新开始。
        injector.accept = true
        injector.frames.clear()
        assertTrue(client.padHold(20, 20))
        assertEquals(TouchAction.Down, injector.last().action)
        assertEquals(0, injector.last().pointers.single().id)
    }

    @Test
    fun `pinch rejects spans that fall outside the screen`() {
        val injector = RecordingInjector()
        val client = ShizukuTouchClient(injector, screenWidth = { 1000 }, screenHeight = { 2000 })

        // 半径 50：左边触点到 -10、右边触点到 1030，都要拒绝。
        assertFalse(client.pinch(40, 500, 100, 100, 16L))
        assertFalse(client.pinch(980, 500, 100, 100, 16L))
        // 中心在屏幕外也要拒绝。
        assertFalse(client.pinch(500, -10, 100, 100, 16L))
        assertFalse(client.pinch(500, 2100, 100, 100, 16L))
        assertTrue(injector.frames.isEmpty())

        assertTrue(client.pinch(500, 500, 100, 100, 16L))
    }

    @Test
    fun `button up without button down succeeds`() {
        val injector = RecordingInjector()
        val client = newClient(injector)

        assertTrue(client.buttonUp("attack"))
        assertTrue(injector.frames.isEmpty())
    }
}
