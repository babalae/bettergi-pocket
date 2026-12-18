package com.bettergi.pocket.mapmask

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 地图遮罩诊断日志：默认关闭；开启后同时输出到 Logcat、应用内悬浮日志窗，以及应用 data 目录下的日志文件。
 * 文件位置：
 * - 外部应用数据目录：Android/data/<pkg>/files/logs/map_mask.log
 * - 内部应用数据目录：/data/data/<pkg>/files/logs/map_mask.log
 */
class MapMaskLogger(
    private val logFiles: List<File>,
    private val overlayLog: (String) -> Unit,
    initialEnabled: Boolean = false,
) {
    constructor(
        context: Context,
        overlayLog: (String) -> Unit,
        initialEnabled: Boolean = false,
    ) : this(resolveLogFiles(context), overlayLog, initialEnabled)

    private val lock = Any()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA)

    @Volatile
    private var enabled: Boolean = initialEnabled

    fun isEnabled(): Boolean = enabled

    fun setEnabled(value: Boolean): Boolean {
        val transitionMsg = synchronized(lock) {
            if (enabled == value) return enabled
            if (value) {
                enabled = true
                val paths = logFilePaths().joinToString()
                val msg = if (paths.isNotEmpty()) "调试日志已开启，日志文件: $paths" else "调试日志已开启"
                writeToFilesLocked("I", msg, null)
                msg
            } else {
                val msg = "调试日志已关闭，已停止写入日志文件"
                writeToFilesLocked("I", msg, null)
                enabled = false
                msg
            }
        }
        emitLogcatAndOverlay("I", transitionMsg, null, showInOverlay = true)
        return value
    }

    fun toggle(): Boolean = synchronized(lock) { setEnabled(!enabled) }

    fun logFilePaths(): List<String> = logFiles.map { it.absolutePath }

    fun info(message: String, showInOverlay: Boolean = true) {
        write("I", message, null, showInOverlay)
    }

    fun warn(message: String, throwable: Throwable? = null, showInOverlay: Boolean = true) {
        write("W", message, throwable, showInOverlay)
    }

    fun error(message: String, throwable: Throwable? = null, showInOverlay: Boolean = true) {
        write("E", message, throwable, showInOverlay)
    }

    private fun write(level: String, message: String, throwable: Throwable?, showInOverlay: Boolean) {
        if (!enabled) return
        val fullMsg = if (throwable != null) {
            "$message (${throwable.javaClass.simpleName}: ${throwable.message})"
        } else {
            message
        }
        val wrote = synchronized(lock) {
            if (!enabled) return
            writeToFilesLocked(level, fullMsg, throwable)
            true
        }
        if (wrote) {
            emitLogcatAndOverlay(level, fullMsg, throwable, showInOverlay)
        }
    }

    private fun emitLogcatAndOverlay(
        level: String,
        fullMsg: String,
        throwable: Throwable?,
        showInOverlay: Boolean,
    ) {
        try {
            when (level) {
                "E" -> Log.e(TAG, fullMsg, throwable)
                "W" -> Log.w(TAG, fullMsg, throwable)
                else -> Log.i(TAG, fullMsg)
            }
        } catch (_: RuntimeException) {
        }

        if (showInOverlay) {
            try {
                overlayLog("[遮罩] $fullMsg")
            } catch (_: Throwable) {
            }
        }
    }

    private fun writeToFilesLocked(level: String, fullMsg: String, throwable: Throwable?) {
        val ts = timeFormat.format(Date())
        val line = buildString {
            append(ts).append(" [").append(level).append("] ").append(fullMsg).append('\n')
            if (throwable != null) {
                val trace = try {
                    Log.getStackTraceString(throwable)?.takeIf { it.isNotBlank() }
                        ?: throwable.stackTraceToString()
                } catch (_: Throwable) {
                    throwable.stackTraceToString()
                }
                append(trace)
                if (!endsWith('\n')) append('\n')
            }
        }
        for (file in logFiles) {
            appendLine(file, line)
        }
    }

    private fun appendLine(file: File, line: String) {
        try {
            file.parentFile?.mkdirs()
            if (file.isFile && file.length() > MAX_FILE_BYTES) {
                val backup = File(file.parentFile, "map_mask.log.1")
                if (backup.exists()) backup.delete()
                file.renameTo(backup)
            }
            FileWriter(file, true).use { it.write(line) }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "BetterGI.MapMask"
        private const val MAX_FILE_BYTES = 2L * 1024L * 1024L

        private fun resolveLogFiles(context: Context): List<File> {
            val files = ArrayList<File>(2)
            try {
                context.getExternalFilesDir(null)?.let { ext ->
                    files.add(File(File(ext, "logs"), "map_mask.log"))
                }
            } catch (_: Throwable) {
            }
            try {
                files.add(File(File(context.filesDir, "logs"), "map_mask.log"))
            } catch (_: Throwable) {
            }
            return files
        }
    }
}

/**
 * 连续快速点击检测器：默认连续点击 5 次（相邻点击间隔 <= 600ms 且 5 次总跨度 <= 2000ms）后触发一次。
 */
class MultiTapDetector(
    private val requiredTaps: Int = DEFAULT_REQUIRED_TAPS,
    private val maxIntervalMs: Long = DEFAULT_MAX_INTERVAL_MS,
    private val maxWindowMs: Long = DEFAULT_MAX_WINDOW_MS,
) {
    init {
        require(requiredTaps > 0) { "requiredTaps must be > 0" }
        require(maxIntervalMs > 0) { "maxIntervalMs must be > 0" }
        require(maxWindowMs > 0) { "maxWindowMs must be > 0" }
    }

    private val timestamps = ArrayDeque<Long>(requiredTaps)

    fun onTap(nowMs: Long): Boolean {
        if (timestamps.isNotEmpty()) {
            val last = timestamps.last()
            if (nowMs < last || nowMs - last > maxIntervalMs) {
                timestamps.clear()
            }
        }
        timestamps.addLast(nowMs)
        while (timestamps.size > requiredTaps) {
            timestamps.removeFirst()
        }
        while (timestamps.isNotEmpty() && nowMs - timestamps.first() > maxWindowMs) {
            timestamps.removeFirst()
        }
        if (timestamps.size >= requiredTaps) {
            timestamps.clear()
            return true
        }
        return false
    }

    fun reset() {
        timestamps.clear()
    }

    companion object {
        const val DEFAULT_REQUIRED_TAPS = 5
        const val DEFAULT_MAX_INTERVAL_MS = 600L
        const val DEFAULT_MAX_WINDOW_MS = 2000L
    }
}
