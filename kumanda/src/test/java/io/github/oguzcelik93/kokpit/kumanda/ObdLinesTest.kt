package io.github.oguzcelik93.kokpit.kumanda

import io.github.oguzcelik93.kokpit.obd.ObdPid
import io.github.oguzcelik93.kokpit.obd.ObdState
import org.junit.Assert.assertEquals
import org.junit.Test

class ObdLinesTest {
    @Test
    fun showsOnlyWhatTheCarGives() {
        val s = ObdState(connected = true, voltage = 13.9, values = mapOf(ObdPid.MAP to 151.0, ObdPid.BARO to 101.0, ObdPid.RPM to 850.0))
        assertEquals(listOf("Devir" to "850 d/dk", "Turbo basıncı" to "0,50 bar", "Akü" to "13,9 V"), obdLines(s))
    }
}
