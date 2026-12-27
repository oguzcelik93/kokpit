package io.github.oguzcelik93.kokpit.kumanda

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.oguzcelik93.kokpit.obd.ObdPid
import io.github.oguzcelik93.kokpit.obd.ObdReader
import io.github.oguzcelik93.kokpit.obd.ObdState
import io.github.oguzcelik93.kokpit.obd.boostBar
import io.github.yorulmazsinan.kokpit.track.StartLine
import io.github.yorulmazsinan.kokpit.track.TrackFix
import io.github.yorulmazsinan.kokpit.track.TrackSession
import io.github.yorulmazsinan.kokpit.track.TrackState
import io.github.yorulmazsinan.kokpit.track.formatDelta
import io.github.yorulmazsinan.kokpit.track.formatLap

/** A fix worse than this can't say where the start line is. */
const val LAP_MAX_ACCURACY_M = 20f

/** Last lap against the best one before it: negative = a new best. Null until there are two laps. */
fun lapDelta(s: TrackState): Long? =
    if (s.laps.size < 2) null else s.laps.last() - s.laps.dropLast(1).min()

/** The adapter's values that matter on track, in one line; empty when nothing is connected. */
fun trackObdLine(s: ObdState): String {
    if (!s.connected) return ""
    fun f(v: Double, d: Int) = "%.${d}f".format(java.util.Locale.US, v).replace('.', ',')
    return listOfNotNull(
        s.values[ObdPid.RPM]?.let { "${f(it, 0)} d/dk" },
        boostBar(s.values[ObdPid.MAP], s.values[ObdPid.BARO])?.let { "turbo ${f(it, 2)} bar" },
        s.values[ObdPid.COOLANT]?.let { "su ${f(it, 0)}°" },
        s.values[ObdPid.OIL]?.let { "yağ ${f(it, 0)}°" },
    ).joinToString("  ·  ")
}

/**
 * "Pist modu" on the phone: the same lap timing as Kokpit's, with the phone's own GPS — for
 * the Laguna, and for the Tiguan while its unit has no GPS fix. The OBD line fills in if an
 * adapter is paired. Position never leaves the phone.
 */
class LapActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("lap", Context.MODE_PRIVATE) }
    private val session by lazy { TrackSession(TrackState(line = savedLine())) }
    private val reader by lazy { ObdReader(this) { s -> main.post { obd = s } } }
    private var obd = ObdState()
    private var obdOn = false
    private var last: TrackFix? = null
    private var accuracy = Float.MAX_VALUE

    private lateinit var gps: TextView
    private lateinit var speed: TextView
    private lateinit var lap: TextView
    private lateinit var laps: TextView
    private lateinit var delta: TextView
    private lateinit var extra: TextView
    private lateinit var car: TextView
    private lateinit var line: Button

    // A full object, not a lambda: before Android 11 the other callbacks have no default body.
    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) = onFix(l)
        @Deprecated("Required on API < 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }
    private val tick = object : Runnable {
        override fun run() { refresh(); main.postDelayed(this, 50) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashNote.install(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Ui.BG
        window.navigationBarColor = Ui.BG
        build()
        if (!hasGpsPermission()) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
    }

    /** Side by side when the phone lies in its holder, one above the other when upright. */
    private fun build() {
        val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        fun LinearLayout.put(v: View) = addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        fun number(size: Float) = label(size, Ui.FG).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); gravity = Gravity.CENTER_HORIZONTAL; maxLines = 1 }

        gps = label(15f, Ui.DIM)
        speed = number(if (wide) 72f else 64f)
        extra = label(18f, Ui.FG).apply { gravity = Gravity.CENTER_HORIZONTAL }
        car = label(17f, Ui.TITLE).apply { gravity = Gravity.CENTER_HORIZONTAL }
        lap = number(if (wide) 60f else 56f)
        delta = label(26f, Ui.TITLE).apply { gravity = Gravity.CENTER_HORIZONTAL; typeface = Typeface.DEFAULT_BOLD }
        laps = label(18f, Ui.FG)
        line = button(getString(R.string.lap_line), primary = true) { setLine() }
        val first = column().apply { put(gps); put(speed); put(extra); put(car) }
        val second = column().apply {
            put(lap); put(delta); put(line)
            put(button(getString(R.string.lap_reset)) { session.reset(SystemClock.elapsedRealtime()); refresh() })
            put(laps)
            put(label(13f, Ui.DIM, getString(R.string.lap_note)))
        }
        val both = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            listOf(first, second).forEach { addView(it, if (wide) LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(both); keepClearOfBars() })
        refresh()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        build()
    }

    private fun hasGpsPermission() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    override fun onStart() {
        super.onStart()
        listen()
        // OBD is a bonus here: used if allowed already, never asked for.
        if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            if (reader.chosen != null) { obdOn = true; reader.acquire() }
        }
        main.post(tick)
    }

    @SuppressLint("MissingPermission")
    private fun listen() {
        if (!hasGpsPermission()) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        runCatching { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper()) }
    }

    override fun onStop() {
        main.removeCallbacks(tick)
        getSystemService(LocationManager::class.java)?.removeUpdates(listener)
        if (obdOn) reader.release()
        obdOn = false
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        listen()
        refresh()
    }

    private fun onFix(l: Location) {
        accuracy = if (l.hasAccuracy()) l.accuracy else Float.MAX_VALUE
        val fix = TrackFix(l.elapsedRealtimeNanos / 1_000_000, l.latitude, l.longitude, if (l.hasSpeed()) l.speed * 3.6 else 0.0)
        last = fix
        session.onFix(fix)
    }

    private fun gpsFresh() = last?.let { SystemClock.elapsedRealtime() - it.timeMs < 3_000 } == true

    private fun setLine() {
        val fix = last?.takeIf { gpsFresh() && accuracy <= LAP_MAX_ACCURACY_M } ?: return
        session.setLine(fix)
        prefs.edit().putString("lat", fix.lat.toString()).putString("lon", fix.lon.toString()).apply()
        refresh()
    }

    private fun savedLine(): StartLine? {
        val lat = prefs.getString("lat", null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString("lon", null)?.toDoubleOrNull() ?: return null
        return StartLine(lat, lon)
    }

    private fun refresh() {
        val s = session.state
        val fresh = gpsFresh()
        val ready = fresh && accuracy <= LAP_MAX_ACCURACY_M
        gps.text = getString(
            when {
                !hasGpsPermission() -> R.string.lap_need_gps
                !fresh -> R.string.lap_gps_wait
                !ready -> R.string.lap_gps_weak
                else -> R.string.lap_gps_ok
            },
        )
        gps.setTextColor(if (ready) Ui.TITLE else Ui.DIM)
        speed.text = if (fresh) "%d".format(Math.round(last!!.speedKmh)) else "—"
        extra.text = getString(R.string.lap_extra, if (s.maxKmh > 0) "%d".format(Math.round(s.maxKmh)) else "—", formatLap(s.bestZeroToHundredMs))
        car.text = trackObdLine(obd)
        lap.text = if (s.line == null) "—" else s.lapStartMs?.let { formatLap(SystemClock.elapsedRealtime() - it) } ?: getString(R.string.lap_wait_line)
        val d = lapDelta(s)
        delta.text = formatDelta(d)
        delta.setTextColor(if (d != null && d > 0) Ui.BAD else Ui.TITLE)
        line.isEnabled = ready
        line.alpha = if (ready) 1f else 0.4f
        laps.text = s.laps.withIndex().reversed().joinToString("\n") { (i, t) -> "Tur ${i + 1}   ${formatLap(t)}" + if (t == s.bestLap) "  ★" else "" }
    }
}
