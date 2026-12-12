package com.bettergi.pocket.input

import android.content.Context
import android.widget.Toast
import com.bettergi.pocket.pathing.input.TouchMode

/**
 * 「自动点击」的配置入口：按当前选择的模式打开 Shizuku 或系统无障碍设置，并在屏幕下方给出提示。
 *
 * 引导页、悬浮球 GUI 的「去开启」和地图追踪的前置检查共用这一份逻辑，避免提示和行为不一致。
 */
object AutoClickSetup {
    /** 当前模式下自动点击通道是否可用。 */
    fun isConnected(context: Context, mode: TouchMode): Boolean = when (mode) {
        TouchMode.Accessibility ->
            InputAccessibilityService.health(context) == AccessibilityServiceHealth.State.CONNECTED
        TouchMode.Shizuku -> ShizukuInputManager.isReady()
    }

    /** 打开当前模式的配置页并提示如何授权；已连接时由调用方决定不响应。 */
    fun open(context: Context, mode: TouchMode) {
        when (mode) {
            TouchMode.Shizuku -> {
                // 已连接到 Shizuku 服务但没授权时直接弹授权框；否则打开 Shizuku 应用（未安装时去下载页）。
                if (ShizukuInputManager.state(context) == ShizukuInputManager.State.NO_PERMISSION) {
                    // state() 和 requestPermission() 之间 binder 可能刚好断开，请求失败就退回打开 Shizuku，
                    // 否则用户只看到 toast、授权框和配置页都没出现，等于死路。
                    if (!ShizukuInputManager.requestPermission(ShizukuInputManager.PERMISSION_REQUEST_CODE)) {
                        ShizukuInputManager.openShizuku(context)
                    }
                } else {
                    ShizukuInputManager.openShizuku(context)
                }
                toast(context, "在Shizuku中授权，才能模拟点击")
            }
            // 复用无障碍引导：toast 提示 + 跳转系统的无障碍设置页。
            TouchMode.Accessibility ->
                InputAccessibilityService.ensureEnabled(context, "请开启无障碍权限，才能模拟点击")
        }
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
