package com.bettergi.pocket.input

sealed interface AutomationAction

data class ClickAction(
    val x: Int,
    val y: Int,
    val durationMs: Long = 50L,
) : AutomationAction

interface AutomationController {
    fun execute(action: AutomationAction)

    /** 服务销毁时释放控制器占用的线程等资源。 */
    fun close() = Unit
}

object NoOpAutomationController : AutomationController {
    override fun execute(action: AutomationAction) = Unit
}

interface ActionEmitter {
    fun emit(action: AutomationAction)
}
