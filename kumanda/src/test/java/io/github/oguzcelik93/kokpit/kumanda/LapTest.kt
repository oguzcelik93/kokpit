package io.github.oguzcelik93.kokpit.kumanda

import io.github.oguzcelik93.kokpit.obd.ObdPid
import io.github.oguzcelik93.kokpit.obd.ObdState
import io.github.yorulmazsinan.kokpit.track.TrackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LapTest {
    @Test
    fun deltaIsAgainstTheBestBefore() {
        assertNull(lapDelta(TrackState()))
        assertNull(lapDelta(TrackState(laps = listOf(80_000))))
        assertEquals(-500L, lapDelta(TrackState(laps = listOf(82_000, 80_000, 79_500))))
        assertEquals(1_200L, lapDelta(TrackState(laps = listOf(80_000, 81_200))))
    }

    @Test
    fun obdLineOnlyWithAnAdapter() {
        val v = mapOf(ObdPid.RPM to 3200.0, ObdPid.MAP to 221.0, ObdPid.BARO to 101.0, ObdPid.COOLANT to 88.0)
        assertEquals("", trackObdLine(ObdState(values = v)))
        assertEquals("3200 d/dk  ·  turbo 1,20 bar  ·  su 88°", trackObdLine(ObdState(connected = true, values = v)))
    }
}
