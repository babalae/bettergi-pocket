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
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 地图遮罩触发器：驱动大地图与小地图的异步定位并更新 [MapMaskState]。
 * 大地图采用「帧间相对位移快速预测（~30-40 FPS）+ 异步 SIFT 锚定前向纠偏」双通路，
 * 拖动地图时零等待跟随，SIFT 完成后自动按期间累计位移前向投影消除回弹。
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
        val generation: Long,
        val baseCumFracDx: Double,
        val baseCumFracDy: Double,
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

    private val motionTracker = BigMapMotionTracker()
    private val navigationInstance = NavigationInstance()

    private val viewportLock = Any()
    private var prevRect: Rect = Rect(0, 0, 0, 0)
    private var trackedViewport: MapViewport = MapViewport.EMPTY
    private var trackingGeneration: Long = 0L
    private var cumFracDx: Double = 0.0
    private var cumFracDy: Double = 0.0
    private var lastSiftEnqueueMs: Long = 0L
    private var lastBigMapApplyMs: Long = 0L
    private var lastSiftCumDx: Double = 0.0
    private var lastSiftCumDy: Double = 0.0
    private var needsStationaryRefine: Boolean = false

    private var prevExecuteMs = 0L
    private var lastFrameSequence = -1L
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

    @Volatile
    private var inBigMapNow = false

    override fun isEnabled(settings: TriggerSettings): Boolean {
        val enabled = BuildConfig.PATHING_ENABLED && settings.screenShareEnabled && settings.mapMaskEnabled
        if (!enabled && active) {
            onDisabled()
        }
        return enabled
    }

    override fun preferredTickIntervalMs(settings: TriggerSettings): Long? {
        return if (active && inBigMapNow) BIG_MAP_TICK_INTERVAL_MS else null
    }

    fun onDisabled() {
        val wasActive = active
        active = false
        inBigMapNow = false
        pendingBigMap.getAndSet(null)?.release()
        pendingMiniMap.getAndSet(null)?.release()
        resetBigMapTracking()
        lastFrameSequence = -1L
        lastStateTag = ""
        navigationInstance.reset()
        mapState.reset()
        if (wasActive) {
            logger?.info("触发器已停用并重置状态")
        }
    }

    fun release() {
        onDisabled()
        workerPool.shutdownNow()
        motionTracker.close()
    }

    private fun resetBigMapTracking() {
        synchronized(viewportLock) {
            prevRect = Rect(0, 0, 0, 0)
            trackedViewport = MapViewport.EMPTY
            trackingGeneration++
            cumFracDx = 0.0
            cumFracDy = 0.0
            lastSiftEnqueueMs = 0L
            lastBigMapApplyMs = 0L
            lastSiftCumDx = 0.0
            lastSiftCumDy = 0.0
            needsStationaryRefine = false
        }
        motionTracker.reset()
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
        val minInterval = if (inBigMapNow) BIG_MAP_MIN_INTERVAL_MS else IDLE_MIN_INTERVAL_MS
        if (now - prevExecuteMs < minInterval) return
        prevExecuteMs = now

        val fg = genshinInForeground()
        if (fg == false) {
            inBigMapNow = false
            resetBigMapTracking()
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
        // 有效图像位于 captureRectArea；复用其 cacheGreyMatSafe 避免每帧重复 BGR->Gray 转换。
        val activeRegion = if (!content.captureRectArea.srcMat.empty()) content.captureRectArea else content.nativeRegion
        val frameBgr = activeRegion.srcMat
        if (frameBgr.empty()) {
            logTickState(now, "emptyMat", "画面 Mat 为空 (screen=${tick.screenWidth}x${tick.screenHeight})")
            return
        }

        // 静止复用缓存帧时（相同 sequence）且已锁定大地图，跳过重复检测与追踪
        if (tick.frameSequence > 0L && tick.frameSequence == lastFrameSequence && inBigMapNow) {
            val hasLock = synchronized(viewportLock) { !trackedViewport.isEmpty && !needsStationaryRefine }
            if (hasLock) return
        }
        lastFrameSequence = tick.frameSequence

        try {
            val frameGray = activeRegion.cacheGreyMatSafe
            val inBigMap = vision.isInBigMap(frameGray)
            inBigMapNow = inBigMap
            val matchMethod = pathingSettings.get().mapMatchingMethod.value
            var clearMiniMapViewport: MapViewport? = null
            var predictedBigMapViewport: MapViewport? = null

            if (inBigMap) {
                val grey1080 = to1080pGray(frameGray)
                try {
                    val track = motionTracker.track(grey1080)
                    var shouldEnqueueSift = false
                    var gen = 0L
                    var baseDx = 0.0
                    var baseDy = 0.0

                    synchronized(viewportLock) {
                        if (track.tracked) {
                            if (track.moved) {
                                needsStationaryRefine = true
                                if (!trackedViewport.isEmpty) {
                                    cumFracDx += track.fracDx
                                    cumFracDy += track.fracDy
                                    trackedViewport = trackedViewport.shiftByScreenFraction(track.fracDx, track.fracDy)
                                    prevRect = viewport2048ToRect256(trackedViewport)
                                    predictedBigMapViewport = trackedViewport
                                }
                                val driftSinceSift = hypot(cumFracDx - lastSiftCumDx, cumFracDy - lastSiftCumDy)
                                if (trackedViewport.isEmpty ||
                                    now - lastSiftEnqueueMs >= SIFT_MOVING_REFRESH_MS ||
                                    driftSinceSift >= SIFT_DRIFT_REFRESH_FRAC
                                ) {
                                    shouldEnqueueSift = true
                                }
                            } else {
                                // 拖动刚停稳时做一次 SIFT 精校准；未锁定时立即定位
                                if (trackedViewport.isEmpty || needsStationaryRefine) {
                                    needsStationaryRefine = false
                                    shouldEnqueueSift = true
                                }
                            }
                        } else {
                            // 首帧、缩放或快速跳转：重置连续位移代际并立即 SIFT 定位
                            trackingGeneration++
                            cumFracDx = 0.0
                            cumFracDy = 0.0
                            lastSiftCumDx = 0.0
                            lastSiftCumDy = 0.0
                            needsStationaryRefine = false
                            shouldEnqueueSift = true
                        }

                        if (shouldEnqueueSift) {
                            gen = trackingGeneration
                            baseDx = cumFracDx
                            baseDy = cumFracDy
                            lastSiftEnqueueMs = now
                            lastSiftCumDx = cumFracDx
                            lastSiftCumDy = cumFracDy
                        }
                    }

                    logTickState(
                        now,
                        "bigMap",
                        "识别到大地图 ${frameBgr.cols()}x${frameBgr.rows()}(screen=${tick.screenWidth}x${tick.screenHeight}) fg=$fg tracked=${track.tracked} moved=${track.moved} conf=${"%.3f".format(track.confidence)}",
                    )

                    if (shouldEnqueueSift) {
                        enqueueBigMap(
                            BigMapWorkItem(
                                greyMat = grey1080.clone(),
                                matchMethod = matchMethod,
                                screenWidth = tick.screenWidth,
                                screenHeight = tick.screenHeight,
                                generation = gen,
                                baseCumFracDx = baseDx,
                                baseCumFracDy = baseDy,
                            ),
                        )
                    }
                } finally {
                    if (grey1080 !== frameGray) grey1080.release()
                }
                clearMiniMapViewport = MapViewport.EMPTY
            } else {
                resetBigMapTracking()
                if (settings.miniMapMaskEnabled) {
                    val inMainUi = vision.isInMainUi(frameGray)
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
                bigMapViewport = if (inBigMap) predictedBigMapViewport else MapViewport.EMPTY,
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
        if (!active || !inBigMapNow) return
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
        val prev = synchronized(viewportLock) { prevRect }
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
            synchronized(viewportLock) { prevRect = Rect(0, 0, 0, 0) }
            logger?.warn("大地图视口异常被过滤: rect256=$rect256 (${cost}ms)")
            return
        }
        if (!active || !inBigMapNow) return

        val s = TeyvatMap.BIG_MAP_256_SCALE_TO_2048.toDouble()
        val rawViewport2048 = MapViewport(
            x = rect256.x * s,
            y = rect256.y * s,
            width = rect256.width * s,
            height = rect256.height * s,
        )

        val now = SystemClock.elapsedRealtime()
        val finalViewport: MapViewport? = synchronized(viewportLock) {
            if (item.generation == trackingGeneration) {
                // 把 SIFT 异步计算期间发生的连续拖动位移前向投影到当前帧，消除回弹
                val deltaDx = cumFracDx - item.baseCumFracDx
                val deltaDy = cumFracDy - item.baseCumFracDy
                val projected = rawViewport2048.shiftByScreenFraction(deltaDx, deltaDy)
                trackedViewport = projected
                prevRect = viewport2048ToRect256(projected)
                lastBigMapApplyMs = now
                projected
            } else if (trackedViewport.isEmpty || pendingBigMap.get() == null || now - lastBigMapApplyMs >= STALE_FORCE_APPLY_MS) {
                // 连续缩放/跳转时队列可能持续非空，定期强制落地最新完成的锚点避免视口饥饿冻结
                trackedViewport = rawViewport2048
                prevRect = rect256
                lastBigMapApplyMs = now
                rawViewport2048
            } else {
                null
            }
        }
        if (finalViewport == null) return

        if (started - lastBigMapLogMs >= WORKER_LOG_MS) {
            lastBigMapLogMs = started
            logger?.info("大地图定位成功 rect256=${rect256.x},${rect256.y},${rect256.width}x${rect256.height} (${cost}ms)")
        }
        mapState.update(
            bigMapViewport = finalViewport,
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
        private const val BIG_MAP_TICK_INTERVAL_MS = 25L
        private const val BIG_MAP_MIN_INTERVAL_MS = 16L
        private const val IDLE_MIN_INTERVAL_MS = 50L
        private const val SIFT_MOVING_REFRESH_MS = 350L
        private const val SIFT_DRIFT_REFRESH_FRAC = 0.25
        private const val STALE_FORCE_APPLY_MS = 120L
        private const val HEARTBEAT_LOG_MS = 3000L
        private const val WORKER_LOG_MS = 2000L

        internal fun viewport2048ToRect256(viewport: MapViewport): Rect {
            if (viewport.isEmpty) return Rect(0, 0, 0, 0)
            val s = TeyvatMap.BIG_MAP_256_SCALE_TO_2048.toDouble()
            return Rect(
                (viewport.x / s).roundToInt(),
                (viewport.y / s).roundToInt(),
                (viewport.width / s).roundToInt().coerceAtLeast(1),
                (viewport.height / s).roundToInt().coerceAtLeast(1),
            )
        }

        /** 缩放到不超过 1080p 内容尺度并转灰度，匹配 `BigMapTeyvat256Layer` 输入口径。 */
        internal fun to1080pGray(src: Mat): Mat {
            val k = min(src.cols() / 1920.0, src.rows() / 1080.0)
            val resized = if (k > 1.0) {
                val dst = Mat()
                Imgproc.resize(src, dst, Size(src.cols() / k, src.rows() / k), 0.0, 0.0, Imgproc.INTER_AREA)
                dst
            } else {
                src
            }
            if (resized.channels() == 1) {
                return resized
            }
            val gray = Mat()
            try {
                Imgproc.cvtColor(resized, gray, Imgproc.COLOR_BGR2GRAY)
                return gray
            } finally {
                if (resized !== src) resized.release()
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
