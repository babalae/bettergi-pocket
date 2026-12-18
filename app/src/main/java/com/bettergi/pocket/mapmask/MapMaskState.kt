package com.bettergi.pocket.mapmask

import com.bettergi.pocket.recognition.IntRect
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 地图遮罩窗口状态存储：线程安全，按字段合并快照，内容不变不通知。
 * 来源：BGI `Core/Mask/MaskWindowMapState.cs`。
 */
class MapMaskState {
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(MaskWindowMapSnapshot) -> Unit>()

    @Volatile
    var current: MaskWindowMapSnapshot = MaskWindowMapSnapshot.EMPTY
        private set

    fun addListener(listener: (MaskWindowMapSnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (MaskWindowMapSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun update(
        isInBigMap: Boolean? = null,
        bigMapViewport: MapViewport? = null,
        miniMapViewport: MapViewport? = null,
        miniMapScreenRect: IntRect? = null,
        clearMiniMapScreenRect: Boolean = false,
        screenWidth: Int? = null,
        screenHeight: Int? = null,
    ) {
        val next: MaskWindowMapSnapshot
        synchronized(lock) {
            val cur = current
            next = MaskWindowMapSnapshot(
                isInBigMap = isInBigMap ?: cur.isInBigMap,
                bigMapViewport = bigMapViewport ?: cur.bigMapViewport,
                miniMapViewport = miniMapViewport ?: cur.miniMapViewport,
                miniMapScreenRect = if (clearMiniMapScreenRect) null else (miniMapScreenRect ?: cur.miniMapScreenRect),
                screenWidth = screenWidth ?: cur.screenWidth,
                screenHeight = screenHeight ?: cur.screenHeight,
            )
            if (next == cur) return
            current = next
        }
        listeners.forEach { it(next) }
    }

    fun reset() {
        synchronized(lock) {
            if (current == MaskWindowMapSnapshot.EMPTY) return
            current = MaskWindowMapSnapshot.EMPTY
        }
        listeners.forEach { it(MaskWindowMapSnapshot.EMPTY) }
    }
}
