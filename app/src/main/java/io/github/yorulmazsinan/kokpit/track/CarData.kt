package io.github.yorulmazsinan.kokpit.track

import io.github.yorulmazsinan.kokpit.headunit.HeadUnit
import android.content.Context
import io.github.oguzcelik93.kokpit.obd.ObdPid
import io.github.oguzcelik93.kokpit.obd.ObdReader
import io.github.oguzcelik93.kokpit.obd.ObdState
import io.github.oguzcelik93.kokpit.obd.boostBar
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Where a value comes from: the unit's CAN decoder, or a Bluetooth OBD adapter. */
enum class SignalSource { UNIT, OBD }

/**
 * Every car value Kokpit knows how to show. [UNIT] ones are what the head unit's vendor
 * services hand out (only when a CAN decoder is fitted and set up); [OBD] ones need the
 * adapter on the car's diagnostic socket ([ObdReader]).
 */
enum class Signal(val label: String, val unit: String, val source: SignalSource, val decimals: Int = 0) {
    SPEED("Hız (araçtan)", "km/h", SignalSource.UNIT),
    OUTSIDE_TEMP("Dış sıcaklık", "°C", SignalSource.UNIT, 1),
    FUEL("Yakıt (araçtan)", "", SignalSource.UNIT),
    ODOMETER("Kilometre (araçtan)", "km", SignalSource.UNIT),
    BRAKE("Fren / el freni", "", SignalSource.UNIT),
    REVERSE("Geri vites", "", SignalSource.UNIT),
    LEFT_SIGNAL("Sol sinyal", "", SignalSource.UNIT),
    RIGHT_SIGNAL("Sağ sinyal", "", SignalSource.UNIT),
    HAZARD("Dörtlü", "", SignalSource.UNIT),
    HEADLIGHTS("Farlar / gece", "", SignalSource.UNIT),

    OBD_SPEED("Hız (OBD)", "km/h", SignalSource.OBD),
    RPM("Devir", "d/dk", SignalSource.OBD),
    BOOST("Turbo basıncı", "bar", SignalSource.OBD, 2),
    OIL_TEMP("Yağ sıcaklığı", "°C", SignalSource.OBD),
    COOLANT_TEMP("Su sıcaklığı", "°C", SignalSource.OBD),
    INTAKE_TEMP("Emme havası", "°C", SignalSource.OBD),
    THROTTLE("Gaz pedalı", "%", SignalSource.OBD),
    BATTERY("Akü", "V", SignalSource.OBD, 1),
    LOAD("Motor yükü", "%", SignalSource.OBD),
    TIMING("Ateşleme avansı", "°", SignalSource.OBD, 1),
    MAF("Hava akışı", "g/s", SignalSource.OBD, 1),
    RAIL("Yakıt rayı basıncı", "bar", SignalSource.OBD),
    AMBIENT("Dış hava (OBD)", "°C", SignalSource.OBD),
    FUEL_LEVEL("Yakıt seviyesi", "%", SignalSource.OBD),
    TRIM_SHORT("Yakıt düzeltmesi (anlık)", "%", SignalSource.OBD, 1),
    TRIM_LONG("Yakıt düzeltmesi (uzun)", "%", SignalSource.OBD, 1),
}

/** The adapter's values under the names the screens use; what the car doesn't offer is left out. */
fun obdSignals(s: ObdState): Map<Signal, Double> {
    val v = s.values
    return listOf(
        Signal.OBD_SPEED to v[ObdPid.SPEED],
        Signal.RPM to v[ObdPid.RPM],
        Signal.BOOST to boostBar(v[ObdPid.MAP], v[ObdPid.BARO]),
        Signal.OIL_TEMP to v[ObdPid.OIL],
        Signal.COOLANT_TEMP to v[ObdPid.COOLANT],
        Signal.INTAKE_TEMP to v[ObdPid.INTAKE],
        Signal.THROTTLE to (v[ObdPid.PEDAL] ?: v[ObdPid.THROTTLE]),
        Signal.BATTERY to s.voltage,
        Signal.LOAD to v[ObdPid.LOAD],
        Signal.TIMING to v[ObdPid.TIMING],
        Signal.MAF to v[ObdPid.MAF],
        Signal.RAIL to v[ObdPid.RAIL],
        Signal.AMBIENT to v[ObdPid.AMBIENT],
        Signal.FUEL_LEVEL to v[ObdPid.FUEL_LEVEL],
        Signal.TRIM_SHORT to v[ObdPid.TRIM_SHORT],
        Signal.TRIM_LONG to v[ObdPid.TRIM_LONG],
    ).mapNotNull { (k, x) -> x?.let { k to it } }.toMap()
}

