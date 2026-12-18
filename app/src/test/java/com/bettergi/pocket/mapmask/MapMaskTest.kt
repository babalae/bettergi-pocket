package com.bettergi.pocket.mapmask

import com.bettergi.pocket.pathing.PathingTestData
import com.bettergi.pocket.pathing.common.Point2f
import com.bettergi.pocket.pathing.map.FileMapAssetSource
import com.bettergi.pocket.pathing.map.TeyvatTemplateMatchMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

class MapMaskTest {
    @Test
    fun `coordinate converter matches BGI formulas`() {
        val (gx, gy) = GameWebMapCoordinateConverter.mysWebToGame(100.0, 200.0)
        assertEquals(-849.75, gx, 1e-9)
        assertEquals(2122.0, gy, 1e-9)

        val (wx, wy) = GameWebMapCoordinateConverter.gameToMysWeb(gx, gy)
        assertEquals(100.0, wx, 1e-9)
        assertEquals(200.0, wy, 1e-9)

        val (kgx, kgy) = GameWebMapCoordinateConverter.kongyingTavernToGame(400.0, -800.0)
        assertEquals(396.125 - 300.0, kgx, 1e-9)
        assertEquals(-619.9375 + 600.0, kgy, 1e-9)
    }

    @Test
    fun `gameToTeyvatImage matches TeyvatMap origin and scale`() {
        val (ix0, iy0) = MaskMapPointService.gameToTeyvatImage(0.0, 0.0)
        assertEquals(32768.0, ix0, 1e-9)
        assertEquals(24576.0, iy0, 1e-9)

        val (ix, iy) = MaskMapPointService.gameToTeyvatImage(-876.0, 2278.0)
        assertEquals(32768.0 - 2.0 * -876.0, ix, 1e-9)
        assertEquals(24576.0 - 2.0 * 2278.0, iy, 1e-9)
    }

    @Test
    fun `data source key and point key handle providers and HoYoLab languages`() {
        val mihoyo = MapMaskConfig(MapPointApiProvider.MihoyoMap)
        assertEquals("MihoyoMap", mihoyo.dataSourceKey())
        assertEquals("MihoyoMap:123", mihoyo.pointKey("123"))

        val kongying = MapMaskConfig(MapPointApiProvider.KongyingTavern)
        assertEquals("KongyingTavern", kongying.dataSourceKey())
        assertEquals("KongyingTavern:456", kongying.pointKey("456"))

        val hoyo = MapMaskConfig(MapPointApiProvider.HoYoLab, "PT_PT")
        assertEquals("HoYoLab_pt-pt", hoyo.dataSourceKey())
        assertEquals("HoYoLab:pt-pt:789", hoyo.pointKey("789"))

        val hoyoFallback = MapMaskConfig(MapPointApiProvider.HoYoLab, "unknown")
        assertEquals("HoYoLab_en-us", hoyoFallback.dataSourceKey())
    }

