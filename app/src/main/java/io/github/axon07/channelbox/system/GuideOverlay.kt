package io.github.axon07.channelbox.system

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import io.github.axon07.channelbox.data.ChannelEntity

/**
 * Cablebox: the guide as a translucent side panel drawn over YouTube TV or Spectrum, so surfing
 * doesn't bounce through Cablebox. The provider video keeps playing beside it. The window is not
 * focusable on purpose: keys keep flowing to the app on screen, where [RemoteAccessibilityService]
 * sees them first and drives the selection (up/down to move, OK to tune, Back to close, digits to
 * jump). Tuning reuses the normal number path, so YouTube TV retunes behind the overlay and the
 * CB-13 injector will serve Spectrum the same way once it lands. Call every method on the main
 * thread. Needs the SYSTEM_ALERT_WINDOW permission (already declared); without the runtime grant
 * the service falls back to opening the full guide instead.
 */
object GuideOverlay {

    private var root: View? = null
    private var rows: Rows? = null
    private var list: ListView? = null
    private var echo: TextView? = null
    private var channels: List<ChannelEntity> = emptyList()
    private var selected = 0
    private val digits = StringBuilder()

    val isShowing: Boolean get() = root != null

    /** Shows the channel list over whatever app is on screen. False when there is nothing to show. */
    fun show(context: Context, entries: List<ChannelEntity>): Boolean {
        dismiss(context)
        if (entries.isEmpty()) return false
        channels = entries
        selected = 0
        digits.clear()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = context.resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(pad, pad, pad, pad)
        }
        panel.addView(TextView(context).apply {
            text = "Cablebox guide"
            textSize = 26f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        echo = TextView(context).apply {
            textSize = 20f
            setTextColor(Color.LTGRAY)
        }
        panel.addView(echo)
        rows = Rows(context, entries.map { "${it.number} – ${it.name}" })
        val items = ListView(context).apply {
            adapter = rows
            isFocusable = false
        }
        list = items
        panel.addView(items, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        panel.addView(TextView(context).apply {
            text = "Up/down moves · OK tunes · digits jump · Back closes"
            textSize = 16f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER_HORIZONTAL
        })
        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
        // Side panel, not full screen: the provider video stays visible on the right.
        val width = (400 * density).toInt()
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.START or Gravity.TOP
        params.title = "CableboxGuide"
        wm.addView(panel, params)
        root = panel
        refresh()
        return true
    }

    fun dismiss(context: Context) {
        val view = root ?: return
        root = null
        rows = null
        list = null
        echo = null
        channels = emptyList()
        runCatching {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view)
        }
    }

    fun move(context: Context, delta: Int) {
        if (root == null || channels.isEmpty()) return
        selected = ((selected + delta) % channels.size + channels.size) % channels.size
        digits.clear()
        refresh()
    }

    fun currentNumber(): Int? = channels.getOrNull(selected)?.number

    /**
     * Digits jump the selection to the first channel starting with them. Returns the number once
     * four are in (tune it); otherwise null (wait for more, or OK for the jumped-to channel).
     */
    fun typeDigit(context: Context, digit: Int): Int? {
        if (root == null) return null
        digits.append(digit)
        val prefix = digits.toString()
        channels.indexOfFirst { it.number.toString().startsWith(prefix) }
            .takeIf { it >= 0 }?.let { selected = it }
        refresh()
        if (digits.length < 4) return null
        digits.clear()
        return prefix.toIntOrNull()
    }

    private fun refresh() {
        val match = if (digits.isEmpty()) "" else {
            val prefix = digits.toString()
            channels.firstOrNull { it.number.toString().startsWith(prefix) }
                ?.let { "  $prefix – ${it.name}" } ?: "  $prefix"
        }
        echo?.text = match
        rows?.selected = selected
        rows?.notifyDataSetChanged()
        list?.setSelection(selected)
    }

    private class Rows(context: Context, rows: List<String>) :
        ArrayAdapter<String>(context, android.R.layout.simple_list_item_1, rows) {

        var selected = 0

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = super.getView(position, convertView, parent) as TextView
            val density = parent.resources.displayMetrics.density
            val pad = (16 * density).toInt()
            view.setPadding(pad, pad / 2, pad, pad / 2)
            view.textSize = 22f
            view.setTextColor(Color.WHITE)
            if (position == selected) {
                view.setBackgroundColor(Color.DKGRAY)
                view.setTypeface(null, Typeface.BOLD)
            } else {
                view.setBackgroundColor(Color.TRANSPARENT)
                view.setTypeface(null, Typeface.NORMAL)
            }
            return view
        }
    }
}
