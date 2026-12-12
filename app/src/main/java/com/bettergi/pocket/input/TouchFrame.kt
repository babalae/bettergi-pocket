package com.bettergi.pocket.input

/**
 * 一次触点注入与平台无关的快照。
 *
 * 设计文档让 `ShizukuTouchClient` 直接构造 `MotionEvent`，但 `MotionEvent` 只能在 Android
 * 运行时创建，单元测试就拿不到事件内容。这里把「这一帧要注入什么」抽成纯数据：
 * 客户端只产生 [TouchFrame]，由 [ShizukuInputManager] 转成 `MotionEvent` 注入。
 * 这样触点表、多指动作和坐标都能在 JVM 单元测试里断言。
 */
data class TouchPointer(val id: Int, val x: Float, val y: Float)

/** `MotionEvent` 的 ACTION 语义；多指动作的下标由 [TouchFrame.actionIndex] 携带。 */
enum class TouchAction { Down, Up, Move, PointerDown, PointerUp }

/**
 * 一帧全量触点快照：每次注入都必须带上所有存活触点，不能只发变化的那个。
 *
 * @param actionIndex 多指动作对应的触点在 [pointers] 中的下标，单指动作忽略
 * @param downTime 本组手势第一次 DOWN 的时间，同一组手势内保持不变
 */
data class TouchFrame(
    val action: TouchAction,
    val actionIndex: Int,
    val downTime: Long,
    val eventTime: Long,
    val displayId: Int,
    val pointers: List<TouchPointer>,
) {
    init {
        require(pointers.isNotEmpty()) { "一帧至少包含一个触点" }
        require(actionIndex in pointers.indices) { "actionIndex 越界" }
    }
}

/** 触点注入通道：真机由 [ShizukuInputManager] 实现，单元测试用记录式假实现。 */
interface TouchEventInjector {
    fun inject(frame: TouchFrame): Boolean
}