    @Test
    fun `state storage persists and isolates per data source`() {
        val tmpDir = Files.createTempDirectory("mapmask-storage-test").toFile()
        try {
            val storage = MapMaskStateStorage(tmpDir)
            storage.update("MihoyoMap") { s ->
                s.selectedLabelItems.add(
                    MapMaskSelectedLabelState(
                        id = "101",
                        labelIds = listOf("101"),
                        parentId = "1",
                        name = "风神瞳",
                        iconUrl = "https://example.com/anemoculus.png",
                        pointCount = 66,
                    ),
                )
                s.hiddenMapPointKeys.addAll(listOf("MihoyoMap:2", "MihoyoMap:1", "MihoyoMap:2", " "))
            }

            val reloaded = MapMaskStateStorage(tmpDir).read("MihoyoMap")
            assertEquals(1, reloaded.selectedLabelItems.size)
            assertEquals("风神瞳", reloaded.selectedLabelItems[0].name)
            assertEquals(listOf("MihoyoMap:1", "MihoyoMap:2"), reloaded.hiddenMapPointKeys)

            val other = MapMaskStateStorage(tmpDir).read("KongyingTavern")
            assertTrue(other.selectedLabelItems.isEmpty())
            assertTrue(other.hiddenMapPointKeys.isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `parse mihoyo label tree, point list and point info`() {
        val treeJson = """
            {
              "retcode": 0,
              "data": {
                "tree": [
                  {
                    "id": 2, "name": "特产", "sort": 2, "display_priority": 1, "icon": "cat2",
                    "children": [
                      {"id": 21, "name": "蒲公英籽", "sort": 2, "display_priority": 0, "icon": "i21", "point_count": 53},
                      {"id": 20, "name": "塞西莉亚花", "sort": 1, "display_priority": 0, "icon": "i20", "point_count": 37}
                    ]
                  },
                  {
                    "id": 1, "name": "神瞳", "sort": 1, "display_priority": 0, "icon": "cat1", "point_count": 66,
                    "children": []
                  }
                ]
              }
            }
        """.trimIndent()
        val categories = MapMaskApiClient.parseMihoyoLabelTree(treeJson)
        assertEquals(2, categories.size)
        assertEquals("神瞳", categories[0].name)
        assertEquals(1, categories[0].children.size)
        assertEquals("特产", categories[1].name)
        assertEquals(listOf("塞西莉亚花", "蒲公英籽"), categories[1].children.map { it.name })
        assertEquals(90, categories[1].pointCount)

        val listJson = """
            {
              "retcode": 0,
              "data": {
                "point_list": [
                  {"id": 1001, "label_id": 20, "x_pos": 12.5, "y_pos": -34.5}
                ]
              }
            }
        """.trimIndent()
        val pts = MapMaskApiClient.parseMihoyoPointList(listJson)
        assertEquals(1, pts.size)
        assertEquals(1001, pts[0].id)
        assertEquals(20, pts[0].labelId)
        assertEquals(12.5, pts[0].xPos, 1e-9)

        val infoJson = """
            {
              "retcode": 0,
              "data": {
                "info": {
                  "content": "位于摘星崖顶部",
                  "img": "https://example.com/a.jpg",
                  "url_list": [{"text": "B站视频", "url": "https://www.bilibili.com/video/BV1xx"}]
                }
              }
            }
        """.trimIndent()
        val info = MapMaskApiClient.parseMihoyoPointInfo(infoJson)
        assertEquals("位于摘星崖顶部", info.text)
        assertEquals("https://example.com/a.jpg", info.imageUrl)
        assertEquals(1, info.urlList.size)
        assertEquals("B站视频", info.urlList[0].displayText)
    }

    @Test
    fun `parse kongying marker page and gunzip`() {
        val rawJson = """
            [
              {
                "id": 8801,
                "markerTitle": "宝箱",
                "position": "100.5, -200.25",
                "content": "击败丘丘人",
                "picture": "https://example.com/chest.png",
                "videoPath": "https://b23.tv/abc",
                "itemList": [{"itemId": 55}, {"itemId": 55}, {"itemId": 56}]
              }
            ]
        """.trimIndent()
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(rawJson.toByteArray(Charsets.UTF_8)) }
        val decompressed = String(MapMaskApiClient.gunzipOrRaw(out.toByteArray()), Charsets.UTF_8)
        val markers = MapMaskApiClient.parseKongyingMarkerPage(decompressed)
        assertEquals(1, markers.size)
        assertEquals(8801L, markers[0].id)
        assertEquals(listOf(55L, 56L), markers[0].itemIds)
        assertEquals(100.5 to -200.25, MaskMapPointService.parseKongyingPosition(markers[0].position))
    }

    @Test
    fun `url normalization and map state merging`() {
        assertEquals("https://example.com/a", MapMaskPointInfoPopup.normalizeUrl("//example.com/a"))
        assertEquals("https://www.bilibili.com", MapMaskPointInfoPopup.normalizeUrl("  'www.bilibili.com' "))
        assertEquals("", MapMaskPointInfoPopup.normalizeUrl("   "))

        val state = MapMaskState()
        var notifications = 0
        state.addListener { notifications++ }
        state.update(isInBigMap = true)
        state.update(isInBigMap = true)
        assertEquals(1, notifications)
        assertTrue(state.current.isInBigMap)
        state.reset()
        assertFalse(state.current.isInBigMap)
        assertEquals(2, notifications)
    }

    @Test
    fun `stability detector and minimap viewport calculation`() {
        PathingTestData.ensureOpenCv()
        val detector = TemplateMatchStabilityDetector(similarityThreshold = 0.98, stableFrameCount = 2)
        val frame1 = Mat(180, 320, CvType.CV_8UC1, Scalar(10.0))
        val frame2 = Mat(180, 320, CvType.CV_8UC1, Scalar(10.0))
        // Add a bright patch so variance is non-zero for TM_CCOEFF_NORMED
        frame1.submat(20, 80, 40, 120).setTo(Scalar(220.0))
        frame2.submat(20, 80, 40, 120).setTo(Scalar(220.0))
        try {
            assertFalse(detector.isStable(frame1))
            assertFalse(detector.isStable(frame2))
            assertTrue(detector.isStable(frame2))
        } finally {
            frame1.release()
            frame2.release()
            detector.close()
        }

        val map = TeyvatTemplateMatchMap(FileMapAssetSource(File(".")))
        val viewport = MapMaskFeature.createMiniMapViewport(Point2f(32768f, 24576f), 1.0f, map)
        val expectedSize = 212.0 * (260.0 / 156.0) * 2.0
        assertEquals(expectedSize, viewport.width, 1e-6)
        assertEquals(expectedSize, viewport.height, 1e-6)
        assertEquals(32768.0 - expectedSize / 2.0, viewport.x, 1e-6)
        assertEquals(24576.0 - expectedSize / 2.0, viewport.y, 1e-6)
    }

    @Test
    fun `big map motion tracker measures pan displacement and viewport forward projection`() {
        PathingTestData.ensureOpenCv()
        // Construct a textured synthetic map image (640x360) with unique non-repeating patterns
        val full = Mat(500, 800, CvType.CV_8UC1, Scalar(40.0))
        for (i in 0 until 60) {
            val x = (i * 73) % 720 + 20
            val y = (i * 47) % 420 + 20
            val w = 18 + (i % 5) * 7
            val h = 14 + (i % 4) * 6
            val v = 90.0 + (i * 29) % 150
            full.submat(y, (y + h).coerceAtMost(500), x, (x + w).coerceAtMost(800)).setTo(Scalar(v))
        }
        // Frame 1: crop at (100, 80) size 640x360
        val f1 = full.submat(80, 440, 100, 740).clone()
        // Simulate dragging map RIGHT by 24px and DOWN by 16px on screen:
        // camera viewport shifts LEFT by 24px and UP by 16px in full image -> crop at (76, 64)
        val f2 = full.submat(64, 424, 76, 716).clone()
        val tracker = BigMapMotionTracker(trackWidth = 320)
        try {
            val r0 = tracker.track(f1)
            assertFalse(r0.tracked)

            // Identical frame -> stationary
            val rStill = tracker.track(f1)
            assertTrue(rStill.tracked)
            assertFalse(rStill.moved)
            assertEquals(0.0, rStill.fracDx, 1e-6)
            assertEquals(0.0, rStill.fracDy, 1e-6)

            // Panned frame -> expects fracDx = +24/640 = +0.0375, fracDy = +16/360 = +0.04444...
            val rPan = tracker.track(f2)
            assertTrue(rPan.tracked)
            assertTrue(rPan.moved)
            assertEquals(24.0 / 640.0, rPan.fracDx, 0.005)
            assertEquals(16.0 / 360.0, rPan.fracDy, 0.005)

            // Viewport forward projection
            val vp0 = MapViewport(1000.0, 2000.0, 4000.0, 2250.0)
            val vp1 = vp0.shiftByScreenFraction(rPan.fracDx, rPan.fracDy)
            assertEquals(1000.0 - (24.0 / 640.0) * 4000.0, vp1.x, 20.0)
            assertEquals(2000.0 - (16.0 / 360.0) * 2250.0, vp1.y, 12.0)
            assertEquals(4000.0, vp1.width, 1e-6)
            assertEquals(2250.0, vp1.height, 1e-6)
        } finally {
            f1.release()
            f2.release()
            full.release()
            tracker.close()
        }
    }
}
