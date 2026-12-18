package com.bettergi.pocket.mapmask

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 大地图帧间相对位移快速追踪器。
 *
 * 在降采样灰度图的中心无 HUD 区域内做归一化互相关模板匹配 + 抛物线亚像素插值，
 * 移动端单帧耗时约 1~2ms，用于在 SIFT 异步定位间隙以 30~40 FPS 实时预测视口坐标。
 */
class BigMapMotionTracker(
    private val trackWidth: Int = DEFAULT_TRACK_WIDTH,
    private val minTrackConfidence: Double = MIN_TRACK_CONFIDENCE,
    private val stationaryConfidence: Double = STATIONARY_CONFIDENCE,
    private val stationaryMaxShiftPx: Double = STATIONARY_MAX_SHIFT_PX,
) : AutoCloseable {

    data class TrackResult(
        /** 是否成功追踪到有效的帧间平移（缩放、跳转或首帧时为 false）。 */
        val tracked: Boolean,
        /** 画面是否发生明显移动（静止时为 false）。 */
        val moved: Boolean,
        /** 画面内容在屏幕坐标中的归一化位移（右移为正、下移为正）。 */
        val fracDx: Double,
        val fracDy: Double,
        /** 归一化互相关得分 [-1, 1]。 */
        val confidence: Double,
    )

    private var previousFrame: Mat? = null

    var lastConfidence: Double = 0.0
        private set

    fun track(grayFrame: Mat): TrackResult {
        if (grayFrame.empty() || grayFrame.cols() < 32 || grayFrame.rows() < 32) {
            return TrackResult(tracked = false, moved = true, fracDx = 0.0, fracDy = 0.0, confidence = 0.0)
        }

        val targetW = trackWidth.coerceAtMost(grayFrame.cols()).coerceAtLeast(64)
        val targetH = max(48, (targetW.toDouble() * grayFrame.rows() / grayFrame.cols()).roundToInt())
        val current = Mat()
        if (grayFrame.cols() == targetW && grayFrame.rows() == targetH) {
            grayFrame.copyTo(current)
        } else {
            Imgproc.resize(grayFrame, current, Size(targetW.toDouble(), targetH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        }

        val prev = previousFrame
        if (prev == null || prev.cols() != current.cols() || prev.rows() != current.rows() || prev.type() != current.type()) {
            prev?.release()
            previousFrame = current
            lastConfidence = 0.0
            return TrackResult(tracked = false, moved = true, fracDx = 0.0, fracDy = 0.0, confidence = 0.0)
        }

        val w = current.cols()
        val h = current.rows()

        // 避开四周 HUD（左侧缩放条、右上关闭、左下设置/工具条、右下地区栏）：
        // 搜索区取中心 70%×70%，模板取中心 44%×44%，单帧可追踪 ±13% 屏宽/高的平移。
        val searchX = (w * 0.15).roundToInt()
        val searchY = (h * 0.15).roundToInt()
        val searchW = (w * 0.70).roundToInt().coerceAtLeast(16).coerceAtMost(w - searchX)
        val searchH = (h * 0.70).roundToInt().coerceAtLeast(16).coerceAtMost(h - searchY)

        val templX = (w * 0.28).roundToInt()
        val templY = (h * 0.28).roundToInt()
        val templW = (w * 0.44).roundToInt().coerceAtLeast(8).coerceAtMost(searchW - 2)
        val templH = (h * 0.44).roundToInt().coerceAtLeast(8).coerceAtMost(searchH - 2)

        val searchRoi = current.submat(Rect(searchX, searchY, searchW, searchH))
        val templRoi = prev.submat(Rect(templX, templY, templW, templH))
        val result = Mat()
        try {
            Imgproc.matchTemplate(searchRoi, templRoi, result, Imgproc.TM_CCOEFF_NORMED)
            val mm = Core.minMaxLoc(result)
            val score = mm.maxVal
            lastConfidence = score

            val px = mm.maxLoc.x.toInt()
            val py = mm.maxLoc.y.toInt()
            val subX = refinePeak1D(result, px, py, horizontal = true)
            val subY = refinePeak1D(result, px, py, horizontal = false)

            val expectedX = (templX - searchX).toDouble()
            val expectedY = (templY - searchY).toDouble()
            val dx = (px + subX) - expectedX
            val dy = (py + subY) - expectedY

            // 更新参考帧：若画面静止则保留原参考帧，避免慢速漂移累积
            val shiftPx = hypot(dx, dy)
            if (score >= stationaryConfidence && shiftPx <= stationaryMaxShiftPx) {
                current.release()
                return TrackResult(
                    tracked = true,
                    moved = false,
                    fracDx = 0.0,
                    fracDy = 0.0,
                    confidence = score,
                )
            }

            // 必须在 prev.release() 之前执行左右子块位移差检测，避免访问已释放的空 Mat
            val scaleDiverging = score >= minTrackConfidence && isScaleDiverging(prev, current, dx, dy)

            prev.release()
            previousFrame = current

            if (score < minTrackConfidence || scaleDiverging) {
                return TrackResult(
                    tracked = false,
                    moved = true,
                    fracDx = 0.0,
                    fracDy = 0.0,
                    confidence = score,
                )
            }

            return TrackResult(
                tracked = true,
                moved = true,
                fracDx = dx / w.toDouble(),
                fracDy = dy / h.toDouble(),
                confidence = score,
            )
        } finally {
            result.release()
            searchRoi.release()
            templRoi.release()
        }
    }

    fun reset() {
        previousFrame?.release()
        previousFrame = null
        lastConfidence = 0.0
    }

    override fun close() {
        reset()
    }

    private fun isScaleDiverging(prev: Mat, current: Mat, globalDx: Double, globalDy: Double): Boolean {
        val w = current.cols()
        val h = current.rows()
        val patchW = (w * 0.20).roundToInt().coerceAtLeast(16)
        val patchH = (h * 0.30).roundToInt().coerceAtLeast(16)
        val searchPad = (w * 0.06).roundToInt().coerceAtLeast(6)
        val patchY = ((h - patchH) / 2.0).roundToInt()
        val leftX = (w * 0.22).roundToInt()
        val rightX = (w * 0.58).roundToInt()

        val leftShift = matchSubPatch(prev, current, leftX, patchY, patchW, patchH, searchPad, globalDx, globalDy) ?: return false
        val rightShift = matchSubPatch(prev, current, rightX, patchY, patchW, patchH, searchPad, globalDx, globalDy) ?: return false
        val divergence = hypot(leftShift.first - rightShift.first, leftShift.second - rightShift.second)
        return divergence > SCALE_DIVERGENCE_PX
    }

    private fun matchSubPatch(
        prev: Mat,
        current: Mat,
        templX: Int,
        templY: Int,
        templW: Int,
        templH: Int,
        pad: Int,
        globalDx: Double,
        globalDy: Double,
    ): Pair<Double, Double>? {
        val w = current.cols()
        val h = current.rows()
        val sx = (templX + globalDx.roundToInt() - pad).coerceAtLeast(0)
        val sy = (templY + globalDy.roundToInt() - pad).coerceAtLeast(0)
        val ex = (templX + globalDx.roundToInt() + templW + pad).coerceAtMost(w)
        val ey = (templY + globalDy.roundToInt() + templH + pad).coerceAtMost(h)
        val sw = ex - sx
        val sh = ey - sy
        if (sw < templW + 2 || sh < templH + 2) return null

        val templRoi = prev.submat(Rect(templX, templY, templW, templH))
        val searchRoi = current.submat(Rect(sx, sy, sw, sh))
        val result = Mat()
        return try {
            Imgproc.matchTemplate(searchRoi, templRoi, result, Imgproc.TM_CCOEFF_NORMED)
            val mm = Core.minMaxLoc(result)
            if (mm.maxVal < SUB_PATCH_MIN_CONFIDENCE) return null
            val px = mm.maxLoc.x.toInt()
            val py = mm.maxLoc.y.toInt()
            val subX = refinePeak1D(result, px, py, horizontal = true)
            val subY = refinePeak1D(result, px, py, horizontal = false)
            val dx = (sx + px + subX) - templX
            val dy = (sy + py + subY) - templY
            dx to dy
        } finally {
            result.release()
            searchRoi.release()
            templRoi.release()
        }
    }

    private fun refinePeak1D(result: Mat, px: Int, py: Int, horizontal: Boolean): Double {
        val buf = FloatArray(1)
        fun valueAt(x: Int, y: Int): Double {
            result.get(y, x, buf)
            return buf[0].toDouble()
        }
        if (horizontal) {
            if (px <= 0 || px >= result.cols() - 1) return 0.0
            val l = valueAt(px - 1, py)
            val c = valueAt(px, py)
            val r = valueAt(px + 1, py)
            val denom = l - 2.0 * c + r
            if (denom >= -1e-9) return 0.0
            return (0.5 * (l - r) / denom).coerceIn(-0.5, 0.5)
        } else {
            if (py <= 0 || py >= result.rows() - 1) return 0.0
            val u = valueAt(px, py - 1)
            val c = valueAt(px, py)
            val d = valueAt(px, py + 1)
            val denom = u - 2.0 * c + d
            if (denom >= -1e-9) return 0.0
            return (0.5 * (u - d) / denom).coerceIn(-0.5, 0.5)
        }
    }

    companion object {
        const val DEFAULT_TRACK_WIDTH = 320
        const val MIN_TRACK_CONFIDENCE = 0.80
        const val STATIONARY_CONFIDENCE = 0.985
        const val STATIONARY_MAX_SHIFT_PX = 0.15
        const val SUB_PATCH_MIN_CONFIDENCE = 0.85
        const val SCALE_DIVERGENCE_PX = 2.0
    }
}
