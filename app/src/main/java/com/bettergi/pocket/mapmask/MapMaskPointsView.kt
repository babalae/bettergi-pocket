package com.bettergi.pocket.mapmask

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 大地图点位绘制与命中测试视图。
 * 来源：BGI `View/Controls/PointsCanvas.cs`。
 */
class BigMapPointsView(
    context: Context,
    private val imageCache: MapIconImageCache,
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private val pointSizePx = 32f * density
    private val hitInsetPx = 1f * density

    private var points: List<MaskMapPoint> = emptyList()
    private var labelMap: Map<String, MaskMapPointLabel> = emptyMap()
    private var viewport: MapViewport = MapViewport.EMPTY
    private var interactive: Boolean = false

    var onPointsTapped: ((List<MaskMapPoint>, Float, Float) -> Unit)? = null
    var onPointLongPressed: ((List<MaskMapPoint>, Float, Float) -> Unit)? = null
    var onEmptyTapped: (() -> Unit)? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#323947")
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(0xD3, 0xBC, 0x8E)
        strokeWidth = 2f * density
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(30, 0, 0, 0)
    }
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clipPath = Path()
    private val dstRect = RectF()
    private val srcRect = Rect()
    private val colorCache = HashMap<String, Int>()

    private var downX = 0f
    private var downY = 0f
    private var longPressFired = false
    private val longPressRunnable = Runnable {
        if (!interactive) return@Runnable
        val hits = getPointsAt(downX, downY)
        if (hits.isNotEmpty()) {
            longPressFired = true
            onPointLongPressed?.invoke(hits, downX, downY)
        }
    }

    fun setInteractive(enabled: Boolean) {
        interactive = enabled
        if (!enabled) removeCallbacks(longPressRunnable)
    }

    fun updateData(newPoints: List<MaskMapPoint>, newLabels: List<MaskMapPointLabel>) {
        points = newPoints
        labelMap = newLabels.associateBy { it.labelId }
        colorCache.clear()
        invalidate()
    }

    fun updateViewport(newViewport: MapViewport) {
        if (viewport == newViewport) return
        viewport = newViewport
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (points.isEmpty() || viewport.isEmpty || width <= 0 || height <= 0) return
        val half = pointSizePx / 2f
        val scaleX = width.toDouble() / viewport.width
        val scaleY = height.toDouble() / viewport.height

        // 隐藏图标置底，未隐藏图标置顶，与 BGI EnumeratePointsByStackingOrder 一致
        for (hiddenLayer in booleanArrayOf(true, false)) {
            for (point in points) {
                if (point.isHidden != hiddenLayer) continue
                val cx = ((point.imageX - viewport.x) * scaleX).toFloat()
                val cy = ((point.imageY - viewport.y) * scaleY).toFloat()
                if (cx < -half || cx > width + half || cy < -half || cy > height + half) continue
                drawPoint(canvas, point, cx, cy, half)
            }
        }
    }

    private fun drawPoint(canvas: Canvas, point: MaskMapPoint, cx: Float, cy: Float, radius: Float) {
        val alphaInt = if (point.isHidden) 89 else 255 // 0.35 * 255 ≈ 89
        val shadowOffset = 2f * density

        shadowPaint.alpha = if (point.isHidden) 11 else 30
        canvas.drawCircle(cx + shadowOffset, cy + shadowOffset, radius, shadowPaint)

        fillPaint.alpha = alphaInt
        borderPaint.alpha = alphaInt
        canvas.drawCircle(cx, cy, radius, fillPaint)
        canvas.drawCircle(cx, cy, radius, borderPaint)

        val label = labelMap[point.labelId]
        val bmp: Bitmap? = label?.let { imageCache.tryGetIcon(it.iconUrl) }
        if (bmp != null && !bmp.isRecycled) {
            val save = canvas.save()
            clipPath.reset()
            clipPath.addCircle(cx, cy, radius - density, Path.Direction.CW)
            canvas.clipPath(clipPath)
            srcRect.set(0, 0, bmp.width, bmp.height)
            dstRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
            bitmapPaint.alpha = alphaInt
            canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
            canvas.restoreToCount(save)
        } else {
            if (label != null && label.iconUrl.isNotBlank()) {
                imageCache.requestIcon(label.iconUrl)
            }
            val seed = label?.labelId ?: point.id
            fallbackPaint.color = colorCache.getOrPut(seed) { randomColorFor(seed) }
            fallbackPaint.alpha = alphaInt
            canvas.drawCircle(cx, cy, radius * 0.72f, fallbackPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                longPressFired = false
                postDelayed(longPressRunnable, 450L)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > 12f * density) {
                    removeCallbacks(longPressRunnable)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                if (!longPressFired) {
                    val hits = getPointsAt(event.x, event.y)
                    if (hits.isNotEmpty()) {
                        onPointsTapped?.invoke(hits, event.x, event.y)
                    } else {
                        onEmptyTapped?.invoke()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /**
     * 命中测试 + 重叠点位消歧（交叠面积 > 50%），与 BGI `PointsCanvas.GetPointsAt` 一致。
     */
    fun getPointsAt(x: Float, y: Float): List<MaskMapPoint> {
        if (points.isEmpty() || viewport.isEmpty || width <= 0 || height <= 0) return emptyList()
        val scaleX = width.toDouble() / viewport.width
        val scaleY = height.toDouble() / viewport.height
        val half = pointSizePx / 2f
        val hitRadius = (half - hitInsetPx).coerceAtLeast(4f)
        val hitRadiusSq = hitRadius * hitRadius

        fun centerOf(point: MaskMapPoint): Pair<Float, Float>? {
            val cx = ((point.imageX - viewport.x) * scaleX).toFloat()
            val cy = ((point.imageY - viewport.y) * scaleY).toFloat()
            if (cx < -half || cx > width + half || cy < -half || cy > height + half) return null
            return cx to cy
        }

        // 反序遍历：先未隐藏，后已隐藏
        val orderedTopFirst = ArrayList<MaskMapPoint>(points.size)
        for (i in points.indices.reversed()) if (!points[i].isHidden) orderedTopFirst.add(points[i])
        for (i in points.indices.reversed()) if (points[i].isHidden) orderedTopFirst.add(points[i])

        var primary: MaskMapPoint? = null
        var primaryCenter: Pair<Float, Float>? = null
        for (pt in orderedTopFirst) {
            val c = centerOf(pt) ?: continue
            val dx = x - c.first
            val dy = y - c.second
            if (dx * dx + dy * dy <= hitRadiusSq) {
                primary = pt
                primaryCenter = c
                break
            }
        }
        if (primary == null || primaryCenter == null) return emptyList()

        val result = ArrayList<MaskMapPoint>()
        result.add(primary)
        val r = hitRadius.toDouble()
        val halfCircleArea = PI * r * r / 2.0
        for (candidate in orderedTopFirst) {
            if (candidate === primary) continue
            val c = centerOf(candidate) ?: continue
            val tapDx = x - c.first
            val tapDy = y - c.second
            val hitByTap = tapDx * tapDx + tapDy * tapDy <= hitRadiusSq
            if (hitByTap) {
                result.add(candidate)
                continue
            }
            val d = hypot((c.first - primaryCenter.first).toDouble(), (c.second - primaryCenter.second).toDouble())
            if (d >= r * 2.0) continue
            val overlap = if (d <= 1e-6) {
                PI * r * r
            } else {
                2.0 * r * r * acos((d / (2.0 * r)).coerceIn(-1.0, 1.0)) -
                    (d / 2.0) * sqrt(max(0.0, 4.0 * r * r - d * d))
            }
            if (overlap > halfCircleArea) result.add(candidate)
        }
        return result
    }
}

/**
 * 小地图圆形点位绘制视图（始终穿透触摸）。
 * 来源：BGI `View/Controls/MiniMapPointsCanvas.cs`。
 */
class MiniMapPointsView(
    context: Context,
    private val imageCache: MapIconImageCache,
) : View(context) {
    private val density = context.resources.displayMetrics.density
    private var points: List<MaskMapPoint> = emptyList()
    private var labelMap: Map<String, MaskMapPointLabel> = emptyMap()
    private var viewport: MapViewport = MapViewport.EMPTY

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#323947")
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(0xD3, 0xBC, 0x8E)
        strokeWidth = 1.5f * density
    }
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val outerClipPath = Path()
    private val itemClipPath = Path()
    private val dstRect = RectF()
    private val srcRect = Rect()
    private val colorCache = HashMap<String, Int>()

    fun updateData(newPoints: List<MaskMapPoint>, newLabels: List<MaskMapPointLabel>) {
        points = newPoints
        labelMap = newLabels.associateBy { it.labelId }
        colorCache.clear()
        invalidate()
    }

    fun updateViewport(newViewport: MapViewport) {
        if (viewport == newViewport) return
        viewport = newViewport
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (points.isEmpty() || viewport.isEmpty || width <= 0 || height <= 0) return
        val side = min(width, height).toFloat()
        if (side <= 0f) return
        val left = (width - side) / 2f
        val top = (height - side) / 2f

        val save = canvas.save()
        outerClipPath.reset()
        outerClipPath.addCircle(left + side / 2f, top + side / 2f, side / 2f, Path.Direction.CW)
        canvas.clipPath(outerClipPath)

        val scaleX = side.toDouble() / viewport.width
        val scaleY = side.toDouble() / viewport.height
        val pointSide = (side / 12f).coerceIn(8f * density, 16f * density)
        val radius = pointSide / 2f

        for (point in points) {
            if (!viewport.contains(point.imageX, point.imageY, 32.0, 32.0)) continue
            val cx = left + ((point.imageX - viewport.x) * scaleX).toFloat()
            val cy = top + ((point.imageY - viewport.y) * scaleY).toFloat()
            val alphaInt = if (point.isHidden) 89 else 255
            fillPaint.alpha = alphaInt
            borderPaint.alpha = alphaInt
            canvas.drawCircle(cx, cy, radius, fillPaint)
            canvas.drawCircle(cx, cy, radius, borderPaint)

            val label = labelMap[point.labelId]
            val bmp = label?.let { imageCache.tryGetIcon(it.iconUrl) }
            if (bmp != null && !bmp.isRecycled) {
                val itemSave = canvas.save()
                itemClipPath.reset()
                itemClipPath.addCircle(cx, cy, radius - 0.5f * density, Path.Direction.CW)
                canvas.clipPath(itemClipPath)
                srcRect.set(0, 0, bmp.width, bmp.height)
                dstRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
                bitmapPaint.alpha = alphaInt
                canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
                canvas.restoreToCount(itemSave)
            } else {
                if (label != null && label.iconUrl.isNotBlank()) {
                    imageCache.requestIcon(label.iconUrl)
                }
                val seed = label?.labelId ?: point.id
                fallbackPaint.color = colorCache.getOrPut(seed) { randomColorFor(seed) }
                fallbackPaint.alpha = alphaInt
                canvas.drawCircle(cx, cy, radius * 0.72f, fallbackPaint)
            }
        }
        canvas.restoreToCount(save)
    }
}

internal fun randomColorFor(seed: String): Int {
    val rng = Random(seed.hashCode())
    return Color.rgb(rng.nextInt(80, 256), rng.nextInt(80, 256), rng.nextInt(80, 256))
}
