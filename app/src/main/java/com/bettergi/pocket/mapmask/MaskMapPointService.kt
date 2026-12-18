package com.bettergi.pocket.mapmask

import android.content.Context
import com.bettergi.pocket.pathing.map.TeyvatMap
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 地图遮罩点位服务：统一封装米游社、HoYoLab 和空荧酒馆三个数据源，带 5 小时内存缓存。
 * 来源：BGI `Service/MaskMapPointService.cs`。
 */
class MaskMapPointService(private val api: MapMaskApiClient) {
    constructor(context: Context) : this(MapMaskApiClient(File(context.cacheDir, "map_mask")))

    private data class CacheEntry<T>(val value: T, val expiresAtMs: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry<Any>>()

    fun getLabelCategories(config: MapMaskConfig): List<MaskMapPointLabel> {
        return when (config.provider) {
            MapPointApiProvider.KongyingTavern -> getKongyingLabelCategories()
            MapPointApiProvider.MihoyoMap, MapPointApiProvider.HoYoLab -> getMihoyoLabelCategories(config)
        }
    }

    fun getPoints(config: MapMaskConfig, selectedItems: List<MaskMapPointLabel>): MaskMapPointsResult {
        if (selectedItems.isEmpty()) return MaskMapPointsResult()
        return when (config.provider) {
            MapPointApiProvider.KongyingTavern -> getKongyingPoints(selectedItems)
            MapPointApiProvider.MihoyoMap, MapPointApiProvider.HoYoLab -> getMihoyoPoints(config, selectedItems)
        }
    }

    fun getPointInfo(config: MapMaskConfig, point: MaskMapPoint): MaskMapPointInfo {
        return when (config.provider) {
            MapPointApiProvider.KongyingTavern -> getKongyingPointInfo(point)
            MapPointApiProvider.MihoyoMap, MapPointApiProvider.HoYoLab -> getMihoyoPointInfo(config, point)
        }
    }

    private fun getMihoyoLabelCategories(config: MapMaskConfig): List<MaskMapPointLabel> {
        val key = "label-tree:${config.dataSourceKey()}"
        return getOrLoad(key) { api.getMihoyoLabelTree(config.provider, config.hoYoLabLanguage) }
    }

    private fun getMihoyoPoints(
        config: MapMaskConfig,
        selectedItems: List<MaskMapPointLabel>,
    ): MaskMapPointsResult {
        val selectedIds = selectedItems.map { it.labelId }.toHashSet()
        val parentIds = selectedItems.mapNotNull { it.parentId.toIntOrNull() }.distinct().sorted()
        val labels = selectedItems.distinctBy { it.labelId }.map {
            MaskMapPointLabel(labelId = it.labelId, labelIds = listOf(it.labelId), name = it.name, iconUrl = it.iconUrl)
        }
        if (parentIds.isEmpty()) return MaskMapPointsResult(labels = labels, points = emptyList())

        val cacheKey = "point-list:${config.dataSourceKey()}:${parentIds.joinToString(",")}"
        val rawPoints = getOrLoad(cacheKey) {
            api.getMihoyoPointList(config.provider, config.hoYoLabLanguage, parentIds)
        }
        val points = rawPoints
            .asSequence()
            .filter { it.labelId.toString() in selectedIds }
            .map { raw ->
                val (gameX, gameY) = GameWebMapCoordinateConverter.mysWebToGame(raw.xPos, raw.yPos)
                val (imageX, imageY) = gameToTeyvatImage(gameX, gameY)
                MaskMapPoint(
                    id = raw.id.toString(),
                    x = raw.xPos,
                    y = raw.yPos,
                    gameX = gameX,
                    gameY = gameY,
                    imageX = imageX,
                    imageY = imageY,
                    labelId = raw.labelId.toString(),
                )
            }
            .toList()
        return MaskMapPointsResult(labels = labels, points = points)
    }

    private fun getMihoyoPointInfo(config: MapMaskConfig, point: MaskMapPoint): MaskMapPointInfo {
        val pointId = point.id.toIntOrNull() ?: return MaskMapPointInfo(text = "点位 ID 非法: ${point.id}")
        return try {
            api.getMihoyoPointInfo(config.provider, config.hoYoLabLanguage, pointId)
        } catch (_: Exception) {
            MaskMapPointInfo(text = "查询失败")
        }
    }

    private fun getKongyingLabelCategories(): List<MaskMapPointLabel> {
        val iconById = getOrLoad("kongying:icons") { api.getKongyingIconMap() }
        val items = getOrLoad("kongying:item-types") { api.getKongyingItemTypes() }

        val grouped = KONGYING_FIRST_LAYER.associate { def ->
            def.id to LinkedHashMap<String, KongyingAccumulator>()
        }
        for (item in items) {
            val iconUrl = item.iconId?.let { iconById[it] }.orEmpty()
            for (typeId in item.typeIds) {
                val byName = grouped[typeId] ?: continue
                val acc = byName.getOrPut(item.name) {
                    KongyingAccumulator(item.id, mutableListOf(), iconUrl, 0)
                }
                acc.ids.add(item.id)
                acc.pointCount += item.count
                if (item.id < acc.minId) acc.minId = item.id
            }
        }

        return KONGYING_FIRST_LAYER.map { def ->
            val parentId = def.id.toString()
            val children = grouped[def.id].orEmpty().entries
                .map { (name, acc) ->
                    val ids = acc.ids.distinct().sorted().map { it.toString() }
                    MaskMapPointLabel(
                        labelId = acc.minId.toString(),
                        labelIds = ids,
                        parentId = parentId,
                        name = name,
                        iconUrl = acc.iconUrl,
                        pointCount = acc.pointCount,
                    )
                }
                .sortedBy { it.name }
            MaskMapPointLabel(
                labelId = parentId,
                labelIds = listOf(parentId),
                parentId = "KongyingTavern",
                name = def.name,
                iconUrl = iconById[def.iconId].orEmpty(),
                pointCount = children.sumOf { it.pointCount },
                children = children,
            )
        }
    }

    private fun getKongyingPoints(selectedItems: List<MaskMapPointLabel>): MaskMapPointsResult {
        val selectedItemIdsInOrder = ArrayList<Long>()
        val seenIds = HashSet<Long>()
        val labelsById = LinkedHashMap<String, MaskMapPointLabel>()
        for (item in selectedItems) {
            for (idStr in item.effectiveLabelIds) {
                if (idStr.isBlank()) continue
                labelsById.putIfAbsent(
                    idStr,
                    MaskMapPointLabel(labelId = idStr, labelIds = listOf(idStr), name = item.name, iconUrl = item.iconUrl),
                )
                val id = idStr.toLongOrNull() ?: continue
                if (seenIds.add(id)) selectedItemIdsInOrder.add(id)
            }
        }
        val labels = labelsById.values.toList()
        if (selectedItemIdsInOrder.isEmpty()) {
            return MaskMapPointsResult(labels = labels, points = emptyList())
        }

        val markersByItemId = getKongyingMarkersByItemId()
        val markerById = LinkedHashMap<Long, Pair<MapMaskApiClient.KongyingMarker, Long>>()
        for (selectedItemId in selectedItemIdsInOrder) {
            val markers = markersByItemId[selectedItemId] ?: continue
            for (marker in markers) {
                if (!markerById.containsKey(marker.id)) {
                    markerById[marker.id] = marker to selectedItemId
                }
            }
        }

        val points = ArrayList<MaskMapPoint>(minOf(markerById.size, 4096))
        for ((markerId, pair) in markerById) {
            val (marker, labelItemId) = pair
            val pos = parseKongyingPosition(marker.position) ?: continue
            val (gameX, gameY) = GameWebMapCoordinateConverter.kongyingTavernToGame(pos.first, pos.second)
            val (imageX, imageY) = gameToTeyvatImage(gameX, gameY)
            points.add(
                MaskMapPoint(
                    id = markerId.toString(),
                    x = pos.first,
                    y = pos.second,
                    gameX = gameX,
                    gameY = gameY,
                    imageX = imageX,
                    imageY = imageY,
                    labelId = labelItemId.toString(),
                    videoUrls = if (marker.videoPath.isBlank()) emptyList()
                    else listOf(MaskMapLink(text = "", url = marker.videoPath)),
                ),
            )
        }
        return MaskMapPointsResult(labels = labels, points = points)
    }

    private fun getKongyingPointInfo(point: MaskMapPoint): MaskMapPointInfo {
        val markerId = point.id.toLongOrNull() ?: return MaskMapPointInfo(text = "点位 ID 非法: ${point.id}")
        val markerById = getOrLoad("kongying:markers-by-id") {
            getKongyingMarkerList().associateBy { it.id }
        }
        val marker = markerById[markerId] ?: return MaskMapPointInfo(text = "暂无描述")
        val text = marker.content.ifBlank { marker.title }.ifBlank { "暂无描述" }
        return MaskMapPointInfo(
            text = text,
            imageUrl = marker.picture,
            urlList = if (marker.videoPath.isBlank()) emptyList()
            else listOf(MaskMapLink(text = "", url = marker.videoPath)),
        )
    }

    private fun getKongyingMarkerList(): List<MapMaskApiClient.KongyingMarker> =
        getOrLoad("kongying:markers") { api.getKongyingMarkers() }

    private fun getKongyingMarkersByItemId(): Map<Long, List<MapMaskApiClient.KongyingMarker>> =
        getOrLoad("kongying:markers-by-item-id") {
            val markers = getKongyingMarkerList()
            val map = HashMap<Long, MutableList<MapMaskApiClient.KongyingMarker>>(4096)
            for (marker in markers) {
                if (marker.position.isBlank() || marker.itemIds.isEmpty()) continue
                for (itemId in marker.itemIds) {
                    map.getOrPut(itemId) { ArrayList() }.add(marker)
                }
            }
            map
        }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> getOrLoad(key: String, loader: () -> T): T {
        val now = System.currentTimeMillis()
        val cached = cache[key]
        if (cached != null && now < cached.expiresAtMs) {
            return cached.value as T
        }
        val value = loader()
        cache[key] = CacheEntry(value, now + CACHE_DURATION_MS)
        return value
    }

    private data class KongyingCategoryDef(val id: Long, val iconId: Long, val name: String)

    private data class KongyingAccumulator(
        var minId: Long,
        val ids: MutableList<Long>,
        val iconUrl: String,
        var pointCount: Int,
    )

    companion object {
        private const val CACHE_DURATION_MS = 5L * 60L * 60L * 1000L
        private const val TEYVAT_SCALE = TeyvatMap.TEYVAT_MAP_IMAGE_BLOCK_WIDTH / 1024.0

        private val KONGYING_FIRST_LAYER = listOf(
            KongyingCategoryDef(10L, 290L, "宝箱-品质"),
            KongyingCategoryDef(11L, 290L, "宝箱-获取"),
            KongyingCategoryDef(2L, 291L, "见闻"),
            KongyingCategoryDef(3L, 292L, "特产"),
            KongyingCategoryDef(4L, 293L, "矿物"),
            KongyingCategoryDef(5L, 294L, "怪物"),
            KongyingCategoryDef(6L, 295L, "食材"),
            KongyingCategoryDef(7L, 296L, "素材"),
            KongyingCategoryDef(8L, 297L, "家园"),
            KongyingCategoryDef(1L, 298L, "活动"),
        )

        /** 与 `TeyvatMap.convertGenshinMapCoordinatesToImageCoordinates` 一致，无需先加载大地图权重。 */
        internal fun gameToTeyvatImage(gameX: Double, gameY: Double): Pair<Double, Double> =
            (TeyvatMap.MAP_ORIGIN.x - gameX * TEYVAT_SCALE) to
                (TeyvatMap.MAP_ORIGIN.y - gameY * TEYVAT_SCALE)

        internal fun parseKongyingPosition(position: String): Pair<Double, Double>? {
            if (position.isBlank()) return null
            val parts = position.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size != 2) return null
            val x = parts[0].toDoubleOrNull() ?: return null
            val y = parts[1].toDoubleOrNull() ?: return null
            return x to y
        }
    }
}
