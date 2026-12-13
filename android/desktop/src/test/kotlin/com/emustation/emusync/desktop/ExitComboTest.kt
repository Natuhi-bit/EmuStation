package com.emustation.emusync.desktop

import com.emustation.emusync.desktop.platform.ExitCombo
import com.emustation.emusync.desktop.platform.PadButton
import com.emustation.emusync.desktop.platform.PadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SELECT＋START を 2 秒長押しで、エミュを終了する */
class ExitComboTest {
    private val both = PadState(setOf(PadButton.Back, PadButton.Start))
    private val startOnly = PadState(setOf(PadButton.Start))

    @Test
    fun firesOnceAfterHolding2Seconds_whileEmulatorRuns() {
        val c = ExitCombo()
        var checks = 0
        val running = { checks++; true }
        assertFalse(c.update(both, 0, running))
        assertFalse(c.update(both, 1_999, running))
        assertEquals(0, checks) // 2 秒たつまでは、エミュを調べもしない
        assertTrue(c.update(both, 2_000, running))
        // 押し続けても 1 回だけ
        assertFalse(c.update(both, 2_016, running))
        assertFalse(c.update(both, 9_000, running))
        // 離してから、もう一度長押しすれば、また終了できる
        assertFalse(c.update(PadState.NONE, 9_100, running))
        assertFalse(c.update(both, 10_000, running))
        assertTrue(c.update(both, 12_000, running))
    }

    @Test
    fun shortPress_orReleasingInBetween_orOneButton_doesNothing() {
        val c = ExitCombo()
        val running = { true }
        assertFalse(c.update(both, 0, running))
        assertFalse(c.update(startOnly, 1_500, running)) // 途中で SELECT を離した
        assertFalse(c.update(both, 1_600, running))
        assertFalse(c.update(both, 3_500, running)) // 押し直してから 1.9 秒
        assertTrue(c.update(both, 3_600, running))
        val d = ExitCombo()
        assertFalse(d.update(startOnly, 0, running))
        assertFalse(d.update(startOnly, 5_000, running))
    }

    @Test
    fun noEmulatorRunning_doesNothing() {
        val c = ExitCombo()
        assertFalse(c.update(both, 0) { false })
        assertFalse(c.update(both, 3_000) { false })
    }
}
