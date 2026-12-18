package com.bettergi.pocket.mapmask

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * 米游社 / HoYoLab / 空荧酒馆点位接口客户端。
 * 来源：BGI `MihoyoMapApiService.cs`、`HoYoLabMapApiService.cs`、`KongyingTavernApiService.cs`。
 */
class MapMaskApiClient(private val cacheRoot: File) {
    private val tokenLock = Any()
    private var cachedToken: String? = null
    private var tokenExpiresAtMs: Long = 0L

    // region Mihoyo / HoYoLab

    fun getMihoyoLabelTree(provider: MapPointApiProvider, hoYoLabLang: String): List<MaskMapPointLabel> {
        val isHoYo = provider == MapPointApiProvider.HoYoLab
        val endpoint = if (isHoYo) HOYO_TREE_ENDPOINT else MIHOYO_TREE_ENDPOINT
        val lang = if (isHoYo) MapMaskLanguages.normalize(hoYoLabLang) else "zh-cn"
        val referer = if (isHoYo) HOYO_REFERER else MIHOYO_REFERER
        val url = "$endpoint?map_id=2&app_sn=ys_obc&lang=${encode(lang)}"
        val body = httpGetString(url, referer = referer)
        return parseMihoyoLabelTree(body)
    }

    fun getMihoyoPointList(
        provider: MapPointApiProvider,
        hoYoLabLang: String,
        parentLabelIds: List<Int>,
    ): List<MihoyoRawPoint> {
        val isHoYo = provider == MapPointApiProvider.HoYoLab
        val endpoint = if (isHoYo) HOYO_LIST_ENDPOINT else MIHOYO_LIST_ENDPOINT
        val lang = if (isHoYo) MapMaskLanguages.normalize(hoYoLabLang) else "zh-cn"
        val referer = if (isHoYo) HOYO_REFERER else MIHOYO_REFERER
        val idsParam = parentLabelIds.distinct().sorted().joinToString(",")
        val url = "$endpoint?map_id=2&app_sn=ys_obc&lang=${encode(lang)}&label_ids=${encode(idsParam)}"
        val body = httpGetString(url, referer = referer)
        return parseMihoyoPointList(body)
    }

    fun getMihoyoPointInfo(
        provider: MapPointApiProvider,
        hoYoLabLang: String,
        pointId: Int,
    ): MaskMapPointInfo {
        val isHoYo = provider == MapPointApiProvider.HoYoLab
        val endpoint = if (isHoYo) HOYO_INFO_ENDPOINT else MIHOYO_INFO_ENDPOINT
        val lang = if (isHoYo) MapMaskLanguages.normalize(hoYoLabLang) else "zh-cn"
        val referer = if (isHoYo) HOYO_REFERER else MIHOYO_REFERER
        val url = "$endpoint?map_id=2&point_id=$pointId&app_sn=ys_obc&lang=${encode(lang)}"
        val body = httpGetString(url, referer = referer, extraHeaders = mapOf("x-rpc-map_version" to "4.5"))
        return parseMihoyoPointInfo(body)
    }

    // endregion

    // region Kongying Tavern

