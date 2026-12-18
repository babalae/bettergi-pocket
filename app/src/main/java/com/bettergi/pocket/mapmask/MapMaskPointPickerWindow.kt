package com.bettergi.pocket.mapmask

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.bettergi.pocket.R
import com.bettergi.pocket.ui.OverlayGeometry
import com.bettergi.pocket.ui.OverlayInput
import com.bettergi.pocket.ui.OverlayUi
import com.bettergi.pocket.ui.dp
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicInteger

/**
 * 地图遮罩标点选择器浮窗：数据源切换、HoYoLab 语言切换、搜索、分类浏览、多选标点及全部隐藏/显示。
 * 来源：BGI `View/MaskWindow.xaml` (MapPointPicker) 与 `ViewModel/MaskWindowViewModel.cs`。
 */
class MapMaskPointPickerWindow(
    private val baseContext: Context,
    private val settingsRepository: MapMaskSettingsRepository,
    private val pointService: MaskMapPointService,
    private val imageCache: MapIconImageCache,
    private val executor: ExecutorService,
    private val getSelectedIds: () -> Set<String>,
    private val getVisibilitySummary: () -> String,
    private val onToggleLabel: (MaskMapPointLabel) -> Unit,
    private val onClearSelection: () -> Unit,
    private val onHideAll: () -> Unit,
    private val onShowAll: () -> Unit,
    private val onDataSourceChanged: () -> Unit,
    private val logger: MapMaskLogger? = null,
) {
    private val windowManager = baseContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loadVersion = AtomicInteger(0)

    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var input: OverlayInput? = null
    private var focusable = false
    private var categoriesList: LinearLayout? = null
    private var itemsList: LinearLayout? = null
    private var statusView: TextView? = null
    private var summaryView: TextView? = null
    private var langBar: View? = null
    private var searchEdit: EditText? = null

    private var categories: List<MaskMapPointLabel> = emptyList()
    private var selectedCategoryId: String? = null
    private var searchText: String = ""

    private val iconListener: (String) -> Unit = { _ ->
        mainHandler.post {
            if (rootView != null) renderItems()
        }
    }

    fun isShowing(): Boolean = rootView != null

    fun toggle() {
        if (isShowing()) dismiss() else show()
    }

    fun show() {
        if (rootView != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val c = OverlayUi.context(baseContext)
        val root = OverlayUi.column(c).apply {
            setBackgroundResource(R.drawable.bg_pocket_window)
            clipToOutline = true
            isFocusableInTouchMode = true
        }
        rootView = root
        params = buildParams(c)
        input = OverlayInput(root) { focused ->
            focusable = focused
            if (root.isAttachedToWindow) {
                params = buildParams(c)
                try { windowManager.updateViewLayout(root, params) } catch (_: Throwable) {}
            }
        }

        // Top bar
        val topBar = OverlayUi.row(c).apply {
            minimumHeight = resources.getDimensionPixelSize(R.dimen.pocket_top_bar)
            setPadding(dp(12), 0, dp(8), 0)
            setBackgroundResource(R.drawable.bg_pocket_header)
        }
        topBar.addView(OverlayUi.icon(c, R.drawable.ic_ui_map, R.color.pocket_primary), LinearLayout.LayoutParams(root.dp(20), root.dp(20)).apply {
            marginEnd = root.dp(8)
        })
        topBar.addView(OverlayUi.text(c, "地图遮罩标点", 15f, R.color.pocket_text, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val summary = OverlayUi.text(c, getVisibilitySummary(), 12f, R.color.pocket_text_secondary).apply {
            setPadding(dp(6), 0, dp(6), 0)
        }
        summaryView = summary
        topBar.addView(summary)
        topBar.addView(OverlayUi.button(c, "全隐") { onHideAll(); refreshSummary() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = root.dp(4) })
        topBar.addView(OverlayUi.button(c, "全显") { onShowAll(); refreshSummary() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = root.dp(4) })
        topBar.addView(OverlayUi.button(c, "清空") { onClearSelection(); renderItems(); refreshSummary() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = root.dp(4) })
        topBar.addView(OverlayUi.iconButton(c, R.drawable.ic_ui_close, "关闭") { dismiss() })
        root.addView(topBar)

        // Controls bar: provider + optional HoYoLab language + search
        val controls = OverlayUi.column(c).apply { setPadding(dp(12), dp(8), dp(12), dp(6)) }
        val cfg = settingsRepository.get()
        val providerRow = OverlayUi.row(c)
        val providers = MapPointApiProvider.entries
        val providerSegments = OverlayUi.segments(
            c,
            providers.map { it.displayName },
            providers.indexOf(cfg.provider).coerceAtLeast(0),
        ) { idx ->
            val next = providers[idx]
            if (settingsRepository.get().provider != next) {
                settingsRepository.setProvider(next)
                langBar?.visibility = if (next == MapPointApiProvider.HoYoLab) View.VISIBLE else View.GONE
                onDataSourceChanged()
                reloadCategories()
            }
        }
        providerRow.addView(providerSegments)
        controls.addView(providerRow)

        val langRow = OverlayUi.row(c).apply {
            setPadding(0, dp(6), 0, 0)
            visibility = if (cfg.provider == MapPointApiProvider.HoYoLab) View.VISIBLE else View.GONE
        }
        val langOpts = MapMaskLanguages.options
        val langIdx = langOpts.indexOfFirst { it.first == cfg.hoYoLabLanguage }.coerceAtLeast(0)
        langRow.addView(OverlayUi.segments(c, langOpts.map { it.first }, langIdx) { idx ->
            val nextLang = langOpts[idx].first
            if (settingsRepository.get().hoYoLabLanguage != nextLang) {
                settingsRepository.setHoYoLabLanguage(nextLang)
                onDataSourceChanged()
                reloadCategories()
            }
        })
        langBar = langRow
        controls.addView(langRow)

        val searchRow = OverlayUi.row(c).apply {
            setBackgroundResource(R.drawable.bg_pocket_group)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        searchRow.addView(OverlayUi.icon(c, R.drawable.ic_ui_search), LinearLayout.LayoutParams(root.dp(18), root.dp(18)).apply { marginEnd = root.dp(8) })
        val edit = EditText(c).apply {
            hint = "搜索标点名称"
            setText(searchText)
            setTextColor(ContextCompat.getColor(c, R.color.pocket_text))
            setHintTextColor(ContextCompat.getColor(c, R.color.pocket_text_secondary))
            textSize = 13f
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    searchText = s?.toString().orEmpty().trim()
                    renderItems()
                }
            })
        }
        searchEdit = edit
        input?.bind(edit)
        searchRow.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(searchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = root.dp(6)
        })
        root.addView(controls)

        val status = OverlayUi.text(c, "正在加载分类…", 12f, R.color.pocket_text_secondary).apply {
            setPadding(dp(12), dp(2), dp(12), dp(4))
        }
        statusView = status
        root.addView(status)

        // Split pane: left categories, right label items
        val split = OverlayUi.row(c).apply {
            gravity = Gravity.TOP
            setPadding(dp(12), dp(2), dp(12), dp(12))
        }
        val catColumn = OverlayUi.column(c)
        categoriesList = catColumn
        val catScroll = ScrollView(c).apply {
            setBackgroundResource(R.drawable.bg_pocket_group)
            addView(catColumn)
        }
        val itemColumn = OverlayUi.column(c)
        itemsList = itemColumn
        val itemScroll = ScrollView(c).apply {
            setBackgroundResource(R.drawable.bg_pocket_group)
            addView(itemColumn)
        }
        split.addView(catScroll, LinearLayout.LayoutParams(root.dp(132), ViewGroup.LayoutParams.MATCH_PARENT).apply {
            marginEnd = root.dp(8)
        })
        split.addView(itemScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(split, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        imageCache.addListener(iconListener)
        try {
            windowManager.addView(root, params)
        } catch (e: Throwable) {
            logger?.error("添加标点选择器窗口失败", e)
            imageCache.removeListener(iconListener)
            rootView = null
            return
        }

        reloadCategories()
    }

    fun refreshSummary() {
        mainHandler.post {
            summaryView?.text = getVisibilitySummary()
        }
    }

    fun dismiss() {
        loadVersion.incrementAndGet()
        imageCache.removeListener(iconListener)
        input?.finish()
        input = null
        focusable = false
        categoriesList = null
        itemsList = null
        statusView = null
        summaryView = null
        langBar = null
        searchEdit = null
        val view = rootView ?: return
        rootView = null
        params = null
        try {
            windowManager.removeView(view)
        } catch (_: Throwable) {
        }
    }

    private fun buildParams(c: Context): WindowManager.LayoutParams =
        OverlayGeometry.centeredParams(
            windowManager,
            c.resources.displayMetrics.density,
            680,
            500,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                if (focusable) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        )

    private fun reloadCategories() {
        val version = loadVersion.incrementAndGet()
        val config = settingsRepository.get()
        statusView?.apply {
            text = "正在加载 ${config.provider.displayName} 分类…"
            visibility = View.VISIBLE
        }
        categories = emptyList()
        renderCategories()
        renderItems()
        executor.execute {
            logger?.info("开始加载标点分类 provider=${config.provider.name} lang=${config.hoYoLabLanguage}")
            val loaded = try {
                pointService.getLabelCategories(config)
            } catch (e: Exception) {
                logger?.error("加载标点分类失败 provider=${config.provider.name}", e)
                mainHandler.post {
                    if (loadVersion.get() == version) {
                        statusView?.text = "加载失败: ${e.message ?: e.javaClass.simpleName}"
                    }
                }
                return@execute
            }
            mainHandler.post {
                if (loadVersion.get() != version || rootView == null) return@post
                logger?.info("标点分类加载完成: ${loaded.size} 个一级分类")
                categories = loaded
                if (categories.none { it.labelId == selectedCategoryId }) {
                    selectedCategoryId = categories.firstOrNull()?.labelId
                }
                statusView?.visibility = if (categories.isEmpty()) View.VISIBLE else View.GONE
                if (categories.isEmpty()) statusView?.text = "未获取到标点分类"
                renderCategories()
                renderItems()
                refreshSummary()
            }
        }
    }

    private fun renderCategories() {
        val container = categoriesList ?: return
        val c = container.context
        container.removeAllViews()
        for (cat in categories) {
            val selected = cat.labelId == selectedCategoryId
            val row = OverlayUi.text(
                c,
                cat.name,
                13f,
                if (selected) R.color.pocket_primary else R.color.pocket_text,
                bold = selected,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(10), dp(10), dp(10))
                if (selected) setBackgroundColor(ContextCompat.getColor(c, R.color.pocket_primary_container))
                setOnClickListener {
                    selectedCategoryId = cat.labelId
                    renderCategories()
                    renderItems()
                }
            }
            container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun renderItems() {
        val container = itemsList ?: return
        val c = container.context
        container.removeAllViews()
        val selectedIds = getSelectedIds()
        val source = if (searchText.isNotBlank()) {
            categories.flatMap { it.children }.filter { it.name.contains(searchText, ignoreCase = true) }
        } else {
            categories.firstOrNull { it.labelId == selectedCategoryId }?.children.orEmpty()
        }
        for (item in source) {
            val checked = item.labelId in selectedIds
            val row = OverlayUi.row(c).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                if (checked) setBackgroundColor(ContextCompat.getColor(c, R.color.pocket_primary_container))
                setOnClickListener {
                    onToggleLabel(item)
                    renderItems()
                    refreshSummary()
                }
            }
            val iconView = ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            val bmp: Bitmap? = imageCache.tryGetIcon(item.iconUrl)
            if (bmp != null && !bmp.isRecycled) {
                iconView.setImageBitmap(bmp)
            } else {
                if (item.iconUrl.isNotBlank()) imageCache.requestIcon(item.iconUrl)
                iconView.setBackgroundColor(Color.argb(60, 201, 163, 106))
            }
            row.addView(iconView, LinearLayout.LayoutParams(container.dp(24), container.dp(24)).apply {
                marginEnd = container.dp(8)
            })
            val nameView = OverlayUi.text(c, item.name, 13f, if (checked) R.color.pocket_primary else R.color.pocket_text, bold = checked).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(nameView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (item.pointCount > 0) {
                row.addView(OverlayUi.text(c, item.pointCount.toString(), 11f, R.color.pocket_text_secondary).apply {
                    setPadding(dp(6), 0, dp(6), 0)
                })
            }
            row.addView(
                OverlayUi.icon(
                    c,
                    if (checked) R.drawable.ic_ui_check_box else R.drawable.ic_ui_check_box_outline_blank,
                    if (checked) R.color.pocket_primary else R.color.pocket_text_secondary,
                ),
                LinearLayout.LayoutParams(container.dp(18), container.dp(18)),
            )
            container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }
}
