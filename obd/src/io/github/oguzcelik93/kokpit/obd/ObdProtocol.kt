package io.github.oguzcelik93.kokpit.obd

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * One standard OBD-II value (mode 01): its [code], how many data [bytes] the car answers
 * with, and how they become a number. The same on every petrol car since ~2001 and diesel
 * since ~2004 in Europe (Tiguan 1.4 TSI, Laguna 2 1.5 dCi, …) — each car offers some of them.
 */
enum class ObdPid(val code: Int, val bytes: Int, val label: String, val unit: String, val decimals: Int, private val formula: (Int, Int) -> Double) {
    RPM(0x0C, 2, "Devir", "d/dk", 0, { a, b -> (a * 256 + b) / 4.0 }),
    SPEED(0x0D, 1, "Hız", "km/h", 0, { a, _ -> a.toDouble() }),
    MAP(0x0B, 1, "Manifold basıncı", "kPa", 0, { a, _ -> a.toDouble() }),
    PEDAL(0x49, 1, "Gaz pedalı", "%", 0, { a, _ -> a * 100 / 255.0 }),
    THROTTLE(0x11, 1, "Gaz kelebeği", "%", 0, { a, _ -> a * 100 / 255.0 }),
    LOAD(0x04, 1, "Motor yükü", "%", 0, { a, _ -> a * 100 / 255.0 }),
    COOLANT(0x05, 1, "Su sıcaklığı", "°C", 0, { a, _ -> a - 40.0 }),
    OIL(0x5C, 1, "Yağ sıcaklığı", "°C", 0, { a, _ -> a - 40.0 }),
    INTAKE(0x0F, 1, "Emme havası", "°C", 0, { a, _ -> a - 40.0 }),
    AMBIENT(0x46, 1, "Dış hava", "°C", 0, { a, _ -> a - 40.0 }),
    BARO(0x33, 1, "Hava basıncı", "kPa", 0, { a, _ -> a.toDouble() }),
    MAF(0x10, 2, "Hava akışı", "g/s", 1, { a, b -> (a * 256 + b) / 100.0 }),
    TIMING(0x0E, 1, "Ateşleme avansı", "°", 1, { a, _ -> a / 2.0 - 64 }),
    RAIL(0x23, 2, "Yakıt rayı basıncı", "bar", 0, { a, b -> (a * 256 + b) / 10.0 }),
    TRIM_SHORT(0x06, 1, "Yakıt düzeltmesi (anlık)", "%", 1, { a, _ -> a * 100 / 128.0 - 100 }),
    TRIM_LONG(0x07, 1, "Yakıt düzeltmesi (uzun)", "%", 1, { a, _ -> a * 100 / 128.0 - 100 }),
    FUEL_LEVEL(0x2F, 1, "Yakıt seviyesi", "%", 0, { a, _ -> a * 100 / 255.0 });

    fun decode(a: Int, b: Int): Double = formula(a, b)

    companion object {
        /** Asked every round: what the eye follows while driving. */
        val FAST = listOf(RPM, SPEED, MAP, PEDAL, THROTTLE)
        fun of(code: Int): ObdPid? = entries.firstOrNull { it.code == code }
    }
}

/** Boost over the outside air, in bar: negative = vacuum. Without a barometer, sea level is assumed. */
fun boostBar(mapKpa: Double?, baroKpa: Double?): Double? = mapKpa?.let { (it - (baroKpa ?: 101.0)) / 100.0 }

/** Adapter settings Kokpit may send (they stay in the adapter, never reach the car). */
private val ADAPTER_COMMANDS = setOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0", "ATRV", "ATI")

/**
 * The only things ever sent: adapter settings, live values (01), and fault codes (03 stored,
 * 07 pending) — all of them questions. Clearing codes (04), coding, and anything else that
 * would change the car is refused here, whoever asks.
 */
fun isReadOnlyCommand(cmd: String): Boolean =
    cmd in ADAPTER_COMMANDS || Regex("^01([0-9A-F]{2}){1,6}$").matches(cmd) || cmd == "03" || cmd == "07"

/**
 * The adapter's answer text → the cars' messages as byte lists. Copes with spaces, echo,
 * "SEARCHING…", several controllers answering, and long CAN answers split over lines
 * (`00A` / `0:410C1AF80D` / `1:320B64…`). "NO DATA", "?" and errors give an empty list.
 */
