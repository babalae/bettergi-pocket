package com.bettergi.pocket.mapmask

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.bettergi.pocket.R
import com.bettergi.pocket.ui.OverlayGeometry
import com.bettergi.pocket.ui.OverlayUi
import com.bettergi.pocket.ui.dp
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicInteger

/**
 * 点位详情浮窗：展示点位名称、隐藏/显示切换、描述、攻略图片及视频外链。
 * 来源：BGI `ViewModel/MaskMapPointInfoPopupViewModel.cs` 与 `View/MaskWindow.xaml`。
 */
class MapMaskPointInfoPopup(
    private val baseContext: Context,
    private val pointService: MaskMapPointService,
    private val imageCache: MapIconImageCache,
    private val executor: ExecutorService,
    private val currentConfig: () -> MapMaskConfig,
    private val onToggleHidden: (MaskMapPoint) -> Unit,
) {
    private val windowManager = baseContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loadToken = AtomicInteger(0)

    private var rootView: View? = null
    private var currentPoint: MaskMapPoint? = null
    private var toggleButton: TextView? = null
    private var statusText: TextView? = null
    private var loadingBar: ProgressBar? = null
    private var linksContainer: LinearLayout? = null
    private var imageView: ImageView? = null
    private var imageLoadingText: TextView? = null
    private var contentText: TextView? = null

    fun isShowing(): Boolean = rootView != null

    fun show(point: MaskMapPoint, title: String) {
        dismiss()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val c = OverlayUi.context(baseContext)
        currentPoint = point
        val token = loadToken.incrementAndGet()

        val root = OverlayUi.column(c).apply {
            setBackgroundResource(R.drawable.bg_pocket_window)
            clipToOutline = true
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }

        // Header
        val header = OverlayUi.row(c)
        val titleView = OverlayUi.text(c, title.ifBlank { "点位 #${point.id}" }, 14f, R.color.pocket_text, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val toggleBtn = OverlayUi.button(c, if (point.isHidden) "显示" else "隐藏") {
            currentPoint?.let { onToggleHidden(it) }
        }
        toggleButton = toggleBtn
        val closeBtn = OverlayUi.iconButton(c, R.drawable.ic_ui_close, "关闭") { dismiss() }
        header.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(toggleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = root.dp(8)
        })
        header.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = root.dp(4)
        })
        root.addView(header)

        val body = OverlayUi.column(c).apply { setPadding(0, dp(8), 0, 0) }

        val loadingRow = OverlayUi.row(c)
        val progress = ProgressBar(c, null, android.R.attr.progressBarStyleSmall).apply { isIndeterminate = true }
        loadingBar = progress
        val status = OverlayUi.text(c, "正在加载详情…", 12f, R.color.pocket_text_secondary)
        statusText = status
        loadingRow.addView(progress, LinearLayout.LayoutParams(root.dp(16), root.dp(16)).apply { marginEnd = root.dp(8) })
        loadingRow.addView(status)
        body.addView(loadingRow)

        val links = OverlayUi.column(c).apply {
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        linksContainer = links
        body.addView(links)

        val imgStatus = OverlayUi.text(c, "", 11f, R.color.pocket_text_secondary).apply {
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        imageLoadingText = imgStatus
        body.addView(imgStatus)

        val img = ImageView(c).apply {
            visibility = View.GONE
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.argb(40, 0, 0, 0))
        }
        imageView = img
        body.addView(img, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = root.dp(6)
        })

        val text = OverlayUi.text(c, "", 12f, R.color.pocket_text).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(0f, 1.2f)
        }
        contentText = text
        body.addView(text)

        val scroll = ScrollView(c).apply {
            isFillViewport = false
            addView(body)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        if (point.videoUrls.isNotEmpty()) {
            renderLinks(c, point.videoUrls)
        }

        root.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                dismiss()
                true
            } else false
        }

        val lp = OverlayGeometry.centeredParams(
            windowManager,
            c.resources.displayMetrics.density,
            360,
            440,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        )
        rootView = root
        try {
            windowManager.addView(root, lp)
        } catch (_: Throwable) {
            rootView = null
            return
        }

        val config = currentConfig()
        executor.execute {
            val info = try {
                pointService.getPointInfo(config, point)
            } catch (_: Exception) {
                MaskMapPointInfo(text = "查询失败")
            }
            mainHandler.post {
                if (loadToken.get() != token || rootView == null) return@post
                loadingBar?.visibility = View.GONE
                statusText?.visibility = View.GONE
                contentText?.apply {
                    this.text = info.text.ifBlank { "暂无描述" }
                    visibility = View.VISIBLE
                }
                if (info.urlList.isNotEmpty()) {
                    renderLinks(c, info.urlList)
                }
                if (info.imageUrl.isNotBlank()) {
                    imageLoadingText?.apply {
                        this.text = "图片加载中…"
                        visibility = View.VISIBLE
                    }
                    executor.execute {
                        val bmp: Bitmap? = try {
                            imageCache.loadDetailBitmapBlocking(info.imageUrl)
                        } catch (_: Exception) {
                            null
                        }
                        mainHandler.post {
                            if (loadToken.get() != token || rootView == null) return@post
                            if (bmp != null) {
                                imageLoadingText?.visibility = View.GONE
                                imageView?.apply {
                                    setImageBitmap(bmp)
                                    visibility = View.VISIBLE
                                }
                            } else {
                                imageLoadingText?.apply {
                                    this.text = "图片加载失败"
                                    visibility = View.VISIBLE
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun syncHiddenState(point: MaskMapPoint) {
        if (currentPoint?.id == point.id) {
            toggleButton?.text = if (point.isHidden) "显示" else "隐藏"
        }
    }

    fun dismiss() {
        loadToken.incrementAndGet()
        currentPoint = null
        toggleButton = null
        statusText = null
        loadingBar = null
        linksContainer = null
        imageView = null
        imageLoadingText = null
        contentText = null
        val view = rootView ?: return
        rootView = null
        try {
            windowManager.removeView(view)
        } catch (_: Throwable) {
        }
    }

    private fun renderLinks(c: Context, links: List<MaskMapLink>) {
        val container = linksContainer ?: return
        container.removeAllViews()
        if (links.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        for (link in links) {
            val normalized = normalizeUrl(link.url)
            if (normalized.isBlank()) continue
            val btn = OverlayUi.button(c, link.displayText) { openUrl(normalized) }.apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
            }
            OverlayUi.leadingIcon(btn, R.drawable.ic_ui_open_in_new, size = 14)
            container.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = container.dp(6)
            })
        }
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            baseContext.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    companion object {
        internal fun normalizeUrl(raw: String?): String {
            val s = (raw ?: "").trim().trim('`', '"', Char(39)).trim()
            if (s.isBlank()) return ""
            return when {
                s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true) -> s
                s.startsWith("//") -> "https:$s"
                s.startsWith("www.", ignoreCase = true) -> "https://$s"
                else -> s
            }
        }
    }
}
