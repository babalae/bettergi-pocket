package com.bettergi.pocket

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.bettergi.pocket.analytics.BaiduAnalytics
import com.bettergi.pocket.input.AutoClickSetup
import com.bettergi.pocket.pathing.input.TouchMode
import com.bettergi.pocket.pathing.input.TouchModeStore
import com.bettergi.pocket.service.AssistantRestart
import com.bettergi.pocket.service.TriggerForegroundService

/**
 * 应用入口：助手没启动时维持原来的「授权后直接开悬浮窗并退出」；助手已经在运行时，
 * 再次打开应用会停在配置页，可以切换自动点击模式、检查权限并重启助手。
 */
class MainActivity : AppCompatActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val modes = arrayOf(TouchMode.Accessibility, TouchMode.Shizuku)

    private var launchReady = false
    /** 本次页面已经自动拉起过助手，避免每次 onResume 都重复发送启动命令。 */
    private var assistantStarted = false

    /** 上一轮刷新时助手是否在运行，用来识别「运行过又被停掉」。 */
    private var assistantRunning = false

    private var dropdownMode: TextView? = null
    private var modePopup: PopupWindow? = null
    private var restartButton: View? = null
    private var assistantStatus: TextView? = null
    private var touchModeButton: TextView? = null
    private var touchModeStatus: TextView? = null
    private var overlayPermissionButton: TextView? = null
    private var overlayPermissionStatus: TextView? = null
    private var touchModeRow: View? = null
    private var overlayPermissionRow: View? = null

    private val requestPostNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** 配置页在前台时每秒刷新一次助手状态与两种权限的连接状态。 */
    private val refreshLoop = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            refreshStates()
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (!Settings.canDrawOverlays(this)) setTheme(R.style.Theme_BetterGIPocket_Overlay)
        super.onCreate(savedInstanceState)
        launchReady = true
        BaiduAnalytics.start()
        buildGuide()
        ensureAssistantStarted()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing || !launchReady) return
        refreshGuide()
        ensureAssistantStarted()
    }

    override fun onPause() {
        main.removeCallbacks(refreshLoop)
        modePopup?.dismiss()
        super.onPause()
    }

    /** 有悬浮窗权限时自动启动助手，但留在当前页面，不再启动后立即退出。 */
    private fun ensureAssistantStarted() {
        if (assistantStarted || TriggerForegroundService.isRunning()) return
        if (!Settings.canDrawOverlays(this)) return
        startAssistant()
    }

    /** 点击状态栏启动助手；缺悬浮窗权限时先引导去开启。 */
    private fun startAssistantFromStatus() {
        if (TriggerForegroundService.isRunning()) return
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            openOverlayPermission()
            return
        }
        startAssistant()
        main.postDelayed({ refreshStates() }, START_SETTLE_MS)
    }

    private fun startAssistant() {
        assistantStarted = true
        ContextCompat.startForegroundService(
            this,
            Intent(this, TriggerForegroundService::class.java).apply {
                action = TriggerForegroundService.ACTION_START
            },
        )
    }

    /** 每次创建 Activity（含旋转重建）都重新 inflate 并绑定，避免持有已销毁的 View。 */
    private fun buildGuide() {
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        bindGuide()
        requestNotificationPermissionIfNeeded()
    }

    /** 回到页面时刷新状态并重新排队轮询。 */
    private fun refreshGuide() {
        refreshStates()
        main.removeCallbacks(refreshLoop)
        main.postDelayed(refreshLoop, TICK_MS)
    }

    private fun bindGuide() {
        assistantStatus = findViewById(R.id.assistant_status_text)
        findViewById<View>(R.id.assistant_status_bar).setOnClickListener { startAssistantFromStatus() }
        restartButton = findViewById<View>(R.id.btn_restart_assistant).apply {
            setOnClickListener { restartAssistant() }
        }
        dropdownMode = findViewById(R.id.dropdown_touch_mode)
        val dropdownRow = findViewById<View>(R.id.row_touch_mode_dropdown)
        dropdownRow.setOnClickListener { showModeMenu(dropdownRow) }
        findViewById<View>(R.id.btn_touch_mode_arrow).setOnClickListener { showModeMenu(dropdownRow) }
        touchModeButton = findViewById(R.id.btn_touch_mode)
        touchModeStatus = findViewById(R.id.touch_mode_status)
        touchModeRow = findViewById<View>(R.id.row_touch_mode).apply {
            setOnClickListener {
                val mode = TouchModeStore.get(this@MainActivity)
                // 已连接时点击不响应。
                if (!AutoClickSetup.isConnected(this@MainActivity, mode)) {
                    AutoClickSetup.open(this@MainActivity, mode)
                }
            }
        }
        overlayPermissionButton = findViewById(R.id.btn_overlay_permission)
        overlayPermissionStatus = findViewById(R.id.overlay_permission_status)
        overlayPermissionRow = findViewById<View>(R.id.row_overlay_permission).apply {
            setOnClickListener { openOverlayPermission() }
        }
    }

    /** 自动点击模式下拉：与按钮同宽，沿用应用里的面板配色，选中项用主色标记。 */
    private fun showModeMenu(anchor: View) {
        modePopup?.dismiss()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val current = TouchModeStore.get(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_pocket_window)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        modes.forEach { mode ->
            val selected = mode == current
            val item = TextView(this).apply {
                text = mode.label
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(40)
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(ContextCompat.getColor(this@MainActivity, if (selected) R.color.pocket_primary else R.color.pocket_text))
                if (selected) setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(if (selected) R.drawable.bg_pocket_chip else Color.TRANSPARENT)
                isClickable = true
                isFocusable = true
                contentDescription = mode.label + if (selected) "，已选中" else ""
                setOnClickListener {
                    TouchModeStore.set(this@MainActivity, mode)
                    modePopup?.dismiss()
                    refreshStates()
                }
            }
            panel.addView(item, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val popup = PopupWindow(panel, anchor.width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
            setOnDismissListener { if (modePopup === this) modePopup = null }
        }
        modePopup = popup
        popup.showAsDropDown(anchor, 0, dp(4))
    }

    private fun refreshStates() {
        val running = TriggerForegroundService.isRunning()
        // 助手被系统回收或用户从悬浮球退出后，下次回到页面应该能自动拉起；
        // 启动中的那一两秒还不算「运行过」，不要把本次启动标记清掉。
        if (assistantRunning && !running) assistantStarted = false
        assistantRunning = running
        val mode = TouchModeStore.get(this)
        val connected = AutoClickSetup.isConnected(this, mode)
        val overlayGranted = Settings.canDrawOverlays(this)
        val needsConfig = !connected || !overlayGranted
        val needsRestart = running && TriggerForegroundService.activeTouchMode != mode

        // 状态栏：未启动时提示点击启动；运行中给出配置/重启提示。
        val warning = when {
            needsConfig -> " ⚠️需要配置"
            needsRestart -> " ⚠️需要重启"
            else -> ""
        }
        assistantStatus?.text = if (running) "游戏助手已启动$warning" else "游戏助手未启动，点击启动"
        restartButton?.visibility = if (needsRestart && !needsConfig) View.VISIBLE else View.GONE

        dropdownMode?.text = mode.label
        dropdownMode?.contentDescription = "自动点击模式，当前${mode.label}"

        touchModeButton?.text = if (mode == TouchMode.Shizuku) "Shizuku" else "无障碍服务"
        touchModeStatus?.text = if (connected) "已连接" else "未连接，点击前往配置"
        overlayPermissionStatus?.text = if (overlayGranted) "已开启" else "未开启，点击前往配置"

        // 未配置好的按钮变红提醒。
        applyAlert(touchModeRow, touchModeButton, alert = !connected)
        applyAlert(overlayPermissionRow, overlayPermissionButton, alert = !overlayGranted)
    }

    private fun applyAlert(row: View?, label: TextView?, alert: Boolean) {
        row?.setBackgroundResource(if (alert) R.drawable.bg_pocket_chip_error else R.drawable.bg_pocket_chip)
        label?.setTextColor(ContextCompat.getColor(this, if (alert) R.color.pocket_error else R.color.pocket_primary))
    }

    private fun openOverlayPermission() {
        if (Settings.canDrawOverlays(this)) return
        startActivity(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName"),
            ),
        )
    }

    /** 修改模式后需要重启助手才会生效：先让系统销毁旧实例，稍后再用新设置拉起。 */
    private fun restartAssistant() {
        AssistantRestart.restart(this)
        main.postDelayed({ if (!isFinishing && !isDestroyed) refreshStates() }, RESTART_SETTLE_MS)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        requestPostNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private companion object {
        const val TICK_MS = 1000L
        const val RESTART_SETTLE_MS = 900L
        const val START_SETTLE_MS = 800L
    }
}