fun parseMessages(raw: String): List<List<Int>> {
    val out = mutableListOf<List<Int>>()
    var length = -1
    var long: StringBuilder? = null
    fun bytes(hex: String): List<Int>? =
        if (hex.length < 2 || hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'A'..'F' }) null
        else hex.chunked(2).map { it.toInt(16) }
    fun finish() {
        long?.toString()?.let(::bytes)?.let { b -> if (length in 1..b.size) out += b.take(length) }
        long = null
        length = -1
    }
    for (line in raw.uppercase().split('\r', '\n', '>').map { l -> l.filterNot { it == ' ' || it == '\u0000' } }) {
        val part = Regex("^([0-9A-F]):([0-9A-F]*)$").find(line)
        when {
            line.isEmpty() -> Unit
            part != null -> long?.append(part.groupValues[2])
            line.length == 3 && line.all { it in '0'..'9' || it in 'A'..'F' } -> { finish(); length = line.toInt(16); long = StringBuilder() }
            else -> bytes(line)?.let { out += it }
        }
    }
    finish()
    return out
}

/** `41 0C 1A F8 0D 32 …` → values; stops at the first thing it doesn't know, never guesses. */
fun parseValues(messages: List<List<Int>>): Map<ObdPid, Double> {
    val out = mutableMapOf<ObdPid, Double>()
    for (m in messages) {
        if (m.firstOrNull() != 0x41) continue
        var i = 1
        while (i < m.size) {
            val pid = ObdPid.of(m[i]) ?: break
            if (i + pid.bytes >= m.size) break
            val a = m[i + 1]
            val b = if (pid.bytes > 1) m[i + 2] else 0
            // The engine answers first; a gearbox repeating the same value doesn't override it.
            if (pid !in out) out[pid] = pid.decode(a, b)
            i += 1 + pid.bytes
        }
    }
    return out
}

/** `41 00 BE 3E B8 13` (base 0x00) → the PID numbers the car says it has. */
fun parseSupported(messages: List<List<Int>>, base: Int): Set<Int> {
    val out = mutableSetOf<Int>()
    for (m in messages) {
        if (m.size < 6 || m[0] != 0x41 || m[1] != base) continue
        for (i in 0 until 32) if (m[2 + i / 8] and (0x80 shr (i % 8)) != 0) out += base + i + 1
    }
    return out
}

/** Two bytes → "P0301", "C1234", "B…", "U…". */
fun faultCode(a: Int, b: Int): String = "PCBU"[a shr 6].toString() + "%d%X%02X".format(java.util.Locale.ROOT, (a shr 4) and 3, a and 15, b)

/** Fault codes in the answer to 03 ([reply] 0x43) or 07 (0x47); CAN cars put a count first, older ones don't. */
fun parseFaultCodes(messages: List<List<Int>>, reply: Int): List<String> = messages.filter { it.firstOrNull() == reply }.flatMap { m ->
    val data = m.drop(1).let { if (it.size % 2 == 1) it.drop(1) else it }
    data.chunked(2).filter { it.size == 2 && (it[0] != 0 || it[1] != 0) }.map { faultCode(it[0], it[1]) }
}.distinct()

/** What to ask in round [tick]: the fast values always, the slow ones in turns. */
fun pollPlan(available: Set<ObdPid>, tick: Int, slowPerRound: Int): List<ObdPid> {
    // One "gas" value is enough: the pedal if the car has it, else the throttle flap.
    val fast = ObdPid.FAST.filter { it in available && !(it == ObdPid.THROTTLE && ObdPid.PEDAL in available) }
    val slow = ObdPid.entries.filter { it in available && it !in fast }
    if (slow.isEmpty()) return fast
    return fast + (0 until minOf(slowPerRound, slow.size)).map { slow[(tick * slowPerRound + it) % slow.size] }.distinct()
}

/** The car or the adapter didn't answer as hoped; [message] is for the driver (Turkish). */
class ObdException(message: String) : IOException(message)

/**
 * A conversation with an ELM327-style adapter over any two streams. Made for the cheap
 * copies: unknown settings are ignored, several values are asked in one go only after the
 * adapter proved it can, and a late answer never gets mixed into the next one.
 */
