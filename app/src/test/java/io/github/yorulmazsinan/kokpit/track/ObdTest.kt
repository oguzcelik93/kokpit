package io.github.yorulmazsinan.kokpit.track

import io.github.oguzcelik93.kokpit.obd.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream

/** A pretend adapter: answers each command from [answer] and remembers what it was asked. */
private class FakeAdapter(val answer: (String) -> String?) {
    val asked = mutableListOf<String>()
    private var pending = ByteArrayInputStream(ByteArray(0))
    val input = object : InputStream() {
        override fun read() = pending.read()
        override fun available() = pending.available()
    }
    val output = object : OutputStream() {
        private val line = StringBuilder()
        override fun write(b: Int) {
            if (b != '\r'.code) { line.append(b.toChar()); return }
            val cmd = line.toString().also { line.clear() }
            asked += cmd
            pending = ByteArrayInputStream(((answer(cmd) ?: return) + "\r\r>").toByteArray())
        }
    }
}

class ObdTest {
    @Test
    fun onlyQuestionsAreAllowed() {
        listOf("0100", "010C", "010C0D0B114905", "03", "07", "ATZ", "ATSP0", "ATRV").forEach { assertTrue(it, isReadOnlyCommand(it)) }
        // Clearing codes, actuator tests, coding, security access, raw CAN set-up, smuggled lines.
        listOf("04", "08", "0801", "2EF190", "3B00", "1003", "2701", "ATSH7E0", "ATCRA7E8", "010C\r04", "", "ATPP0CSV23", "01").forEach { assertFalse(it, isReadOnlyCommand(it)) }
    }

    @Test
    fun singleAnswersInEveryShape() {
        assertEquals(mapOf(ObdPid.RPM to 1726.0), parseValues(parseMessages("410C1AF8\r\r")))
        assertEquals(mapOf(ObdPid.RPM to 1726.0), parseValues(parseMessages("010C\r41 0C 1A F8 \r\r>")))
        assertEquals(mapOf(ObdPid.COOLANT to 90.0), parseValues(parseMessages("SEARCHING...\r410582\r")))
        // Engine and gearbox both answer: the first one counts.
        assertEquals(50.0, parseValues(parseMessages("410D32\r410D33"))[ObdPid.SPEED]!!, 0.0)
        listOf("NO DATA", "?", "UNABLE TO CONNECT", "CAN ERROR", "BUS INIT: ...ERROR", "", "410C1A").forEach { assertTrue(it, parseValues(parseMessages(it)).isEmpty()) }
    }

    @Test
    fun severalValuesOverSplitLines() {
        // RPM 1726, speed 50, MAP 181 kPa, pedal 50 %, coolant 90, padded with AA.
        val got = parseValues(parseMessages("00C\r0:410C1AF80D32\r1:0BB549800582AA\r"))
        assertEquals(1726.0, got[ObdPid.RPM]!!, 0.0)
        assertEquals(50.0, got[ObdPid.SPEED]!!, 0.0)
        assertEquals(181.0, got[ObdPid.MAP]!!, 0.0)
        assertEquals(90.0, got[ObdPid.COOLANT]!!, 0.0)
        assertEquals(5, got.size)
        // A lost line must not turn into a wrong number.
        assertTrue(parseValues(parseMessages("00C\r0:410C1AF80D32\r")).isEmpty())
    }

    @Test
    fun boostFaultsAndSupport() {
        assertEquals(0.8, boostBar(181.0, 101.0)!!, 1e-9)
        assertEquals(-0.66, boostBar(35.0, null)!!, 1e-9)
        assertNull(boostBar(null, 100.0))
        assertEquals("P0301", faultCode(0x03, 0x01))
        assertEquals("U0100", faultCode(0xC1, 0x00))
        assertEquals(listOf("P0301", "P0420"), parseFaultCodes(parseMessages("430203010420"), 0x43)) // CAN: with count
        assertEquals(listOf("P0380"), parseFaultCodes(parseMessages("43038000000000"), 0x43)) // older cars: padded
        assertTrue(parseFaultCodes(parseMessages("4300"), 0x43).isEmpty())
        val codes = parseSupported(parseMessages("4100BE3EA813"), 0)
        assertTrue(codes.containsAll(listOf(0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x20)))
        assertFalse(0x10 in codes && 0x12 in codes)
        assertEquals("Motor arıza kodu yok ✓", faultText(FaultCodes(emptyList(), emptyList())))
    }

