package com.bettergi.pocket.mapmask

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 地图遮罩诊断日志：同时输出到 Logcat、应用内悬浮日志窗，以及应用 data 目录下的日志文件。
 * 文件位置：
 * - 外部应用数据目录：Android/data/<pkg>/files/logs/map_mask.log
 * - 内部应用数据目录：/data/data/<pkg>/files/logs/map_mask.log
 */
class MapMaskLogger(
    context: Context,
    private val overlayLog: (String) -> Unit,
) {
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA)
    private val logFiles: List<File>

    init {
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
        logFiles = files
    }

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
        val fullMsg = if (throwable != null) {
            "$message (${throwable.javaClass.simpleName}: ${throwable.message})"
        } else {
            message
        }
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

        val ts = synchronized(lock) { timeFormat.format(Date()) }
        val line = buildString {
            append(ts).append(" [").append(level).append("] ").append(fullMsg).append('\n')
            if (throwable != null) {
                append(Log.getStackTraceString(throwable))
                if (!endsWith('\n')) append('\n')
            }
        }
        synchronized(lock) {
            for (file in logFiles) {
                appendLine(file, line)
            }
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
    }
}
