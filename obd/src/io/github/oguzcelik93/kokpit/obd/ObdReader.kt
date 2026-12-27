package io.github.oguzcelik93.kokpit.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.util.UUID

/** A paired Bluetooth device the user can pick as the OBD adapter. */
data class PairedAdapter(val address: String, val name: String)

/** What the reader is doing, for the screen. */
data class ObdState(
    val connected: Boolean = false,
    /** Turkish, ready to show. */
    val status: String = "Adaptör aranmıyor",
    val values: Map<ObdPid, Double> = emptyMap(),
    val voltage: Double? = null,
    val available: Set<ObdPid> = emptySet(),
    val faults: FaultCodes? = null,
    val readingFaults: Boolean = false,
    /** Rounds of values per second, to judge the adapter. */
    val perSecond: Double = 0.0,
)

/** Names OBD adapters go by ("OBDII", "V-LINK", "vLinker MC", "ELM327", "iCar Pro"). */
fun looksLikeObdAdapter(name: String?): Boolean = name != null && Regex("(?i)obd|elm ?327|v-?link|vgate|icar").containsMatchIn(name)

/** Which paired device to use: the user's pick while it is still paired, else the only one that looks like an adapter. */
fun chooseAdapter(paired: List<PairedAdapter>, picked: String?): PairedAdapter? =
    paired.firstOrNull { it.address == picked } ?: paired.filter { looksLikeObdAdapter(it.name) }.singleOrNull()

/**
 * Reads the car through a paired Bluetooth OBD adapter while a screen wants it
 * ([acquire]/[release]); otherwise the adapter is left alone, free for the other car or
 * another app. Questions only — see [isReadOnlyCommand].
 */
@SuppressLint("MissingPermission")
class ObdReader(context: Context, private val onState: (ObdState) -> Unit) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("obd", Context.MODE_PRIVATE)
    private val adapter: BluetoothAdapter? = runCatching { app.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()

    private var users = 0
    private var reading = false
    /** Changes whenever the running reader must stop; the old thread sees it and leaves. */
    @Volatile private var run = 0
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var wantFaults = false
    private var state = ObdState()

    fun paired(): List<PairedAdapter> = runCatching {
        adapter?.bondedDevices.orEmpty().map { PairedAdapter(it.address, runCatching { it.name }.getOrNull() ?: it.address) }
    }.getOrDefault(emptyList()).sortedByDescending { looksLikeObdAdapter(it.name) }

    val chosen: PairedAdapter? get() = chooseAdapter(paired(), prefs.getString("address", null))

    /** The user's pick; reconnects at once if a screen is waiting. */
    @Synchronized
    fun pick(address: String) {
        prefs.edit().putString("address", address).apply()
        if (users > 0) restart()
    }

    @Synchronized
    fun acquire() {
        users++
        if (!reading) restart()
    }

    /** Lets go of the adapter a little later, so moving between two screens doesn't reconnect. */
    @Synchronized
    fun release() {
        if (users == 0 || --users > 0) return
        val mine = run
        Thread {
            Thread.sleep(LINGER_MS)
            synchronized(this) {
                if (users == 0 && mine == run) {
                    update(mine) { ObdState() }
                    reading = false
                    run++
                    runCatching { socket?.close() }
                }
            }
        }.apply { isDaemon = true; name = "obd-release" }.start()
    }

    fun readFaults() { wantFaults = true; update(run) { it.copy(readingFaults = it.connected) } }

    private fun restart() {
        reading = true
        val mine = ++run
        runCatching { socket?.close() }
        Thread { loop(mine) }.apply { isDaemon = true; name = "obd" }.start()
    }

    @Synchronized
    private fun update(mine: Int, change: (ObdState) -> ObdState) {
        if (mine != run) return
        state = change(state)
        onState(state)
    }

    private fun loop(mine: Int) {
        while (mine == run) {
            val target = chosen
            val problem = when {
                adapter == null -> "Bu cihazda Bluetooth yok."
                !runCatching { adapter?.isEnabled == true }.getOrDefault(false) -> "Bluetooth kapalı."
                target == null -> "OBD adaptörü seçilmedi. Önce Bluetooth ayarlarından eşleştirin (PIN genelde 1234), sonra listeden seçin."
                else -> null
            }
            if (problem != null || target == null) {
                update(mine) { ObdState(status = problem.orEmpty()) }
            } else {
                update(mine) { ObdState(status = "${target.name} bağlanıyor…") }
                try {
                    val s = connect(target.address, mine)
                    try { talk(s, target.name, mine) } finally { runCatching { s.close() } }
                } catch (e: Exception) {
                    val why = (e as? ObdException)?.message ?: "Adaptöre bağlanılamadı. Takılı mı, başka bir cihaza bağlı mı?"
                    update(mine) { ObdState(status = why) }
                }
            }
            repeat(RETRY_STEPS) { if (mine == run) Thread.sleep(500) }
        }
    }

    private fun connect(address: String, mine: Int): BluetoothSocket {
        val device = adapter!!.getRemoteDevice(address)
        runCatching { adapter?.cancelDiscovery() }
        // Copies differ: the proper way, the same without encryption, then channel 1 directly.
        val ways: List<(BluetoothDevice) -> BluetoothSocket> = listOf(
            { it.createRfcommSocketToServiceRecord(SPP) },
            { it.createInsecureRfcommSocketToServiceRecord(SPP) },
            { it.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(it, 1) as BluetoothSocket },
        )
        for (way in ways) {
            if (mine != run) break
            val s = runCatching { way(device) }.getOrNull() ?: continue
            socket = s
            if (mine == run && runCatching { s.connect() }.isSuccess) return s
            runCatching { s.close() }
        }
        throw IOException("bağlanılamadı")
    }

    private fun talk(s: BluetoothSocket, name: String, mine: Int) {
        val session = ObdSession(s.inputStream, s.outputStream)
        update(mine) { it.copy(status = "$name bağlandı, araçla konuşuluyor…") }
        session.start()
        update(mine) { it.copy(connected = true, status = "$name bağlı", available = session.available) }
        var tick = 0
        var empty = 0
        var since = System.nanoTime()
        var rounds = 0
        while (mine == run) {
            if (wantFaults) {
                wantFaults = false
                update(mine) { it.copy(readingFaults = true) }
                val f = session.faultCodes()
                update(mine) { it.copy(faults = f, readingFaults = false) }
            }
            val got = session.read(pollPlan(session.available, tick, if (session.askingSeveral) 2 else 1))
            // The ignition went off: say so instead of leaving old numbers on the screen.
            empty = if (got.isEmpty()) empty + 1 else 0
            if (empty >= 5) throw ObdException("Araç yanıt vermeyi bıraktı. Kontak kapandı mı?")
            val volt = if (tick % 20 == 0) session.voltage() else null
            tick++
            rounds++
            val seconds = (System.nanoTime() - since) / 1e9
            val rate = if (seconds >= 2) (rounds / seconds).also { since = System.nanoTime(); rounds = 0 } else null
            update(mine) { it.copy(values = it.values + got, voltage = volt ?: it.voltage, perSecond = rate ?: it.perSecond) }
        }
    }

    private companion object {
        /** The serial-port service every classic Bluetooth OBD adapter offers. */
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val RETRY_STEPS = 10
        const val LINGER_MS = 8_000L
    }
}
