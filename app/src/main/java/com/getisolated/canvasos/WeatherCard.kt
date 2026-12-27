package com.getisolated.canvasos

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/**
 * Local addition: the weather as a card on the home screen, top left, beside the small player
 * ([Prefs.weatherCard]): the sky and temperature now, the place, and the three days after today.
 * Its glass is the dock's, clear ([LiveSlab], see-through): the wallpaper or the film behind Home
 * shows through it untouched, under the same rim of light. Nothing to press:
 * the full forecast stays in the Control Center. While it shows, the small reading beside the
 * clock is put away ([HomeActivity]).
 */
class WeatherCard(ctx: Context) : LinearLayout(ctx) {
    private val icon = ImageView(ctx)
    private val temp = label(18f, 500)
    private val place = label(10.5f, 600).apply {
        setSingleLine(true)
        maxWidth = dp(170)
        ellipsize = TextUtils.TruncateAt.END
    }
    private val sky = label(9.5f, 400, SOFT).apply { setSingleLine(true) }
    private val divider = View(ctx).apply { setBackgroundColor(Color.argb(90, 255, 255, 255)) }
    private val days = List(DAYS) { DayCell(ctx) }

    private inner class DayCell(ctx: Context) : LinearLayout(ctx) {
        val name = label(9f, 500, SOFT)
        val glyph = ImageView(ctx)
        val temps = label(9.5f, 600)

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(name)
            addView(LinearLayout(ctx).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(glyph, LayoutParams(dp(11), dp(11)).apply { marginEnd = dp(4) })
                addView(temps)
            }, LayoutParams(-2, -2).apply { topMargin = dp(1.5f) })
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(18), 0, dp(22), 0)
        visibility = GONE
        addView(icon, LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(7) })
        addView(temp, LayoutParams(-2, -2).apply { marginEnd = dp(11) })
        addView(LinearLayout(ctx).apply {
            orientation = VERTICAL
            addView(place, LayoutParams(-2, -2))
            addView(sky, LayoutParams(-2, -2).apply { topMargin = dp(1.5f) })
        })
        addView(divider, LayoutParams(dp(1), dp(18)).apply { marginStart = dp(16); marginEnd = dp(2) })
        days.forEach { addView(it, LayoutParams(-2, -2).apply { marginStart = dp(14) }) }
    }

    private val pill = ClearPill(this)

    /** The glass is cut to the card's size: again whenever the forecast changes its width. */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pill.size(w, h)
    }

    private fun label(size: Float, weight: Int, color: Int = Color.WHITE): TextView =
        context.text(size, color, weight = weight).apply {
            // Clear glass: the shadow alone keeps the type readable over sand and sky.
            setShadowLayer(dp(2.5f).toFloat(), 0f, dp(0.5f).toFloat(), Color.argb(120, 0, 0, 0))
        }

    /** Shows [f] for [placeName]; with no forecast (off, offline, none kept) the card is put away. */
    fun bind(placeName: String, f: Weather.Forecast?) {
        if (f == null) { visibility = GONE; return }
        setImage(icon, Weather.icon(f))
        put(temp, Weather.degrees(f.temp))
        put(place, placeName)
        place.visibility = if (placeName.isEmpty()) GONE else VISIBLE
        put(sky, Weather.label(f.code, f.isDay))
        val next = Weather.upcoming(f).drop(1).take(DAYS)
        divider.visibility = if (next.isEmpty()) GONE else VISIBLE
        days.forEachIndexed { i, cell ->
            val d = next.getOrNull(i)
            cell.visibility = if (d == null) GONE else VISIBLE
            if (d == null) return@forEachIndexed
            put(cell.name, shortDay(d.date))
            setImage(cell.glyph, Weather.icon(Weather.kind(d.code)))
            put(cell.temps, "${Weather.degrees(d.min)} / ${Weather.degrees(d.max)}")
        }
        visibility = VISIBLE
    }

    private fun put(v: TextView, s: String) { if (v.text.toString() != s) v.text = s }

    private fun setImage(v: ImageView, res: Int) { if (v.tag != res) { v.setImageResource(res); v.tag = res } }

    private fun shortDay(date: String): String =
        runCatching { LocalDate.parse(date).dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.US) }.getOrDefault(date)

    companion object {
        /** Thinner than the small player ([HomePlayer.HEIGHT_DP]) it shares a row with, centred on it. */
        const val HEIGHT_DP = 34
        private const val DAYS = 3
        private val SOFT = Color.argb(225, 255, 255, 255)
    }
}

/**
 * Local addition: the dock's clear glass for a small pill on the home screen (the weather card,
 * the small player): the picture or film behind shows through untouched under the slab's rim of
 * light ([LiveSlab], see-through), with a light smoke so white type reads over sand or sky.
 * [lit] is the focused look: white enough for dark ink.
 */
class ClearPill(private val owner: View) {
    private val veil = android.graphics.drawable.GradientDrawable().apply { setColor(VEIL) }
    private var slab: LiveSlab? = null

    var lit = false
        set(v) {
            if (field == v) return
            field = v
            veil.setColor(if (v) LIT else VEIL)
            owner.invalidate()
        }

    /** Cuts the glass to the pill's size; from the owner's onSizeChanged. */
    fun size(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val g = LiveSlab(w, h, h / 2f).apply { seeThrough = true; strength = 1f }
        slab = g
        veil.cornerRadius = h / 2f
        owner.post { if (slab === g) owner.background = android.graphics.drawable.LayerDrawable(arrayOf(veil, g)) }
        // The rim's light is worked out per pixel: not on the main thread.
        Thread { g.prepare(); owner.post { if (slab === g) owner.invalidate() } }.start()
    }

    companion object {
        /** The smoke in the glass: dark enough for the type, light enough that the picture still shows through. */
        private val VEIL = Color.argb(84, 6, 18, 26)
        private val LIT = Color.argb(225, 255, 255, 255)
    }
}