class ObdSession(private val input: InputStream, private val output: OutputStream, private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    var available: Set<ObdPid> = emptySet()
        private set
    private var several: Boolean? = null
    private var misses = 0

    /** Whether one question can carry several values (much faster). */
    val askingSeveral: Boolean get() = several == true

    private fun ask(cmd: String, timeoutMs: Long): String {
        require(isReadOnlyCommand(cmd)) { "yalnız okuma" }
        while (input.available() > 0) input.read()
        output.write((cmd + "\r").toByteArray(Charsets.US_ASCII))
        output.flush()
        val sb = StringBuilder()
        val end = clock() + timeoutMs
        while (clock() < end) {
            if (input.available() <= 0) { Thread.sleep(3); continue }
            val c = input.read()
            if (c < 0) throw ObdException("Adaptör bağlantısı koptu.")
            if (c == '>'.code) return sb.toString()
            if (sb.length > 4_096) throw ObdException("Adaptör anlaşılmaz yanıt veriyor.")
            sb.append(c.toChar())
        }
        throw ObdException("Adaptör yanıt vermiyor.")
    }

    /** Sets the adapter up and learns what this car offers. */
    fun start() {
        // A copy may still be busy with its own start-up: one retry.
        runCatching { ask("ATZ", 4_000) }.recoverCatching { ask("ATZ", 4_000) }.getOrThrow()
        for (cmd in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATSP0")) ask(cmd, 2_000)
        // The first question makes the adapter find the car's language; that can take a while.
        var codes = parseSupported(parseMessages(ask("0100", 15_000)), 0)
        if (codes.isEmpty()) codes = parseSupported(parseMessages(ask("0100", 15_000)), 0)
        if (codes.isEmpty()) throw ObdException("Adaptör bağlı ama araç yanıt vermiyor. Kontak açık mı?")
        for (base in listOf(0x20, 0x40)) {
            if (base !in codes) break
            codes = codes + parseSupported(parseMessages(ask("01%02X".format(java.util.Locale.ROOT, base), 5_000)), base)
        }
        available = ObdPid.entries.filter { it.code in codes }.toSet()
        if (available.isEmpty()) throw ObdException("Araç hiçbir canlı değer sunmuyor.")
    }

    fun read(pids: List<ObdPid>): Map<ObdPid, Double> {
        if (pids.size > 1 && several != false) {
            val got = parseValues(parseMessages(ask("01" + pids.take(6).joinToString("") { "%02X".format(java.util.Locale.ROOT, it.code) }, 3_000)))
            if (got.keys.containsAll(pids.take(6))) { several = true; misses = 0; return got }
            // Never worked: go one by one from now on. Worked before: forgive a hiccup or two.
            if (several == null || ++misses >= 3) several = false else return got
        }
        return pids.fold(emptyMap()) { all, p -> all + parseValues(parseMessages(ask("01%02X".format(java.util.Locale.ROOT, p.code), 3_000))) }
    }

    /** Battery voltage as the adapter measures it on the socket. */
    fun voltage(): Double? = Regex("""(\d{1,2}\.\d{1,2})""").find(ask("ATRV", 2_000))?.value?.toDoubleOrNull()?.takeIf { it in 6.0..18.0 }

    /** Stored and pending engine fault codes. Reading only; nothing is cleared. */
    fun faultCodes(): FaultCodes = FaultCodes(
        stored = parseFaultCodes(parseMessages(ask("03", 6_000)), 0x43),
        pending = parseFaultCodes(parseMessages(ask("07", 6_000)), 0x47),
    )
}

data class FaultCodes(val stored: List<String>, val pending: List<String>)

/** Fault codes as one or two lines for the screen. */
fun faultText(f: FaultCodes): String =
    if (f.stored.isEmpty() && f.pending.isEmpty()) "Motor arıza kodu yok ✓"
    else listOfNotNull(
        f.stored.takeIf { it.isNotEmpty() }?.let { "Kayıtlı: " + it.joinToString(", ") },
        f.pending.takeIf { it.isNotEmpty() }?.let { "Bekleyen: " + it.joinToString(", ") },
    ).joinToString("\n")
