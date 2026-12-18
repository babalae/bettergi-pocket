package com.bettergi.pocket.mapmask

import android.os.SystemClock
import android.util.Log
import com.bettergi.pocket.BuildConfig
import com.bettergi.pocket.input.ActionEmitter
import com.bettergi.pocket.pathing.PathingLayout
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.map.BigMapTeyvat256Layer
import com.bettergi.pocket.pathing.map.MapManager
import com.bettergi.pocket.pathing.map.MapTypes
import com.bettergi.pocket.pathing.map.SceneBaseMap
import com.bettergi.pocket.pathing.map.SceneMap
import com.bettergi.pocket.pathing.map.TeyvatMap
import com.bettergi.pocket.pathing.match.template.MiniMapMatchConfig
import com.bettergi.pocket.pathing.minimap.MiniMapLocator
import com.bettergi.pocket.pathing.navigation.NavigationInstance
import com.bettergi.pocket.pathing.settings.PathingSettingsRepository
import com.bettergi.pocket.pathing.vision.PathingVision
import com.bettergi.pocket.recognition.IntRect
import com.bettergi.pocket.settings.TriggerSettings
import com.bettergi.pocket.trigger.FeatureTick
import com.bettergi.pocket.trigger.TriggerFeature
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.min

/**
 * 地图遮罩触发器：驱动大地图与小地图的异步定位并更新 [MapMaskState]。
 * 来源：BGI `GameTask/MapMask/MapMaskTrigger.cs`。
 */
