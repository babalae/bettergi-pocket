package com.bettergi.pocket.mapmask

import com.bettergi.pocket.recognition.IntRect

enum class MapPointApiProvider(val displayName: String) {
    MihoyoMap("米游社大地图"),
    KongyingTavern("空荧酒馆"),
    HoYoLab("HoYoLab"),
    ;

    companion object {
        fun fromName(name: String?): MapPointApiProvider =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: MihoyoMap
    }
}

object MapMaskLanguages {
    const val HOYOLAB_EN_US = "en-us"
    const val HOYOLAB_PT_PT = "pt-pt"
    const val HOYOLAB_ES_ES = "es-es"

    val options: List<Pair<String, String>> = listOf(
        HOYOLAB_EN_US to "English (en-us)",
        HOYOLAB_PT_PT to "Português (pt-pt)",
        HOYOLAB_ES_ES to "Español (es-es)",
    )

    fun normalize(lang: String?): String {
        val normalized = (lang ?: "").trim().replace('_', '-').replace(' ', '-').lowercase()
        return when (normalized) {
            HOYOLAB_PT_PT -> HOYOLAB_PT_PT
            HOYOLAB_ES_ES -> HOYOLAB_ES_ES
            HOYOLAB_EN_US -> HOYOLAB_EN_US
            else -> HOYOLAB_EN_US
        }
    }
}

/**
 * 游戏坐标与网页大地图坐标换算。
 * 来源：BGI `Model/MaskMap/GameWebMapCoordinateConverter.cs`。
 */
object GameWebMapCoordinateConverter {
    const val MYS_WEB_OFFSET_ORIGIN_X = -749.75
    const val MYS_WEB_OFFSET_ORIGIN_Y = 2322.0

    const val KONGYING_TAVERN_OFFSET_ORIGIN_X = 396.125
    const val KONGYING_TAVERN_OFFSET_ORIGIN_Y = -619.9375

    fun gameToMysWeb(gameX: Double, gameY: Double): Pair<Double, Double> =
        -(gameX - MYS_WEB_OFFSET_ORIGIN_X) to -(gameY - MYS_WEB_OFFSET_ORIGIN_Y)

    fun mysWebToGame(webX: Double, webY: Double): Pair<Double, Double> =
        (MYS_WEB_OFFSET_ORIGIN_X - webX) to (MYS_WEB_OFFSET_ORIGIN_Y - webY)

    fun kongyingTavernToGame(webX: Double, webY: Double): Pair<Double, Double> =
        (KONGYING_TAVERN_OFFSET_ORIGIN_X - webX / 4.0 * 3.0) to
            (KONGYING_TAVERN_OFFSET_ORIGIN_Y - webY / 4.0 * 3.0)
}

data class MaskMapLink(
    val text: String = "",
    val url: String = "",
) {
    val displayText: String get() = text.ifBlank { "视频攻略" }
}

data class MaskMapPoint(
    val id: String,
    val x: Double,
    val y: Double,
    val gameX: Double,
    val gameY: Double,
    val imageX: Double,
    val imageY: Double,
    val labelId: String,
    val videoUrls: List<MaskMapLink> = emptyList(),
    @Volatile var isHidden: Boolean = false,
)

data class MaskMapPointLabel(
    val labelId: String,
    val labelIds: List<String> = emptyList(),
    val parentId: String = "",
    val name: String = "",
    val iconUrl: String = "",
    val pointCount: Int = 0,
    val children: List<MaskMapPointLabel> = emptyList(),
) {
    val effectiveLabelIds: List<String>
        get() = if (labelIds.isNotEmpty()) labelIds else listOf(labelId)
}

data class MaskMapPointsResult(
    val labels: List<MaskMapPointLabel> = emptyList(),
    val points: List<MaskMapPoint> = emptyList(),
)

data class MaskMapPointInfo(
    val text: String = "",
    val imageUrl: String = "",
    val urlList: List<MaskMapLink> = emptyList(),
)

data class MapMaskSelectedLabelState(
    val id: String,
    val labelIds: List<String> = emptyList(),
    val parentId: String = "",
    val name: String = "",
    val iconUrl: String = "",
    val pointCount: Int = 0,
) {
    fun toLabel(): MaskMapPointLabel = MaskMapPointLabel(
        labelId = id,
        labelIds = labelIds.ifEmpty { listOf(id) },
        parentId = parentId,
        name = name,
        iconUrl = iconUrl,
        pointCount = pointCount,
    )
}

data class MapMaskDataSourceState(
    val selectedLabelItems: MutableList<MapMaskSelectedLabelState> = mutableListOf(),
    val hiddenMapPointKeys: MutableList<String> = mutableListOf(),
)

data class MapViewport(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
) {
    val isEmpty: Boolean get() = width <= 0.0 || height <= 0.0

    fun contains(px: Double, py: Double, inflateX: Double = 0.0, inflateY: Double = 0.0): Boolean {
        if (isEmpty) return false
        return px >= x - inflateX && px <= x + width + inflateX &&
            py >= y - inflateY && py <= y + height + inflateY
    }

    /**
     * 按屏幕内容归一化位移预测新视口：地图画面向右/下移动 (fracDx, fracDy) 时，
     * 视口左上角在底图坐标系中向左/上移动对应比例。
     */
    fun shiftByScreenFraction(fracDx: Double, fracDy: Double): MapViewport {
        if (isEmpty) return this
        if (fracDx == 0.0 && fracDy == 0.0) return this
        return MapViewport(
            x = x - fracDx * width,
            y = y - fracDy * height,
            width = width,
            height = height,
        )
    }

    companion object {
        val EMPTY = MapViewport(0.0, 0.0, 0.0, 0.0)
    }
}

data class MaskWindowMapSnapshot(
    val isInBigMap: Boolean = false,
    val bigMapViewport: MapViewport = MapViewport.EMPTY,
    val miniMapViewport: MapViewport = MapViewport.EMPTY,
    val miniMapScreenRect: IntRect? = null,
    val screenWidth: Int = 0,
    val screenHeight: Int = 0,
) {
    companion object {
        val EMPTY = MaskWindowMapSnapshot()
    }
}

data class MapMaskConfig(
    val provider: MapPointApiProvider = MapPointApiProvider.MihoyoMap,
    val hoYoLabLanguage: String = MapMaskLanguages.HOYOLAB_EN_US,
) {
    fun dataSourceKey(): String = if (provider != MapPointApiProvider.HoYoLab) {
        provider.name
    } else {
        "${provider.name}_${MapMaskLanguages.normalize(hoYoLabLanguage)}"
    }

    fun pointKey(pointId: String): String = if (provider != MapPointApiProvider.HoYoLab) {
        "${provider.name}:$pointId"
    } else {
        "${provider.name}:${MapMaskLanguages.normalize(hoYoLabLanguage)}:$pointId"
    }
}
