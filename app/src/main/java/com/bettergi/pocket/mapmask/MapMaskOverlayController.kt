package com.bettergi.pocket.mapmask

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.bettergi.pocket.BuildConfig
import com.bettergi.pocket.R
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.settings.TriggerSettingsRepository
import com.bettergi.pocket.ui.OverlayGeometry
import com.bettergi.pocket.ui.OverlayUi
import com.bettergi.pocket.ui.dp
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 地图遮罩总控：管理大地图点位覆盖层、小地图点位覆盖层、大地图底部快捷条、
 * 重叠点位消歧菜单、标点选择器和点位详情浮窗。
 * 来源：BGI `ViewModel/MaskWindowViewModel.cs` 与 `View/MaskWindow.xaml`。
 */
class MapMaskOverlayController(
    private val baseContext: Context,
    private val triggerSettings: TriggerSettingsRepository,
    private val mapState: MapMaskState,
    private val logger: MapMaskLogger? = null,
) {
    private val windowManager = baseContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(3)

    private val maskSettings = MapMaskSettingsRepository(baseContext)
    private val stateStorage = MapMaskStateStorage(baseContext)
    private val apiClient = MapMaskApiClient(File(baseContext.cacheDir, "map_mask"))
    private val pointService = MaskMapPointService(apiClient)
    private val imageCache = MapIconImageCache(baseContext, apiClient)

    private val pointLoadVersion = AtomicInteger(0)

    private val selectedLabels = LinkedHashMap<String, MaskMapPointLabel>()
    private val hiddenPointKeys = LinkedHashSet<String>()
    private var currentPoints: List<MaskMapPoint> = emptyList()
    private var currentLabels: List<MaskMapPointLabel> = emptyList()
    private var isLoadingPoints = false
    private var interactiveMode = false
    private var released = false
    private var lastSnapshotLog = ""

    private var bigMapView: BigMapPointsView? = null
    private var bigMapParams: WindowManager.LayoutParams? = null
    private var miniMapView: MiniMapPointsView? = null
    private var miniMapParams: WindowManager.LayoutParams? = null
    private var dockView: View? = null
    private var dockInteractChip: TextView? = null
    private var dockLoadingText: TextView? = null
    private var disambiguationView: View? = null

    private val infoPopup = MapMaskPointInfoPopup(
        baseContext = baseContext,
        pointService = pointService,
        imageCache = imageCache,
        executor = executor,
        currentConfig = { maskSettings.get() },
        onToggleHidden = { point -> togglePointHidden(point) },
    )

    private val pickerWindow = MapMaskPointPickerWindow(
        baseContext = baseContext,
        settingsRepository = maskSettings,
        pointService = pointService,
        imageCache = imageCache,
        executor = executor,
        getSelectedIds = { selectedLabels.keys.toSet() },
        getVisibilitySummary = { visibilitySummary() },
        onToggleLabel = { label -> toggleLabelSelection(label) },
        onClearSelection = { clearLabelSelection() },
        onHideAll = { hideAllPoints() },
        onShowAll = { showAllPoints() },
        onDataSourceChanged = { onDataSourceChanged() },
        logger = logger,
    )

    private val iconListener: (String) -> Unit = { _ ->
        mainHandler.post {
            bigMapView?.invalidate()
            miniMapView?.invalidate()
        }
    }

    private val mapStateListener: (MaskWindowMapSnapshot) -> Unit = { snapshot ->
        mainHandler.post { applySnapshot(snapshot) }
    }

    private val triggerSettingsListener: (TriggerSettings) -> Unit = { settings ->
        mainHandler.post { applySettings(settings) }
    }

    init {
        imageCache.addListener(iconListener)
        mapState.addListener(mapStateListener)
        triggerSettings.addListener(triggerSettingsListener)
        restoreStateForCurrentDataSource()
    }

    fun openPicker() {
        mainHandler.post {
            val canDraw = Settings.canDrawOverlays(baseContext)
            logger?.info("打开标点选择器 released=$released pathing=${BuildConfig.PATHING_ENABLED} canDraw=$canDraw")
            if (released || !BuildConfig.PATHING_ENABLED) return@post
            if (!canDraw) return@post
            pickerWindow.show()
        }
    }

    fun release() {
        if (released) return
        released = true
        imageCache.removeListener(iconListener)
        mapState.removeListener(mapStateListener)
        triggerSettings.removeListener(triggerSettingsListener)
        mainHandler.post {
            dismissDisambiguation()
            infoPopup.dismiss()
            pickerWindow.dismiss()
            removeBigMapWindow()
            removeMiniMapWindow()
            removeDockWindow()
        }
        imageCache.release()
        executor.shutdownNow()
    }

    private fun applySettings(settings: TriggerSettings) {
        if (released) return
        val enabled = BuildConfig.PATHING_ENABLED && settings.screenShareEnabled && settings.mapMaskEnabled
        if (!enabled) {
            setInteractiveMode(false)
            dismissDisambiguation()
            infoPopup.dismiss()
            removeBigMapWindow()
            removeMiniMapWindow()
            removeDockWindow()
            return
        }
        applySnapshot(mapState.current)
    }

    private fun applySnapshot(snapshot: MaskWindowMapSnapshot) {
        if (released) return
        val settings = triggerSettings.get()
        val enabled = BuildConfig.PATHING_ENABLED && settings.screenShareEnabled && settings.mapMaskEnabled
        if (!enabled || !Settings.canDrawOverlays(baseContext) || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            setInteractiveMode(false)
            dismissDisambiguation()
            infoPopup.dismiss()
            removeBigMapWindow()
            removeMiniMapWindow()
            removeDockWindow()
            return
        }

        val snapTag = "big=${snapshot.isInBigMap} bigVp=${!snapshot.bigMapViewport.isEmpty} miniVp=${!snapshot.miniMapViewport.isEmpty} pts=${currentPoints.size}"
        if (snapTag != lastSnapshotLog) {
            lastSnapshotLog = snapTag
            logger?.info("状态更新 $snapTag")
        }

        // 1. 大地图遮罩
        if (snapshot.isInBigMap) {
            ensureDockWindow()
            if (!snapshot.bigMapViewport.isEmpty && currentPoints.isNotEmpty()) {
                ensureBigMapWindow()
                bigMapView?.updateViewport(snapshot.bigMapViewport)
            } else {
                bigMapView?.updateViewport(MapViewport.EMPTY)
            }
        } else {
            if (interactiveMode) setInteractiveMode(false)
            dismissDisambiguation()
            infoPopup.dismiss()
            removeDockWindow()
            removeBigMapWindow()
        }

        // 2. 小地图遮罩
        val showMini = !snapshot.isInBigMap &&
            settings.miniMapMaskEnabled &&
            !snapshot.miniMapViewport.isEmpty &&
            snapshot.miniMapScreenRect != null &&
            currentPoints.isNotEmpty()
        if (showMini) {
            ensureMiniMapWindow(snapshot.miniMapScreenRect!!)
            miniMapView?.updateViewport(snapshot.miniMapViewport)
        } else {
            removeMiniMapWindow()
        }
    }

    private fun ensureBigMapWindow() {
        if (bigMapView != null) return
        val c = OverlayUi.context(baseContext)
        val view = BigMapPointsView(c, imageCache).apply {
            updateData(currentPoints, currentLabels)
            setInteractive(interactiveMode)
            onPointsTapped = { hits, x, y -> handlePointsTap(hits, x, y, longPress = false) }
            onPointLongPressed = { hits, x, y -> handlePointsTap(hits, x, y, longPress = true) }
            onEmptyTapped = {
                dismissDisambiguation()
                infoPopup.dismiss()
                setInteractiveMode(false)
            }
        }
        val lp = buildBigMapParams(interactiveMode)
        try {
            windowManager.addView(view, lp)
            bigMapView = view
            bigMapParams = lp
        } catch (e: Throwable) {
            logger?.error("添加大地图遮罩窗口失败", e)
            Log.w(TAG, "添加大地图遮罩窗口失败", e)
        }
    }

    private fun buildBigMapParams(interactive: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!interactive) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun setInteractiveMode(enabled: Boolean) {
        if (interactiveMode == enabled) return
        interactiveMode = enabled
        bigMapView?.setInteractive(enabled)
        val view = bigMapView
        if (view != null && view.isAttachedToWindow) {
            val lp = buildBigMapParams(enabled)
            bigMapParams = lp
            try { windowManager.updateViewLayout(view, lp) } catch (_: Throwable) {}
        }
        refreshDockUi()
    }

    private fun removeBigMapWindow() {
        val view = bigMapView ?: return
        bigMapView = null
        bigMapParams = null
        try { windowManager.removeView(view) } catch (_: Throwable) {}
    }

    private fun ensureMiniMapWindow(rect: IntRect) {
        val existing = miniMapView
        val existingParams = miniMapParams
        if (existing != null && existingParams != null) {
            if (existingParams.x != rect.x || existingParams.y != rect.y ||
                existingParams.width != rect.width || existingParams.height != rect.height
            ) {
                existingParams.x = rect.x
                existingParams.y = rect.y
                existingParams.width = rect.width
                existingParams.height = rect.height
                try { windowManager.updateViewLayout(existing, existingParams) } catch (_: Throwable) {}
            }
            return
        }
        val c = OverlayUi.context(baseContext)
        val view = MiniMapPointsView(c, imageCache).apply {
            updateData(currentPoints, currentLabels)
        }
        val lp = WindowManager.LayoutParams(
            rect.width,
            rect.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.x
            y = rect.y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            windowManager.addView(view, lp)
            miniMapView = view
            miniMapParams = lp
        } catch (e: Throwable) {
            logger?.error("添加小地图遮罩窗口失败", e)
            Log.w(TAG, "添加小地图遮罩窗口失败", e)
        }
    }

    private fun removeMiniMapWindow() {
        val view = miniMapView ?: return
        miniMapView = null
        miniMapParams = null
        try { windowManager.removeView(view) } catch (_: Throwable) {}
    }

    private fun ensureDockWindow() {
        if (dockView != null) {
            refreshDockUi()
            return
        }
        val c = OverlayUi.context(baseContext)
        val density = c.resources.displayMetrics.density
        val safe = OverlayGeometry.safeBounds(windowManager, density)
        val row = OverlayUi.row(c).apply {
            setBackgroundResource(R.drawable.bg_pocket_window)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val pickerBtn = OverlayUi.button(c, "标点") { pickerWindow.toggle() }
        OverlayUi.leadingIcon(pickerBtn, R.drawable.ic_ui_map, size = 14)
        val interactBtn = OverlayUi.button(c, "点选") {
            setInteractiveMode(!interactiveMode)
        }
        dockInteractChip = interactBtn
        val loading = OverlayUi.text(c, "加载中…", 11f, R.color.pocket_text_secondary).apply {
            visibility = if (isLoadingPoints) View.VISIBLE else View.GONE
            setPadding(dp(6), 0, dp(2), 0)
        }
        dockLoadingText = loading

        row.addView(pickerBtn)
        row.addView(interactBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = row.dp(6)
        })
        row.addView(loading)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = safe.left + (12 * density).toInt()
            y = (16 * density).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            windowManager.addView(row, lp)
            dockView = row
            refreshDockUi()
        } catch (e: Throwable) {
            logger?.error("添加大地图工具条失败", e)
            Log.w(TAG, "添加大地图工具条失败", e)
        }
    }

    private fun refreshDockUi() {
        dockInteractChip?.apply {
            val c = context
            text = if (interactiveMode) "点选中" else "点选"
            setTextColor(ContextCompat.getColor(c, if (interactiveMode) R.color.pocket_on_primary else R.color.pocket_primary))
            setBackgroundResource(if (interactiveMode) R.drawable.bg_pocket_primary else R.drawable.bg_pocket_chip)
        }
        dockLoadingText?.visibility = if (isLoadingPoints) View.VISIBLE else View.GONE
    }

    private fun removeDockWindow() {
        dockInteractChip = null
        dockLoadingText = null
        val view = dockView ?: return
        dockView = null
        try { windowManager.removeView(view) } catch (_: Throwable) {}
    }

    private fun handlePointsTap(hits: List<MaskMapPoint>, x: Float, y: Float, longPress: Boolean) {
        if (hits.isEmpty()) return
        dismissDisambiguation()
        if (hits.size == 1) {
            val point = hits[0]
            if (longPress) {
                togglePointHidden(point)
            } else {
                showPointInfo(point)
            }
            return
        }
        showDisambiguationMenu(hits, longPress)
    }

    private fun showPointInfo(point: MaskMapPoint) {
        val label = currentLabels.firstOrNull { it.labelId == point.labelId }
        val title = label?.name?.ifBlank { null } ?: "点位 #${point.id}"
        infoPopup.show(point, title)
    }

    private fun showDisambiguationMenu(hits: List<MaskMapPoint>, longPress: Boolean) {
        dismissDisambiguation()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val c = OverlayUi.context(baseContext)
        val root = OverlayUi.column(c).apply {
            setBackgroundResource(R.drawable.bg_pocket_window)
            setPadding(dp(10), dp(8), dp(10), dp(10))
        }
        val header = OverlayUi.row(c)
        val titleView = OverlayUi.text(c, "", 13f, R.color.pocket_text, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(OverlayUi.iconButton(c, R.drawable.ic_ui_close, "关闭") { dismissDisambiguation() })
        root.addView(header)

        val rowRefreshers = ArrayList<() -> Unit>(hits.size)
        fun refreshHeaderAndRows() {
            val visibleCount = hits.count { !it.isHidden }
            val prefix = if (longPress) "管理重叠点位" else "重叠点位"
            titleView.text = "$prefix ($visibleCount/${hits.size})"
            rowRefreshers.forEach { it() }
        }

        val batchRow = OverlayUi.row(c).apply {
            setPadding(0, dp(4), 0, dp(6))
        }
        val hideAllBtn = OverlayUi.button(c, "全隐本组") {
            setPointsHidden(hits, true)
            refreshHeaderAndRows()
        }
        val showAllBtn = OverlayUi.button(c, "全显本组") {
            setPointsHidden(hits, false)
            refreshHeaderAndRows()
        }
        batchRow.addView(hideAllBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = root.dp(6)
        })
        batchRow.addView(showAllBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(batchRow)

        val list = OverlayUi.column(c)
        val labelById = currentLabels.associateBy { it.labelId }
        for (pt in hits) {
            val name = labelById[pt.labelId]?.name?.ifBlank { null } ?: "点位"
            val row = OverlayUi.row(c).apply {
                setPadding(dp(4), dp(4), dp(4), dp(4))
            }
            val labelView = OverlayUi.text(c, "", 13f, R.color.pocket_text).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), dp(6), dp(8), dp(6))
            }
            var toggleBtn: TextView? = null
            fun refreshRow() {
                val suffix = if (pt.isHidden) " · 已隐藏" else ""
                labelView.text = "$name #${pt.id}$suffix"
                labelView.alpha = if (pt.isHidden) 0.55f else 1f
                toggleBtn?.text = if (pt.isHidden) "显示" else "隐藏"
            }
            labelView.setOnClickListener {
                if (longPress) {
                    togglePointHidden(pt)
                    refreshHeaderAndRows()
                } else {
                    dismissDisambiguation()
                    showPointInfo(pt)
                }
            }
            toggleBtn = OverlayUi.button(c, if (pt.isHidden) "显示" else "隐藏") {
                togglePointHidden(pt)
                refreshHeaderAndRows()
            }
            row.addView(labelView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(toggleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            rowRefreshers.add(::refreshRow)
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        refreshHeaderAndRows()
        root.addView(ScrollView(c).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                dismissDisambiguation()
                true
            } else false
        }
        val lp = OverlayGeometry.centeredParams(
            windowManager,
            c.resources.displayMetrics.density,
            310,
            360,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        )
        try {
            windowManager.addView(root, lp)
            disambiguationView = root
        } catch (_: Throwable) {
        }
    }

    private fun dismissDisambiguation() {
        val view = disambiguationView ?: return
        disambiguationView = null
        try { windowManager.removeView(view) } catch (_: Throwable) {}
    }

    // region State & point loading

    private fun onDataSourceChanged() {
        infoPopup.dismiss()
        dismissDisambiguation()
        selectedLabels.clear()
        hiddenPointKeys.clear()
        currentPoints = emptyList()
        currentLabels = emptyList()
        pushPointsToViews()
        restoreStateForCurrentDataSource()
    }

    private fun restoreStateForCurrentDataSource() {
        val key = maskSettings.get().dataSourceKey()
        val saved = stateStorage.read(key)
        selectedLabels.clear()
        saved.selectedLabelItems.forEach { item ->
            selectedLabels[item.id] = item.toLabel()
        }
        hiddenPointKeys.clear()
        hiddenPointKeys.addAll(saved.hiddenMapPointKeys)
        if (selectedLabels.isNotEmpty()) {
            refreshSelectedPoints()
        } else {
            currentPoints = emptyList()
            currentLabels = emptyList()
            pushPointsToViews()
        }
    }

    private fun toggleLabelSelection(label: MaskMapPointLabel) {
        if (selectedLabels.containsKey(label.labelId)) {
            selectedLabels.remove(label.labelId)
        } else {
            selectedLabels[label.labelId] = label
        }
        saveSelectedLabels()
        refreshSelectedPoints()
    }

    private fun clearLabelSelection() {
        if (selectedLabels.isEmpty()) return
        selectedLabels.clear()
        saveSelectedLabels()
        refreshSelectedPoints()
    }

    private fun saveSelectedLabels() {
        val key = maskSettings.get().dataSourceKey()
        val items = selectedLabels.values.map {
            MapMaskSelectedLabelState(
                id = it.labelId,
                labelIds = it.effectiveLabelIds,
                parentId = it.parentId,
                name = it.name,
                iconUrl = it.iconUrl,
                pointCount = it.pointCount,
            )
        }
        stateStorage.update(key) { state ->
            state.selectedLabelItems.clear()
            state.selectedLabelItems.addAll(items)
        }
    }

    private fun refreshSelectedPoints() {
        val version = pointLoadVersion.incrementAndGet()
        val selected = selectedLabels.values.toList()
        val config = maskSettings.get()
        if (selected.isEmpty()) {
            isLoadingPoints = false
            currentPoints = emptyList()
            currentLabels = emptyList()
            pushPointsToViews()
            return
        }
        isLoadingPoints = true
        refreshDockUi()
        logger?.info("开始加载点位 provider=${config.provider.name} labels=${selected.size}")
        executor.execute {
            val result = try {
                pointService.getPoints(config, selected)
            } catch (e: Exception) {
                logger?.error("加载点位失败 provider=${config.provider.name}", e)
                MaskMapPointsResult()
            }
            mainHandler.post {
                if (released || pointLoadVersion.get() != version) return@post
                isLoadingPoints = false
                val cfg = maskSettings.get()
                result.points.forEach { pt ->
                    pt.isHidden = cfg.pointKey(pt.id) in hiddenPointKeys
                }
                currentLabels = result.labels
                currentPoints = result.points
                logger?.info("点位加载完成 共 ${result.points.size} 个点位 (${result.labels.size} 个标签)")
                pushPointsToViews()
                applySnapshot(mapState.current)
            }
        }
    }

    private fun togglePointHidden(point: MaskMapPoint) {
        val cfg = maskSettings.get()
        val key = cfg.pointKey(point.id)
        if (!hiddenPointKeys.add(key)) {
            hiddenPointKeys.remove(key)
        }
        point.isHidden = key in hiddenPointKeys
        saveHiddenKeys()
        infoPopup.syncHiddenState(point)
        pushPointsToViews()
    }

    private fun setPointsHidden(targetPoints: Collection<MaskMapPoint>, hidden: Boolean) {
        if (targetPoints.isEmpty()) return
        val cfg = maskSettings.get()
        var changed = false
        for (pt in targetPoints) {
            val key = cfg.pointKey(pt.id)
            val updated = if (hidden) hiddenPointKeys.add(key) else hiddenPointKeys.remove(key)
            if (updated || pt.isHidden != hidden) {
                pt.isHidden = hidden
                changed = true
            }
            infoPopup.syncHiddenState(pt)
        }
        if (!changed) return
        saveHiddenKeys()
        pushPointsToViews()
    }

    private fun hideAllPoints() {
        if (currentPoints.isEmpty()) return
        val cfg = maskSettings.get()
        currentPoints.forEach { pt ->
            hiddenPointKeys.add(cfg.pointKey(pt.id))
            pt.isHidden = true
        }
        saveHiddenKeys()
        pushPointsToViews()
    }

    private fun showAllPoints() {
        if (hiddenPointKeys.isEmpty()) return
        hiddenPointKeys.clear()
        currentPoints.forEach { it.isHidden = false }
        saveHiddenKeys()
        pushPointsToViews()
    }

    private fun saveHiddenKeys() {
        val key = maskSettings.get().dataSourceKey()
        val copy = hiddenPointKeys.toList()
        stateStorage.update(key) { state ->
            state.hiddenMapPointKeys.clear()
            state.hiddenMapPointKeys.addAll(copy)
        }
    }

    private fun pushPointsToViews() {
        bigMapView?.updateData(currentPoints, currentLabels)
        miniMapView?.updateData(currentPoints, currentLabels)
        pickerWindow.refreshSummary()
        refreshDockUi()
    }

    private fun visibilitySummary(): String {
        if (currentPoints.isEmpty()) return ""
        val visible = currentPoints.count { !it.isHidden }
        return "$visible/${currentPoints.size}"
    }

    // endregion

    private companion object {
        const val TAG = "BetterGI.MapMaskUI"
    }
}
