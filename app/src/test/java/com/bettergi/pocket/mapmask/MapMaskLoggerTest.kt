package com.bettergi.pocket.mapmask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MapMaskLoggerTest {
    @Test
    fun `logger is disabled by default and does not create files or emit overlay logs`() {
        val tempDir = Files.createTempDirectory("mapmask-logger-default").toFile()
        try {
            val logFile = File(File(tempDir, "logs"), "map_mask.log")
            val overlayMessages = mutableListOf<String>()
            val logger = MapMaskLogger(listOf(logFile), overlayLog = { overlayMessages.add(it) })

            assertFalse(logger.isEnabled())
            logger.info("初始化完成")
            logger.warn("大地图定位跳过")
            logger.error("帧处理异常", IllegalStateException("boom"))

            assertFalse(logFile.exists())
            assertFalse(logFile.parentFile.exists())
            assertTrue(overlayMessages.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `logger writes file and overlay only while enabled and stops after disabling`() {
        val tempDir = Files.createTempDirectory("mapmask-logger-toggle").toFile()
        try {
            val logFile = File(File(tempDir, "logs"), "map_mask.log")
            val overlayMessages = mutableListOf<String>()
            val logger = MapMaskLogger(listOf(logFile), overlayLog = { overlayMessages.add(it) })

            assertTrue(logger.toggle())
            assertTrue(logger.isEnabled())
            assertTrue(logFile.isFile)
            assertEquals(1, overlayMessages.size)
            assertTrue(overlayMessages.first().contains("[遮罩] 调试日志已开启")) 
            assertTrue(overlayMessages.first().contains(logFile.absolutePath))

            logger.info("大地图定位成功")
            logger.error("测试异常", IllegalArgumentException("bad input"))
            assertEquals(3, overlayMessages.size)
            assertTrue(overlayMessages[1].contains("大地图定位成功"))
            assertTrue(overlayMessages[2].contains("测试异常"))

            val contentWhileEnabled = logFile.readText(Charsets.UTF_8)
            assertTrue(contentWhileEnabled.contains("调试日志已开启"))
            assertTrue(contentWhileEnabled.contains("大地图定位成功"))
            assertTrue(contentWhileEnabled.contains("测试异常"))

            assertFalse(logger.toggle())
            assertFalse(logger.isEnabled())
            assertEquals(4, overlayMessages.size)
            assertTrue(overlayMessages.last().contains("[遮罩] 调试日志已关闭"))

            val contentAfterDisable = logFile.readText(Charsets.UTF_8)
            assertTrue(contentAfterDisable.contains("调试日志已关闭"))

            logger.info("关闭后的日志不应写入")
            logger.warn("关闭后的警告不应写入")
            logger.error("关闭后的错误不应写入")

            assertEquals(4, overlayMessages.size)
            assertEquals(contentAfterDisable, logFile.readText(Charsets.UTF_8))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `multi tap detector triggers on 5 rapid taps and resets after trigger`() {
        val detector = MultiTapDetector()

        assertFalse(detector.onTap(1000L))
        assertFalse(detector.onTap(1300L))
        assertFalse(detector.onTap(1600L))
        assertFalse(detector.onTap(1900L))
        assertTrue(detector.onTap(2200L))

        // Trigger clears history so a 6th tap does not re-trigger immediately
        assertFalse(detector.onTap(2400L))
        assertFalse(detector.onTap(2600L))
        assertFalse(detector.onTap(2800L))
        assertFalse(detector.onTap(3000L))
        assertTrue(detector.onTap(3200L))
    }

    @Test
    fun `multi tap detector ignores taps exceeding interval or total window`() {
        val detector = MultiTapDetector(requiredTaps = 5, maxIntervalMs = 600L, maxWindowMs = 2000L)

        // Gap > 600ms resets sequence
        assertFalse(detector.onTap(0L))
        assertFalse(detector.onTap(300L))
        assertFalse(detector.onTap(1000L))
        assertFalse(detector.onTap(1300L))
        assertFalse(detector.onTap(1600L))
        assertFalse(detector.onTap(1900L))
        assertTrue(detector.onTap(2200L))

        // Adjacent intervals <= 600ms, but 5-tap span > 2000ms (0..2200 = 2200ms)
        assertFalse(detector.onTap(10000L))
        assertFalse(detector.onTap(10550L))
        assertFalse(detector.onTap(11100L))
        assertFalse(detector.onTap(11650L))
        assertFalse(detector.onTap(12200L))
        // Next tap brings last 5 taps within [10550..12500] = 1950ms <= 2000ms
        assertTrue(detector.onTap(12500L))
    }
}
