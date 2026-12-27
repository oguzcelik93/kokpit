package io.github.oguzcelik93.kokpit.kumanda

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.oguzcelik93.kokpit.obd.ObdPid
import io.github.oguzcelik93.kokpit.obd.ObdReader
import io.github.oguzcelik93.kokpit.obd.ObdState
import io.github.oguzcelik93.kokpit.obd.boostBar
import io.github.oguzcelik93.kokpit.obd.faultText

/** The live values as lines for the phone's screen: only what this car offers. */
fun obdLines(s: ObdState): List<Pair<String, String>> {
    fun f(v: Double, d: Int) = "%.${d}f".format(java.util.Locale.US, v).replace('.', ',')
    val lines = mutableListOf<Pair<String, String>>()
    for (pid in ObdPid.entries) {
        val v = s.values[pid] ?: continue
        if (pid == ObdPid.MAP) boostBar(v, s.values[ObdPid.BARO])?.let { lines += "Turbo basıncı" to "${f(it, 2)} bar" }
        else if (pid != ObdPid.BARO) lines += pid.label to "${f(v, pid.decimals)} ${pid.unit}"
    }
    s.voltage?.let { lines += "Akü" to "${f(it, 1)} V" }
    return lines
}

/**
 * "Araç değerleri (OBD)": the adapter read straight from the phone, for a car without
 * Kokpit in it (the Laguna) — or for the Tiguan, if its unit can't reach the adapter. Live
 * values and engine fault codes; only questions are ever sent to the car.
 */
class ObdActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val reader by lazy { ObdReader(this) { s -> main.post { if (!isDestroyed) show(s) } } }
    private var reading = false
    private lateinit var status: TextView
    private lateinit var values: TextView
    private lateinit var faults: TextView
    private lateinit var faultButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashNote.install(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG
        window.navigationBarColor = BG
        val pad = dp(24)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        fun add(v: TextView, gap: Int = 12) = v.also { column.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(gap) }) }
        add(text(24f, "#a9ec62", getString(R.string.obd_title)).apply { typeface = Typeface.DEFAULT_BOLD })
        status = add(text(16f, "#8fa77a"))
        values = add(text(22f, "#d8eec4"), 20)
        faultButton = Button(this).apply { style(getString(R.string.obd_faults)) { reader.readFaults() } }.also { add(it) }
        faults = add(text(17f, "#d8eec4"))
        add(Button(this).apply { style(getString(R.string.obd_pick)) { pick() } })
        add(text(14f, "#8fa77a", getString(R.string.obd_note)))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(BG)
            addView(column)
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= 30) {
                    val b = insets.getInsets(WindowInsets.Type.systemBars())
                    v.setPadding(b.left, b.top, b.right, b.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        })
        show(ObdState(status = getString(R.string.obd_starting)))
        if (!allowed()) requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
    }

    private fun allowed() = Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    override fun onStart() { super.onStart(); begin() }

    private fun begin() {
        if (reading || !allowed()) return
        reading = true
        reader.acquire()
    }

    override fun onStop() {
        if (reading) reader.release()
        reading = false
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (allowed()) begin() else status.text = getString(R.string.need_permission)
    }

    private fun show(s: ObdState) {
        val rate = if (s.connected && s.perSecond > 0) " · saniyede ${"%.1f".format(s.perSecond)} okuma" else ""
        status.text = s.status + rate
        values.text = obdLines(s).joinToString("\n") { "${it.first}:  ${it.second}" }
        faultButton.isEnabled = s.connected && !s.readingFaults
        faults.text = if (s.readingFaults) getString(R.string.obd_reading) else s.faults?.let(::faultText).orEmpty()
    }

    private fun pick() {
        val list = reader.paired()
        AlertDialog.Builder(this)
            .setTitle(R.string.obd_pick)
            .setItems(list.map { it.name }.toTypedArray()) { _, i -> reader.pick(list[i].address) }
            .setNeutralButton(R.string.obd_pair) { _, _ -> runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) } }
            .show()
    }

    private fun Button.style(label: String, onClick: () -> Unit) {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor("#d8eec4"))
        setBackgroundColor(Color.parseColor("#1a2214"))
        minHeight = dp(56)
        setOnClickListener { onClick() }
    }

    private fun text(size: Float, color: String, value: String = "") = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(Color.parseColor(color))
        setLineSpacing(0f, 1.25f)
        text = value
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object { val BG = Color.parseColor("#0b0d0a") }
}
