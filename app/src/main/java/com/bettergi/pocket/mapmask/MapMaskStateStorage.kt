package com.bettergi.pocket.mapmask

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 地图遮罩状态的本地持久化：每个点位数据源独立一个 JSON 文件，切换数据源互不覆盖。
 * 来源：BGI `GameTask/MapMask/MapMaskStateStorage.cs`。
 */
class MapMaskStateStorage(private val rootDir: File) {
    constructor(context: Context) : this(File(context.filesDir, "map_mask"))

    private val lock = Any()
    private val cache = HashMap<String, MapMaskDataSourceState>()

    fun read(dataSourceKey: String): MapMaskDataSourceState = synchronized(lock) {
        val state = cache.getOrPut(dataSourceKey) { readFromFile(dataSourceKey) }
        clone(state)
    }

    fun update(dataSourceKey: String, transform: (MapMaskDataSourceState) -> Unit) = synchronized(lock) {
        val state = cache.getOrPut(dataSourceKey) { readFromFile(dataSourceKey) }
        transform(state)
        val normalized = normalize(state)
        cache[dataSourceKey] = normalized
        writeToFile(dataSourceKey, normalized)
    }

    private fun readFromFile(dataSourceKey: String): MapMaskDataSourceState {
        val file = stateFile(dataSourceKey)
        if (!file.isFile) return MapMaskDataSourceState()
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val selected = mutableListOf<MapMaskSelectedLabelState>()
            val selectedArr = root.optJSONArray("selectedLabelItems")
            if (selectedArr != null) {
                for (i in 0 until selectedArr.length()) {
                    val obj = selectedArr.optJSONObject(i) ?: continue
                    val idsArr = obj.optJSONArray("labelIds")
                    val ids = mutableListOf<String>()
                    if (idsArr != null) {
                        for (j in 0 until idsArr.length()) {
                            val s = idsArr.optString(j)
                            if (s.isNotBlank()) ids.add(s)
                        }
                    }
                    selected.add(
                        MapMaskSelectedLabelState(
                            id = obj.optString("id", ""),
                            labelIds = ids,
                            parentId = obj.optString("parentId", ""),
                            name = obj.optString("name", ""),
                            iconUrl = obj.optString("iconUrl", ""),
                            pointCount = obj.optInt("pointCount", 0),
                        ),
                    )
                }
            }
            val hidden = mutableListOf<String>()
            val hiddenArr = root.optJSONArray("hiddenMapPointKeys")
            if (hiddenArr != null) {
                for (i in 0 until hiddenArr.length()) {
                    val key = hiddenArr.optString(i)
                    if (key.isNotBlank()) hidden.add(key)
                }
            }
            normalize(MapMaskDataSourceState(selected, hidden))
        } catch (_: Exception) {
            MapMaskDataSourceState()
        }
    }

    private fun writeToFile(dataSourceKey: String, state: MapMaskDataSourceState) {
        try {
            val file = stateFile(dataSourceKey)
            file.parentFile?.mkdirs()
            val selectedArr = JSONArray()
            state.selectedLabelItems.forEach { item ->
                selectedArr.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("labelIds", JSONArray(item.labelIds))
                        .put("parentId", item.parentId)
                        .put("name", item.name)
                        .put("iconUrl", item.iconUrl)
                        .put("pointCount", item.pointCount),
                )
            }
            val root = JSONObject()
                .put("selectedLabelItems", selectedArr)
                .put("hiddenMapPointKeys", JSONArray(state.hiddenMapPointKeys))
            file.writeText(root.toString(), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun normalize(state: MapMaskDataSourceState): MapMaskDataSourceState {
        val selected = state.selectedLabelItems
            .filter { it.id.isNotBlank() }
            .distinctBy { it.id }
            .toMutableList()
        val hidden = state.hiddenMapPointKeys
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
            .toMutableList()
        return MapMaskDataSourceState(selected, hidden)
    }

    private fun clone(state: MapMaskDataSourceState): MapMaskDataSourceState = MapMaskDataSourceState(
        selectedLabelItems = state.selectedLabelItems.map { it.copy(labelIds = it.labelIds.toList()) }.toMutableList(),
        hiddenMapPointKeys = state.hiddenMapPointKeys.toMutableList(),
    )

    private fun stateFile(dataSourceKey: String): File {
        require(dataSourceKey.isNotBlank() && !dataSourceKey.contains('/') && !dataSourceKey.contains(Char(92)) && !dataSourceKey.contains("..")) {
            "非法数据源标识: $dataSourceKey"
        }
        return File(rootDir, "$dataSourceKey.json")
    }
}
