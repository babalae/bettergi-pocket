package com.bettergi.pocket.mapmask

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * 帧稳定性检测：降采样到 320×180 后用归一化相关系数对比相邻帧。
 * 来源：BGI `Core/Recognition/OpenCv/TemplateMatchStabilityDetector.cs`。
 */
class TemplateMatchStabilityDetector(
    private val similarityThreshold: Double = 0.98,
    private val stableFrameCount: Int = 2,
) : AutoCloseable {
    private var previousFrame: Mat? = null
    private var currentStableCount: Int = 0
    var lastSimilarity: Double = 0.0
        private set

    fun isStable(currentFrame: Mat): Boolean {
        val processed = Mat()
        Imgproc.resize(currentFrame, processed, Size(320.0, 180.0), 0.0, 0.0, Imgproc.INTER_AREA)

        val prev = previousFrame
        if (prev == null) {
            previousFrame = processed
            return false
        }

        val similarity = computeSimilarity(prev, processed)
        lastSimilarity = similarity

        if (similarity >= similarityThreshold) {
            currentStableCount++
            if (currentStableCount >= stableFrameCount) {
                prev.release()
                previousFrame = processed
                return true
            } else {
                processed.release()
            }
        } else {
            currentStableCount = 0
            prev.release()
            previousFrame = processed
        }
        return false
    }

    private fun computeSimilarity(template: Mat, image: Mat): Double {
        if (template.cols() != image.cols() || template.rows() != image.rows() || template.type() != image.type()) {
            return 0.0
        }
        val result = Mat()
        return try {
            Imgproc.matchTemplate(image, template, result, Imgproc.TM_CCOEFF_NORMED)
            Core.minMaxLoc(result).maxVal
        } finally {
            result.release()
        }
    }

    fun reset() {
        currentStableCount = 0
        previousFrame?.release()
        previousFrame = null
    }

    override fun close() {
        reset()
    }
}