/** Pist modu's six tiles: what this car really gives, most useful first; before connecting, what is awaited. */
fun trackTiles(states: Map<Signal, SignalState>, obdConnected: Boolean): List<Signal> {
    val wanted = listOf(Signal.OIL_TEMP, Signal.BOOST, Signal.RPM, Signal.COOLANT_TEMP, Signal.INTAKE_TEMP, Signal.THROTTLE, Signal.LOAD, Signal.BATTERY, Signal.TIMING, Signal.MAF)
    return if (obdConnected) wanted.filter { states[it]?.value != null }.take(6) else wanted.take(6)
}

/** What we know of one signal: its latest value, and whether it ever answered or moved. */
data class SignalState(val value: Double? = null, val answered: Boolean = false, val changed: Boolean = false) {
    fun next(v: Double?): SignalState = SignalState(
        value = v,
        answered = answered || v != null,
        changed = changed || (v != null && value != null && v != value),
    )
}

/** "23.5°C", "23,5 C", "-4" → number; anything without a number → null. */
fun parseTemperature(text: String?): Double? =
    Regex("""-?\d+(?:[.,]\d+)?""").find(text ?: return null)?.value?.replace(',', '.')?.toDouble()

/** A value for the screen: "—" when there is none, on/off for switch-like signals. */
fun formatSignal(signal: Signal, value: Double?): String {
    if (value == null) return "—"
    if (signal.unit.isEmpty() && signal != Signal.FUEL) return if (value != 0.0) "Açık" else "Kapalı"
    return if (signal.decimals == 0) "%d".format(Math.round(value)) else "%.${signal.decimals}f".format(value).replace('.', ',')
}

/**
 * Reads the car values the unit already hands out, only while a screen asks for them
 * ([acquire]/[release]), a few times a second. Read-only: the same documented calls the
 * report's "[head unit]" section uses, nothing is ever sent to the car.
 */
class CarData(context: Context, private val headUnit: HeadUnit, private val scope: CoroutineScope) {
    private val _states = MutableStateFlow(Signal.entries.associateWith { SignalState() })
    val states: StateFlow<Map<Signal, SignalState>> = _states.asStateFlow()
    private val _obd = MutableStateFlow(ObdState())
    /** The Bluetooth OBD adapter: connection, fault codes. Its values are in [states]. */
    val obd: StateFlow<ObdState> = _obd.asStateFlow()
    val reader = ObdReader(context) { s ->
        _obd.value = s
        val v = obdSignals(s)
        _states.update { all -> all.mapValues { (k, st) -> if (k.source == SignalSource.OBD) (if (s.connected) st.next(v[k]) else SignalState()) else st } }
    }


    private var users = 0
    private var job: Job? = null

    @Synchronized
    fun acquire() {
        reader.acquire()
        if (users++ > 0) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val read = readUnit()
                _states.update { all -> all.mapValues { (s, st) -> if (s.source == SignalSource.UNIT) st.next(read[s]) else st } }
                delay(POLL_MS)
            }
        }
    }

    @Synchronized
    fun release() {
        reader.release()
        if (--users > 0) return
        users = 0
        job?.cancel()
        job = null
    }

    private fun readUnit(): Map<Signal, Double?> {
        val c = headUnit.common
        val k = headUnit.car
        fun Int?.d() = this?.toDouble()
        return mapOf(
            Signal.SPEED to (k?.speed().d() ?: c?.speed()?.toDouble()),
            Signal.OUTSIDE_TEMP to parseTemperature(c?.temperature()),
            Signal.FUEL to k?.fuelLeft().d(),
            Signal.ODOMETER to k?.totalKilometres().d(),
            Signal.BRAKE to c?.brakeState().d(),
            Signal.REVERSE to c?.reverseState().d(),
            Signal.LEFT_SIGNAL to k?.leftSignal().d(),
            Signal.RIGHT_SIGNAL to k?.rightSignal().d(),
            Signal.HAZARD to k?.hazard().d(),
            Signal.HEADLIGHTS to c?.nightMode()?.let { if (it) 1.0 else 0.0 },
        )
    }

    private companion object {
        const val POLL_MS = 300L
    }
}
