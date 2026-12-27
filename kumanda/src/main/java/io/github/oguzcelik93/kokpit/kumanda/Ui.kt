package io.github.oguzcelik93.kokpit.kumanda

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.TextView

/** The small screens' shared look (same colors as the main one). */
internal object Ui {
    val BG = Color.parseColor("#0b0d0a")
    val FG = Color.parseColor("#d8eec4")
    val DIM = Color.parseColor("#8fa77a")
    val TITLE = Color.parseColor("#a9ec62")
    val ACCENT = Color.parseColor("#8dd443")
    val CARD = Color.parseColor("#1a2214")
    val BAD = Color.parseColor("#ff8a80")
}

internal fun Activity.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

internal fun Activity.label(size: Float, color: Int, value: String = "") = TextView(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    setTextColor(color)
    setLineSpacing(0f, 1.2f)
    text = value
}

internal fun Activity.button(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    setTextSize(TypedValue.COMPLEX_UNIT_SP, if (primary) 19f else 16f)
    setTextColor(if (primary) Ui.BG else Ui.FG)
    setBackgroundColor(if (primary) Ui.ACCENT else Ui.CARD)
    minHeight = dp(if (primary) 64 else 56)
    setOnClickListener { onClick() }
}

/** Edge to edge (Android 15+): keeps the content clear of the bars and the camera cutout. */
internal fun View.keepClearOfBars() = setOnApplyWindowInsetsListener { v, insets ->
    if (Build.VERSION.SDK_INT >= 30) {
        val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        v.setPadding(b.left, b.top, b.right, b.bottom)
    } else {
        @Suppress("DEPRECATION")
        v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
    }
    insets
}