    /** Tiguan-like: CAN, several values per question. */
    @Test
    fun canCarIsReadInOneQuestion() {
        val a = FakeAdapter { c ->
            when {
                c == "ATRV" -> "12.4V"
                c.startsWith("AT") -> "OK"
                c == "0100" -> "SEARCHING...\r41000818000" + "0" // load… 0x05, 0x0C, 0x0D
                c == "010C0D05" -> "410C1AF80D320582"
                else -> "NO DATA"
            }
        }
        val s = ObdSession(a.input, a.output)
        s.start()
        assertEquals(setOf(ObdPid.COOLANT, ObdPid.RPM, ObdPid.SPEED), s.available)
        val plan = pollPlan(s.available, 0, 1)
        assertEquals(3, s.read(plan).size)
        assertTrue(s.askingSeveral)
        assertEquals(12.4, s.voltage()!!, 0.0)
        assertTrue(a.asked.all(::isReadOnlyCommand))
    }

    /** Laguna-like or a weak copy: only one value per question. */
    @Test
    fun oldCarFallsBackToOneByOne() {
        val a = FakeAdapter { c ->
            when (c) {
                "0100" -> "BUS INIT: OK\r410008180000"
                "010C" -> "410C1AF8"
                "010D" -> "410D32"
                "0105" -> "410582"
                else -> if (c.startsWith("AT")) "OK" else "NO DATA"
            }
        }
        val s = ObdSession(a.input, a.output)
        s.start()
        assertEquals(3, s.read(listOf(ObdPid.RPM, ObdPid.SPEED, ObdPid.COOLANT)).size)
        assertFalse(s.askingSeveral)
        a.asked.clear()
        s.read(listOf(ObdPid.RPM, ObdPid.SPEED))
        assertEquals(listOf("010C", "010D"), a.asked)
    }

    @Test
    fun ignitionOffIsSaidPlainly() {
        val a = FakeAdapter { if (it.startsWith("AT")) "OK" else "UNABLE TO CONNECT" }
        val e = assertThrows(ObdException::class.java) { ObdSession(a.input, a.output).start() }
        assertTrue(e.message!!.contains("Kontak"))
    }

    @Test
    fun pollKeepsFastValuesAndRotatesTheRest() {
        val have = setOf(ObdPid.RPM, ObdPid.SPEED, ObdPid.MAP, ObdPid.THROTTLE, ObdPid.PEDAL, ObdPid.COOLANT, ObdPid.INTAKE)
        val seen = (0..2).flatMap { pollPlan(have, it, 2).also { p -> assertTrue(p.size <= 6 && ObdPid.RPM in p && ObdPid.SPEED in p) } }.toSet()
        assertEquals(have, seen)
        assertEquals(listOf(ObdPid.RPM), pollPlan(setOf(ObdPid.RPM), 5, 2))
    }

    @Test
    fun adapterIsChosenSafely() {
        val obd = PairedAdapter("A", "OBDII")
        val phone = PairedAdapter("B", "Galaxy S24")
        assertEquals(obd, chooseAdapter(listOf(phone, obd), null))
        assertNull(chooseAdapter(listOf(phone), null))
        assertNull(chooseAdapter(listOf(obd, PairedAdapter("C", "V-LINK")), null)) // two: ask
        assertEquals(phone, chooseAdapter(listOf(phone, obd), "B"))
    }

    @Test
    fun signalsAndTiles() {
        val v = obdSignals(ObdState(connected = true, voltage = 14.1, values = mapOf(ObdPid.MAP to 181.0, ObdPid.BARO to 101.0, ObdPid.THROTTLE to 20.0)))
        assertEquals(0.8, v[Signal.BOOST]!!, 1e-9)
        assertEquals(20.0, v[Signal.THROTTLE]!!, 0.0)
        assertFalse(Signal.OIL_TEMP in v)
        val states = Signal.entries.associateWith { SignalState().next(v[it]) }
        assertEquals(listOf(Signal.BOOST, Signal.THROTTLE, Signal.BATTERY), trackTiles(states, true))
        assertEquals(6, trackTiles(states, false).size)
    }

    @Test
    fun zeroToHundredFromObdSpeed() {
        val s = TrackSession()
        for (i in 0..20) s.onSpeed(i * 500L, i * 10.0) // 0 at 0 s, 100 at 5 s
        assertEquals(5_000L, s.state.zeroToHundredMs)
        assertEquals(200.0, s.state.maxKmh, 0.0)
        // A 10 s hole in the middle: no invented time.
        val g = TrackSession()
        g.onSpeed(0, 0.0); g.onSpeed(500, 20.0); g.onSpeed(10_500, 90.0); g.onSpeed(11_000, 110.0)
        assertNull(g.state.zeroToHundredMs)
    }
}
