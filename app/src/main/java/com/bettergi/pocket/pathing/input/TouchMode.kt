package com.bettergi.pocket.pathing.input

/**
 * 地图追踪的触控注入方式。
 *
 * [Accessibility] 走无障碍服务（默认，兼容性最好）；[Shizuku] 以 shell 身份注入 `MotionEvent`，
 * 不需要开启无障碍服务。切换只在下次创建 `PathingController` 时生效，执行中修改设置需要重启服务。
 */
enum class TouchMode(val value: String, val label: String) {
    Accessibility("accessibility", "无障碍"),
    Shizuku("shizuku", "Shizuku");

    companion object {
        fun resolve(value: String?): TouchMode = entries.firstOrNull { it.value == value } ?: Accessibility
    }
}
