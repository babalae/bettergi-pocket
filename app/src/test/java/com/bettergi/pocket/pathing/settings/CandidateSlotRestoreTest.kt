package com.bettergi.pocket.pathing.settings

import com.bettergi.pocket.pathing.input.TouchMode
import com.bettergi.pocket.pathing.map.MapMatchingMethod
import com.bettergi.pocket.pathing.ui.CandidateSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 撤销只覆盖本页负责的候选字段：快照期间用户改的其它设置（尤其是触控模式）不能被写回旧值。
 */
class CandidateSlotRestoreTest {
    private val before = PathingSettings(
        mainAvatars = listOf("旧行走"),
        guardianShortAvatars = listOf("旧短E"),
        guardianLongAvatars = listOf("旧长E"),
        elementAvatars = mapOf("Hydro" to listOf("旧水系")),
        useGadgetIntervalMs = 300,
        mapMatchingMethod = MapMatchingMethod.TemplateMatch,
        touchMode = TouchMode.Accessibility,
    )

    /** 撤销窗口期内用户改的其它设置。 */
    private val current = before.copy(
        mainAvatars = listOf("新行走"),
        guardianShortAvatars = listOf("新短E"),
        guardianLongAvatars = listOf("新长E"),
        elementAvatars = mapOf("Hydro" to listOf("新水系"), "Pyro" to listOf("火系")),
        useGadgetIntervalMs = 900,
        mapMatchingMethod = MapMatchingMethod.SIFT,
        touchMode = TouchMode.Shizuku,
    )

    @Test
    fun `walker undo only restores walker candidates`() {
        val restored = CandidateSlot.Walker.restore(current, before)

        assertEquals(before.mainAvatars, restored.mainAvatars)
        assertEquals("其它设置保持当前值", current.useGadgetIntervalMs, restored.useGadgetIntervalMs)
        assertEquals(current.mapMatchingMethod, restored.mapMatchingMethod)
        assertEquals("触控模式不能被撤销写回", TouchMode.Shizuku, restored.touchMode)
        assertEquals(current.guardianShortAvatars, restored.guardianShortAvatars)
    }

    @Test
    fun `guardian undo restores both exclusive groups only`() {
        val restored = CandidateSlot.ShortGuardian.restore(current, before)

        assertEquals(before.guardianShortAvatars, restored.guardianShortAvatars)
        assertEquals("互斥组一并恢复", before.guardianLongAvatars, restored.guardianLongAvatars)
        assertEquals(current.mainAvatars, restored.mainAvatars)
        assertEquals(TouchMode.Shizuku, restored.touchMode)
        assertEquals(current.useGadgetIntervalMs, restored.useGadgetIntervalMs)
    }

    @Test
    fun `element undo restores only that element entry`() {
        val restored = CandidateSlot.Hydro.restore(current, before)

        assertEquals(before.elementAvatars["Hydro"], restored.elementAvatars["Hydro"])
        assertEquals("别的元素不受影响", current.elementAvatars["Pyro"], restored.elementAvatars["Pyro"])
        assertEquals(TouchMode.Shizuku, restored.touchMode)
    }

    @Test
    fun `element undo drops the entry when the snapshot used defaults`() {
        val snapshot = before.copy(elementAvatars = emptyMap())
        val restored = CandidateSlot.Electro.restore(current, snapshot)

        assertFalse("快照里没有该元素时删除键，让默认值重新生效", "Electro" in restored.elementAvatars)
        assertEquals(current.elementAvatars["Hydro"], restored.elementAvatars["Hydro"])
    }
}