    fun getKongyingIconMap(): Map<Long, String> {
        val token = ensureKongyingToken()
        val raw = httpGetBytes("$KONGYING_BASE/api/icon_doc/all_bin", bearer = token)
        val json = String(gunzipOrRaw(raw), Charsets.UTF_8)
        val arr = JSONArray(json)
        val map = HashMap<Long, String>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optLong("id", -1L)
            val url = obj.optString("url", "")
            if (id >= 0L && url.isNotBlank() && !map.containsKey(id)) {
                map[id] = url
            }
        }
        return map
    }

    fun getKongyingItemTypes(): List<KongyingItemType> {
        val token = ensureKongyingToken()
        val md5s = getKongyingPageMd5List("$KONGYING_BASE/api/item_doc/list_page_bin_md5", token)
        val result = ArrayList<KongyingItemType>()
        for (md5 in md5s) {
            val raw = httpGetBytes("$KONGYING_BASE/api/item_doc/list_page_bin/${encode(md5)}", bearer = token)
            val json = String(gunzipOrRaw(raw), Charsets.UTF_8)
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = if (obj.has("id") && !obj.isNull("id")) obj.optLong("id") else continue
                val areaId = if (obj.has("areaId") && !obj.isNull("areaId")) obj.optLong("areaId") else null
                if (areaId != null && areaId in KONGYING_EXCLUDED_AREA_IDS) continue
                val iconId = if (obj.has("iconId") && !obj.isNull("iconId")) obj.optLong("iconId") else null
                val count = if (obj.has("count") && !obj.isNull("count")) obj.optInt("count") else 0
                val name = obj.optString("name", "").trim()
                val typeIds = ArrayList<Long>()
                val typeArr = obj.optJSONArray("typeIdList")
                if (typeArr != null) {
                    for (j in 0 until typeArr.length()) {
                        typeIds.add(typeArr.optLong(j))
                    }
                }
                if (typeIds.isEmpty()) continue
                result.add(KongyingItemType(id, name, iconId, count, typeIds))
            }
        }
        return result
    }

    fun getKongyingMarkers(): List<KongyingMarker> {
        val token = ensureKongyingToken()
        val md5s = getKongyingPageMd5List("$KONGYING_BASE/api/marker_doc/list_page_bin_md5", token)
        if (md5s.isEmpty()) return emptyList()

        val markerCacheDir = File(cacheRoot, "kongying-tavern").apply { mkdirs() }
        val keepNames = md5s.map { "$it.json" }.toSet()
        markerCacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name !in keepNames) file.delete()
        }

        val pool = Executors.newFixedThreadPool(minOf(5, md5s.size))
        try {
            val futures = md5s.map { md5 ->
                pool.submit(Callable {
                    val cachedFile = File(markerCacheDir, "$md5.json")
                    val json = if (cachedFile.isFile && cachedFile.length() > 0L) {
                        cachedFile.readText(Charsets.UTF_8)
                    } else {
                        val raw = httpGetBytes("$KONGYING_BASE/api/marker_doc/list_page_bin/${encode(md5)}", bearer = token)
                        val bytes = gunzipOrRaw(raw)
                        try { cachedFile.writeBytes(bytes) } catch (_: Exception) {}
                        String(bytes, Charsets.UTF_8)
                    }
                    parseKongyingMarkerPage(json)
                })
            }
            val all = ArrayList<KongyingMarker>()
            for (future in futures) {
                all.addAll(future.get())
            }
            return all
        } finally {
            pool.shutdownNow()
        }
    }

    private fun getKongyingPageMd5List(url: String, token: String): List<String> {
        val body = httpGetString(url, bearer = token)
        val root = JSONObject(body)
        if (root.optBoolean("error", false)) {
            throw IOException("空荧酒馆接口错误: ${root.optString("message", "未知错误")}")
        }
        val data = root.optJSONArray("data") ?: return emptyList()
        val md5s = LinkedHashSet<String>()
        for (i in 0 until data.length()) {
            val md5 = data.optJSONObject(i)?.optString("md5", "").orEmpty()
            if (md5.isNotBlank()) md5s.add(md5)
        }
        return md5s.toList()
    }

    private fun ensureKongyingToken(): String {
        val now = System.currentTimeMillis()
        synchronized(tokenLock) {
            val existing = cachedToken
            if (existing != null && now < tokenExpiresAtMs - 60_000L) {
                return existing
            }
            val url = "$KONGYING_BASE/oauth/token?refresh_token=all&grant_type=client_credentials"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
                setRequestProperty("User-Agent", CHROME_UA)
                setRequestProperty("Authorization", "Basic $KONGYING_BASIC_AUTH")
                doOutput = false
            }
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    throw IOException("oauth/token HTTP $code: $body")
                }
                val root = JSONObject(body)
                val token = root.optString("access_token", "")
                val expiresIn = root.optLong("expires_in", 3600L).coerceAtLeast(60L)
                if (token.isBlank()) throw IOException("oauth/token 缺少 access_token")
                cachedToken = token
                tokenExpiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
                return token
            } finally {
                conn.disconnect()
            }
        }
    }

    // endregion

    // region HTTP helpers

    private fun httpGetString(
        url: String,
        referer: String? = null,
        bearer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String = String(httpGetBytes(url, referer, bearer, extraHeaders), Charsets.UTF_8)

    fun httpGetBytes(
        url: String,
        referer: String? = null,
        bearer: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("User-Agent", CHROME_UA)
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
            if (!bearer.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearer")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code for $url")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    // endregion

    data class MihoyoRawPoint(
        val id: Int,
        val labelId: Int,
        val xPos: Double,
        val yPos: Double,
    )

    data class KongyingItemType(
        val id: Long,
        val name: String,
        val iconId: Long?,
        val count: Int,
        val typeIds: List<Long>,
    )

    data class KongyingMarker(
        val id: Long,
        val title: String,
        val position: String,
        val content: String,
        val picture: String,
        val videoPath: String,
        val itemIds: List<Long>,
    )

    companion object {
        private const val TAG = "BetterGI.MapMaskApi"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

        private const val MIHOYO_TREE_ENDPOINT =
            "https://waf-api-takumi.mihoyo.com/common/map_user/ys_obc/v2/map/label/tree"
        private const val MIHOYO_LIST_ENDPOINT =
            "https://waf-api-takumi.mihoyo.com/common/map_user/ys_obc/v3/map/point/list"
        private const val MIHOYO_INFO_ENDPOINT =
            "https://waf-api-takumi.mihoyo.com/common/map_user/ys_obc/v1/map/point/info"
        private const val MIHOYO_REFERER = "https://act.mihoyo.com/"

        private const val HOYO_TREE_ENDPOINT =
            "https://sg-public-api-static.hoyolab.com/common/map_user/ys_obc/v2/map/label/tree"
        private const val HOYO_LIST_ENDPOINT =
            "https://sg-public-api-static.hoyolab.com/common/map_user/ys_obc/v3/map/point/list"
        private const val HOYO_INFO_ENDPOINT =
            "https://sg-public-api-static.hoyolab.com/common/map_user/ys_obc/v1/map/point/info"
        private const val HOYO_REFERER = "https://act.hoyolab.com/"

        private const val KONGYING_BASE = "https://cloud.yuanshen.site"
        private const val KONGYING_BASIC_AUTH =
            "YmV0dGVyX2dpOjRmNjc4M2I1LTY1M2MtNGVmMC1iYzc3LTViODMyMzA3YTA2NA=="

        internal val KONGYING_EXCLUDED_AREA_IDS = setOf(
            7L, 25L, 42L, 16L, 4L, 8L, 10L, 26L, 32L, 43L, 48L, 53L, 55L, 56L,
        )

        private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

        internal fun gunzipOrRaw(bytes: ByteArray): ByteArray {
            if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                return try {
                    GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                } catch (e: Exception) {
                    try { Log.w(TAG, "gunzip failed", e) } catch (_: RuntimeException) {}
                    bytes
                }
            }
            return bytes
        }

        internal fun parseMihoyoLabelTree(json: String): List<MaskMapPointLabel> {
            val root = JSONObject(json)
            if (root.optInt("retcode", -1) != 0) return emptyList()
            val tree = root.optJSONObject("data")?.optJSONArray("tree") ?: return emptyList()
            val rawCats = ArrayList<JSONObject>(tree.length())
            for (i in 0 until tree.length()) {
                tree.optJSONObject(i)?.let { rawCats.add(it) }
            }
            rawCats.sortWith(compareBy<JSONObject> { it.optInt("sort", 0) }.thenBy { it.optInt("display_priority", 0) })
            return rawCats.map { cat ->
                val catId = cat.optInt("id").toString()
                val childArr = cat.optJSONArray("children")
                val rawChildren = ArrayList<JSONObject>()
                if (childArr != null && childArr.length() > 0) {
                    for (j in 0 until childArr.length()) {
                        childArr.optJSONObject(j)?.let { rawChildren.add(it) }
                    }
                } else {
                    rawChildren.add(cat)
                }
                rawChildren.sortWith(compareBy<JSONObject> { it.optInt("sort", 0) }.thenBy { it.optInt("display_priority", 0) })
                val children = rawChildren.map { item ->
                    val itemId = item.optInt("id").toString()
                    MaskMapPointLabel(
                        labelId = itemId,
                        labelIds = listOf(itemId),
                        parentId = catId,
                        name = item.optString("name", ""),
                        iconUrl = item.optString("icon", ""),
                        pointCount = item.optInt("point_count", 0),
                    )
                }
                MaskMapPointLabel(
                    labelId = catId,
                    labelIds = listOf(catId),
                    name = cat.optString("name", ""),
                    iconUrl = cat.optString("icon", ""),
                    pointCount = children.sumOf { it.pointCount },
                    children = children,
                )
            }
        }

        internal fun parseMihoyoPointList(json: String): List<MihoyoRawPoint> {
            val root = JSONObject(json)
            if (root.optInt("retcode", -1) != 0) return emptyList()
            val arr = root.optJSONObject("data")?.optJSONArray("point_list") ?: return emptyList()
            val result = ArrayList<MihoyoRawPoint>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                result.add(
                    MihoyoRawPoint(
                        id = obj.optInt("id"),
                        labelId = obj.optInt("label_id"),
                        xPos = obj.optDouble("x_pos", 0.0),
                        yPos = obj.optDouble("y_pos", 0.0),
                    ),
                )
            }
            return result
        }

        internal fun parseMihoyoPointInfo(json: String): MaskMapPointInfo {
            val root = JSONObject(json)
            val retcode = root.optInt("retcode", -1)
            if (retcode != 0) {
                return MaskMapPointInfo(text = "查询失败: $retcode ${root.optString("message", "")}")
            }
            val info = root.optJSONObject("data")?.optJSONObject("info")
                ?: return MaskMapPointInfo(text = "暂无描述")
            val content = info.optString("content", "").trim()
            val img = info.optString("img", "").trim()
            val links = ArrayList<MaskMapLink>()
            val urlList = info.optJSONArray("url_list")
            if (urlList != null) {
                for (i in 0 until urlList.length()) {
                    val item = urlList.optJSONObject(i) ?: continue
                    val u = item.optString("url", "").trim()
                    if (u.isNotBlank()) {
                        links.add(MaskMapLink(text = item.optString("text", "").trim(), url = u))
                    }
                }
            }
            return MaskMapPointInfo(
                text = content.ifBlank { "暂无描述" },
                imageUrl = img,
                urlList = links,
            )
        }

        internal fun parseKongyingMarkerPage(json: String): List<KongyingMarker> {
            val arr = JSONArray(json)
            val result = ArrayList<KongyingMarker>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = if (obj.has("id") && !obj.isNull("id")) obj.optLong("id") else continue
                val position = obj.optString("position", "").trim()
                val itemIds = ArrayList<Long>()
                val itemList = obj.optJSONArray("itemList")
                if (itemList != null) {
                    val seen = HashSet<Long>()
                    for (j in 0 until itemList.length()) {
                        val link = itemList.optJSONObject(j) ?: continue
                        if (link.has("itemId") && !link.isNull("itemId")) {
                            val itemId = link.optLong("itemId")
                            if (seen.add(itemId)) itemIds.add(itemId)
                        }
                    }
                }
                result.add(
                    KongyingMarker(
                        id = id,
                        title = obj.optString("markerTitle", "").trim(),
                        position = position,
                        content = obj.optString("content", "").trim(),
                        picture = obj.optString("picture", "").trim(),
                        videoPath = obj.optString("videoPath", "").trim(),
                        itemIds = itemIds,
                    ),
                )
            }
            return result
        }
    }
}