class MapMaskFeature(
    private val mapState: MapMaskState,
    private val vision: PathingVision,
    private val loadLayout: () -> PathingLayout?,
    private val pathingSettings: PathingSettingsRepository,
    private val genshinInForeground: () -> Boolean? = { true },
    private val logger: MapMaskLogger? = null,
) : TriggerFeature {
    override val key: String = "MapMask"

    private class BigMapWorkItem(
        val greyMat: Mat,
        val matchMethod: String,
        val screenWidth: Int,
        val screenHeight: Int,
    ) {
        fun release() {
            greyMat.release()
        }
    }

    private class MiniMapWorkItem(
        val miniMapMat: Mat,
        val matchMethod: String,
        val miniMapScreenRect: IntRect,
        val screenWidth: Int,
        val screenHeight: Int,
    ) {
        fun release() {
            miniMapMat.release()
        }
    }

    private val stabilityDetector = TemplateMatchStabilityDetector()
    private val navigationInstance = NavigationInstance()
    private val prevRectLock = Any()
    private var prevRect: Rect = Rect(0, 0, 0, 0)
    private var stableCount = 0
    private var prevExecuteMs = 0L
    private var cachedLocator: MiniMapLocator? = null

    private var lastHeartbeatMs = 0L
    private var lastStateTag: String = ""
    private var lastBigMapLogMs = 0L
    private var lastMiniMapLogMs = 0L

    private val pendingBigMap = AtomicReference<BigMapWorkItem?>(null)
    private val bigMapWorkerRunning = AtomicBoolean(false)
    private val pendingMiniMap = AtomicReference<MiniMapWorkItem?>(null)
    private val miniMapWorkerRunning = AtomicBoolean(false)
    private val workerPool = Executors.newFixedThreadPool(2)

    @Volatile
    private var active = false

    override fun isEnabled(settings: TriggerSettings): Boolean {
        val enabled = BuildConfig.PATHING_ENABLED && settings.screenShareEnabled && settings.mapMaskEnabled
        if (!enabled && active) {
            onDisabled()
        }
        return enabled
    }

    fun onDisabled() {
        val wasActive = active
        active = false
        pendingBigMap.getAndSet(null)?.release()
        pendingMiniMap.getAndSet(null)?.release()
        synchronized(prevRectLock) {
            prevRect = Rect(0, 0, 0, 0)
        }
        stableCount = 0
        lastStateTag = ""
        stabilityDetector.reset()
        navigationInstance.reset()
        mapState.reset()
        if (wasActive) {
            logger?.info("触发器已停用并重置状态")
        }
    }

    fun release() {
        onDisabled()
        workerPool.shutdownNow()
        stabilityDetector.close()
    }

    override fun onTick(tick: FeatureTick, settings: TriggerSettings, actions: ActionEmitter) {
        if (!BuildConfig.PATHING_ENABLED || !settings.screenShareEnabled || !settings.mapMaskEnabled) {
            onDisabled()
            return
        }
        val justActivated = !active
        active = true
        if (justActivated) {
            logger?.info(
                "触发器启动 vision=${vision.javaClass.simpleName} assetsReady=${MapManager.assets != null} miniMap=${settings.miniMapMaskEnabled}",
            )
        }

        val now = SystemClock.elapsedRealtime()
        if (now - prevExecuteMs < MIN_INTERVAL_MS) return
        prevExecuteMs = now

        val fg = genshinInForeground()
        if (fg == false) {
            logTickState(now, "fg=false", "原神不在前台(fg=false)，跳过识别")
            mapState.reset()
            return
        }

        val content = tick.content
        if (content == null) {
            logTickState(now, "content=null", "本拍未获取到画面(content=null)")
            return
        }
        // 宽 > 1920 时 CaptureContent.fromBgr 会通过 deriveTo1080P() 释放 nativeRegion.srcMat，
        // 有效图像位于 captureRectArea.srcMat；小地图浮窗屏幕坐标则按原生屏宽/高换算。
        val frameBgr = content.captureRectArea.srcMat.takeUnless { it.empty() }
            ?: content.nativeRegion.srcMat
        if (frameBgr.empty()) {
            logTickState(now, "emptyMat", "画面 Mat 为空 (screen=${tick.screenWidth}x${tick.screenHeight})")
            return
        }

        try {
            val inBigMap = vision.isInBigMap(frameBgr)
            val matchMethod = pathingSettings.get().mapMatchingMethod.value
            var clearMiniMapViewport: MapViewport? = null

            if (inBigMap) {
                val grey1080 = to1080pGray(frameBgr)
                try {
                    val isStable = stabilityDetector.isStable(grey1080)
                    if (isStable) {
                        stableCount++
                        if (stableCount >= 20) stableCount = 0
                    } else {
                        stableCount = 0
                    }
                    logTickState(
                        now,
                        "bigMap",
                        "识别到大地图 ${frameBgr.cols()}x${frameBgr.rows()}(screen=${tick.screenWidth}x${tick.screenHeight}) fg=$fg stable=$isStable($stableCount) sim=${"%.3f".format(stabilityDetector.lastSimilarity)}",
                    )

                    if (stableCount == 0) {
                        enqueueBigMap(BigMapWorkItem(grey1080.clone(), matchMethod, tick.screenWidth, tick.screenHeight))
                    }
                } finally {
                    grey1080.release()
                }
                clearMiniMapViewport = MapViewport.EMPTY
            } else {
                synchronized(prevRectLock) {
                    prevRect = Rect(0, 0, 0, 0)
                }
                stableCount = 0
                if (settings.miniMapMaskEnabled) {
                    val inMainUi = vision.isInMainUi(frameBgr)
                    if (inMainUi) {
                        val locator = getMiniMapLocator()
                        val screenRect = locator?.nativeRect(tick.screenWidth, tick.screenHeight)
                        val miniMap = if (screenRect != null) locator.extract(frameBgr) else null
                        logTickState(
                            now,
                            "mainUi",
                            "主界面小地图 ${frameBgr.cols()}x${frameBgr.rows()}(screen=${tick.screenWidth}x${tick.screenHeight}) fg=$fg roi=$screenRect method=$matchMethod",
                        )
                        if (miniMap != null && screenRect != null) {
                            enqueueMiniMap(MiniMapWorkItem(miniMap, matchMethod, screenRect, tick.screenWidth, tick.screenHeight))
                        } else {
                            miniMap?.release()
                            clearMiniMapViewport = MapViewport.EMPTY
                        }
                    } else {
                        logTickState(
                            now,
                            "otherUi",
                            "非大地图且非主界面 ${frameBgr.cols()}x${frameBgr.rows()}(screen=${tick.screenWidth}x${tick.screenHeight}) fg=$fg (miniMapMask=true)",
                        )
                        clearMiniMapViewport = MapViewport.EMPTY
                    }
                } else {
                    logTickState(
                        now,
                        "notBigMap",
                        "未识别到大地图 ${frameBgr.cols()}x${frameBgr.rows()}(screen=${tick.screenWidth}x${tick.screenHeight}) fg=$fg (miniMapMask=false)",
                    )
                    clearMiniMapViewport = MapViewport.EMPTY
                }
            }

            mapState.update(
                isInBigMap = inBigMap,
                bigMapViewport = if (inBigMap) null else MapViewport.EMPTY,
                miniMapViewport = clearMiniMapViewport,
                screenWidth = tick.screenWidth,
                screenHeight = tick.screenHeight,
            )
        } catch (e: Exception) {
            logger?.error("帧处理异常", e)
            Log.e(TAG, "地图遮罩帧处理异常", e)
        }
    }

    private fun logTickState(now: Long, tag: String, message: String) {
        if (tag != lastStateTag || now - lastHeartbeatMs >= HEARTBEAT_LOG_MS) {
            lastStateTag = tag
            lastHeartbeatMs = now
            logger?.info(message)
        }
    }

    private fun getMiniMapLocator(): MiniMapLocator? {
        cachedLocator?.let { return it }
        val layout = try {
            loadLayout()
        } catch (e: Exception) {
            logger?.error("加载 layout.json 失败", e)
            null
        } ?: return null
        val miniMap = layout.miniMap ?: return null
        return MiniMapLocator(miniMap).also { cachedLocator = it }
    }

    private fun enqueueBigMap(item: BigMapWorkItem) {
        pendingBigMap.getAndSet(item)?.release()
        if (bigMapWorkerRunning.compareAndSet(false, true)) {
            workerPool.execute(::bigMapWorkerLoop)
        }
    }

    private fun enqueueMiniMap(item: MiniMapWorkItem) {
        pendingMiniMap.getAndSet(item)?.release()
        if (miniMapWorkerRunning.compareAndSet(false, true)) {
            workerPool.execute(::miniMapWorkerLoop)
        }
    }

    private fun bigMapWorkerLoop() {
        while (true) {
            val item = pendingBigMap.getAndSet(null)
            if (item == null) {
                bigMapWorkerRunning.set(false)
                if (pendingBigMap.get() != null && bigMapWorkerRunning.compareAndSet(false, true)) {
                    continue
                }
                return
            }
            try {
                processBigMap(item)
            } catch (e: Exception) {
                logger?.error("大地图定位异常", e)
                Log.e(TAG, "大地图定位异步计算异常", e)
            } finally {
                item.release()
            }
        }
    }

    private fun miniMapWorkerLoop() {
        while (true) {
            val item = pendingMiniMap.getAndSet(null)
            if (item == null) {
                miniMapWorkerRunning.set(false)
                if (pendingMiniMap.get() != null && miniMapWorkerRunning.compareAndSet(false, true)) {
                    continue
                }
                return
            }
            try {
                processMiniMap(item)
            } catch (e: Exception) {
                logger?.error("小地图定位异常", e)
                Log.e(TAG, "小地图定位异步计算异常", e)
            } finally {
                item.release()
            }
        }
    }

    private fun processBigMap(item: BigMapWorkItem) {
        if (!active) return
        val assets = MapManager.assets
        if (assets == null) {
            logger?.warn("大地图定位跳过: MapManager.assets 为空")
            return
        }
        val started = SystemClock.elapsedRealtime()
        val sceneMap = MapManager.getMap(MapTypes.Teyvat, item.matchMethod) as? SceneBaseMap
        if (sceneMap == null) {
            logger?.warn("大地图定位跳过: sceneMap 类型不匹配")
            return
        }
        val prev = synchronized(prevRectLock) { prevRect }
        val rect256 = BigMapTeyvat256Layer.getInstance(sceneMap, assets).getBigMapRect(item.greyMat, prev)
        val cost = SystemClock.elapsedRealtime() - started
        if (rect256.width <= 0 || rect256.height <= 0) {
            if (started - lastBigMapLogMs >= WORKER_LOG_MS) {
                lastBigMapLogMs = started
                logger?.warn("大地图 SIFT 未匹配到视口 (${cost}ms) grey=${item.greyMat.cols()}x${item.greyMat.rows()}")
            }
            return
        }
        if (rect256.width < 50 || rect256.height < 40 || rect256.width > 3000 || rect256.height > 1800) {
            synchronized(prevRectLock) { prevRect = Rect(0, 0, 0, 0) }
            logger?.warn("大地图视口异常被过滤: rect256=$rect256 (${cost}ms)")
            return
        }
        synchronized(prevRectLock) { prevRect = rect256 }
        if (!active) return
        val s = TeyvatMap.BIG_MAP_256_SCALE_TO_2048.toDouble()
        val rect2048 = MapViewport(
            x = rect256.x * s,
            y = rect256.y * s,
            width = rect256.width * s,
            height = rect256.height * s,
        )
        if (started - lastBigMapLogMs >= WORKER_LOG_MS) {
            lastBigMapLogMs = started
            logger?.info("大地图定位成功 rect256=${rect256.x},${rect256.y},${rect256.width}x${rect256.height} (${cost}ms)")
        }
        mapState.update(
            bigMapViewport = rect2048,
            screenWidth = item.screenWidth,
            screenHeight = item.screenHeight,
        )
    }

    private fun processMiniMap(item: MiniMapWorkItem) {
        if (!active) return
        if (MapManager.assets == null) {
            logger?.warn("小地图定位跳过: MapManager.assets 为空")
            return
        }
        val started = SystemClock.elapsedRealtime()
        val match = navigationInstance.getPositionStableWithResult(item.miniMapMat, MapTypes.Teyvat.name, item.matchMethod)
        val cost = SystemClock.elapsedRealtime() - started
        if (!active) return
        if (match != null) {
            val sceneMap = MapManager.getMap(MapTypes.Teyvat, item.matchMethod)
            val viewport = createMiniMapViewport(match.first, match.second, sceneMap)
            if (started - lastMiniMapLogMs >= WORKER_LOG_MS) {
                lastMiniMapLogMs = started
                logger?.info("小地图定位成功 pos=(${"%.1f".format(match.first.x)},${"%.1f".format(match.first.y)}) scale=${match.second} (${cost}ms)")
            }
            mapState.update(
                miniMapViewport = viewport,
                miniMapScreenRect = item.miniMapScreenRect,
                screenWidth = item.screenWidth,
                screenHeight = item.screenHeight,
            )
        } else {
            if (started - lastMiniMapLogMs >= WORKER_LOG_MS) {
                lastMiniMapLogMs = started
                logger?.warn("小地图定位失败 (${cost}ms) method=${item.matchMethod}")
            }
            mapState.update(miniMapViewport = MapViewport.EMPTY)
        }
    }

    companion object {
        private const val TAG = "BetterGI.MapMask"
        private const val MIN_INTERVAL_MS = 50L
        private const val HEARTBEAT_LOG_MS = 3000L
        private const val WORKER_LOG_MS = 2000L

        /** 缩放到不超过 1080p 内容尺度并转灰度，匹配 `BigMapTeyvat256Layer` 输入口径。 */
        internal fun to1080pGray(bgr: Mat): Mat {
            val k = min(bgr.cols() / 1920.0, bgr.rows() / 1080.0)
            val source = if (k > 1.0) {
                val dst = Mat()
                Imgproc.resize(bgr, dst, Size(bgr.cols() / k, bgr.rows() / k), 0.0, 0.0, Imgproc.INTER_AREA)
                dst
            } else {
                bgr
            }
            val gray = Mat()
            try {
                Imgproc.cvtColor(source, gray, Imgproc.COLOR_BGR2GRAY)
                return gray
            } finally {
                if (source !== bgr) source.release()
            }
        }

        /**
         * 将小地图定位中心及显示范围转换为场景原生图像视口。
         * 来源：BGI `MapMaskTrigger.CreateMiniMapViewport`。
         */
        internal fun createMiniMapViewport(center: Point2f, layerScale: Float?, map: SceneMap): MapViewport {
            val scale = (layerScale ?: 1f).toDouble().takeIf { it > 0.0 } ?: 1.0
            val worldUnitsPerScreenPixel =
                MiniMapMatchConfig.EXACT_SIZE.toDouble() / MiniMapMatchConfig.ORIGINAL_SIZE.toDouble() / scale
            val origin = map.convertGenshinMapCoordinatesToImageCoordinates(Point2f(0f, 0f))
            val unit = map.convertGenshinMapCoordinatesToImageCoordinates(Point2f(1f, 0f))
            val size = MiniMapLocator.STANDARD_SIZE * worldUnitsPerScreenPixel * abs(unit.x - origin.x).toDouble()
            return MapViewport(
                x = center.x - size / 2.0,
                y = center.y - size / 2.0,
                width = size,
                height = size,
            )
        }
    }
}
