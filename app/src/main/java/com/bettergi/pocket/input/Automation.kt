package com.bettergi.pocket.input

sealed interface AutomationAction

data class ClickAction(
    val x: Int,
    val y: Int,
    val durationMs: Long = 50L,
) : AutomationAction

interface AutomationController {
    fun execute(action: AutomationAction)

    /** 停止屏幕共享等场景下暂停：丢弃还没执行的点击，不再注入。 */
    fun pause() = Unit

    /** 恢复执行（屏幕共享重新开始）。 */
    fun resume() = Unit

    /** 服务销毁时释放控制器占用的线程等资源。 */
    fun close() = Unit
}

object NoOpAutomationController : AutomationController {
    override fun execute(action: AutomationAction) = Unit
}

interface ActionEmitter {
    fun emit(action: AutomationAction)
}
