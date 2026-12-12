package com.bettergi.pocket.pathing.input

import android.content.Context

/**
 * 自动点击模式（无障碍 / Shizuku）的本地存储。
 *
 * 键沿用 `pathing_settings` 里的 `touchMode`，供 PathingController 的构造、引导页和悬浮球 GUI
 * 共用同一份设置，避免在多处各写一份。不经过 [com.bettergi.pocket.pathing.settings.PathingSettingsRepository]，
 * 因为那个仓库读取设置时会加载头像资源，引导页只需要一个字符串。
 */
object TouchModeStore {
    const val PREFS_NAME = "pathing_settings"
    const val KEY_TOUCH_MODE = "touchMode"

    fun get(context: Context): TouchMode =
        TouchMode.resolve(prefs(context).getString(KEY_TOUCH_MODE, null))

    fun set(context: Context, mode: TouchMode) {
        prefs(context).edit().putString(KEY_TOUCH_MODE, mode.value).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
