package com.streamarc.tv.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import com.streamarc.tv.data.EpgProgramme
import com.streamarc.tv.data.Format
import com.streamarc.tv.data.Stream
import kotlin.math.max
import kotlin.math.min

/**
 * Classic TV-guide grid: channels down the left, a time ruler across the top,
 * programme blocks sized by duration, a "now" line, and D-pad navigation
 * (left/right between programmes, up/down between channels, OK to play,
 * long-press OK for the context menu). Everything is drawn on a canvas so it
 * stays smooth with hundreds of channels.
 */
class EpgGridView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    interface Listener {
        fun onFocusChanged(channel: Stream, programme: EpgProgramme?)
        fun onChannelClick(channel: Stream)
        fun onChannelLongClick(channel: Stream)
        /** Called once per channel the first time it scrolls into view. */
        fun onNeedEpg(channel: Stream)
    }

    var listener: Listener? = null

    /** Returns the channel's programmes from a preloaded guide, or null to fall back to a fetch. */
    var guideLookup: ((Stream) -> List<EpgProgramme>?)? = null
    var favorites: Set<String> = emptySet()
        set(value) { field = value; invalidate() }

    private var channels: List<Stream> = emptyList()
    // Both are capped, least recently used first out: scrolling through a few thousand channels used to keep every
    // programme list and every logo bitmap for as long as the guide stayed open (it stays open behind the player).
    private val epg = object : LinkedHashMap<String, List<EpgProgramme>?>(256, 0.75f, true) {   // null = requested, not loaded yet
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<EpgProgramme>?>?) = size > MAX_EPG_ROWS
    }
    private val logos = object : LinkedHashMap<String, Bitmap?>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap?>?) = size > MAX_LOGOS
    }

    /** Drops the logo bitmaps (they reload on demand); called when the guide goes behind the player. */
    fun trimMemory() { logos.clear() }

    private val d = resources.displayMetrics.density
    private var channelColW = 170 * d
    /** A wider channel column (used for the long names of 24/7 channels). */
    var wideNames = false
        set(value) { field = value; channelColW = columnWidth(width); invalidate() }

    private fun columnWidth(w: Int): Float = if (w < 520 * d) 118 * d else (if (wideNames) 240 else 170) * d
    private val rowH = 58 * d
    private val headerH = 32 * d
    /** Scale chosen so about two hours fit across the programme area (never tighter than 3.4dp/min). */
    private var pxPerMin = 3.4f * d
    private val hoursAcross = 2f
    private val gap = 2 * d
    private val corner = 6 * d

    private var windowStart: Long
    private var windowEnd: Long
    private var scrollX = 0f
    private var scrollY = 0f
    private var focusRow = 0
    private var focusTime: Long = System.currentTimeMillis() / 1000

    private val bgPaint = Paint().apply { color = 0xFF0A1628.toInt() }
    private val colPaint = Paint().apply { color = 0xFF0D1F3C.toInt() }
    private val headerPaint = Paint().apply { color = 0xFF0F2140.toInt() }
    private val linePaint = Paint().apply { color = 0xFF1E3A5F.toInt(); strokeWidth = 1 * d }
    private val nowPaint = Paint().apply { color = 0xFFA78BFA.toInt(); strokeWidth = 2 * d }
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2B3243.toInt() }
    private val cellNowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3A4358.toInt() }
    private val cellPastPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222838.toInt() }
    private val cellFocusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF8FAFC.toInt() }
    private val focusStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFA78BFA.toInt(); style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val rowFocusPaint = Paint().apply { color = 0x1AFFFFFF }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 14 * d }
    private val titleFocusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0A1628.toInt(); textSize = 14 * d }
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF94A3B8.toInt(); textSize = 11 * d }
    private val subFocusPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF475569.toInt(); textSize = 11 * d }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFA78BFA.toInt() }
    private val channelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13 * d }
    private val timePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFCBD5E1.toInt(); textSize = 12 * d }
    private val placeholder: Drawable? = context.getDrawable(com.streamarc.tv.R.drawable.ic_placeholder)

    // Drawing a frame used to trim every visible title to its cell, format two clock times per cell and allocate a
    // rectangle per cell, every frame: 35 to 50 ms a frame on a TV box, three times what a smooth scroll allows. The
    // trimmed texts are remembered (they only change when a cell's width does) and the scratch objects are reused.
    private val drawRect = RectF()
    private val logoRect = RectF()
    private val markerPath = android.graphics.Path()
    private val fitted = object : LinkedHashMap<String, CharSequence>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CharSequence>?) = size > 600
    }
    private val names = object : LinkedHashMap<String, Pair<CharSequence, CharSequence?>>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<CharSequence, CharSequence?>>?) = size > 300
    }
    private var fittedZone = ""

    private fun fit(text: String, paint: TextPaint, avail: Float): CharSequence {
        val key = "$text\u0000${avail.toInt()}\u0000${paint.textSize.toInt()}"
        return fitted[key] ?: TextUtils.ellipsize(text, paint, avail, TextUtils.TruncateAt.END).also { fitted[key] = it }
    }

    private fun fitTimes(start: Long, end: Long, paint: TextPaint, avail: Float): CharSequence {
        val key = "\u0001$start|$end|${avail.toInt()}"
        return fitted[key] ?: TextUtils.ellipsize(Format.timeRange(start, end), paint, avail, TextUtils.TruncateAt.END).also { fitted[key] = it }
    }

    private val ticker = object : Runnable {
        override fun run() { rollWindow(); invalidate(); postDelayed(this, 60_000) }
    }

    /**
     * As the clock moves on, drop half-hour slots that are over so the grid always starts at
     * the slot in progress. Keeps whatever the user has scrolled to.
     */
    private fun rollWindow() {
        val now = System.currentTimeMillis() / 1000
        val wanted = (now / 1800) * 1800
        if (wanted <= windowStart) return
        val shiftPx = (wanted - windowStart) / 60f * pxPerMin
        windowStart = wanted
        windowEnd = windowStart + 24 * 3600
        scrollX = (scrollX - shiftPx).coerceAtLeast(0f)
        if (focusTime < windowStart) focusTime = windowStart
        scrollX = scrollX.coerceIn(0f, maxScrollX())
    }

    init {
        val now = System.currentTimeMillis() / 1000
        windowStart = (now / 1800) * 1800                 // the half-hour slot in progress
        windowEnd = windowStart + 24 * 3600
        isFocusable = true
        isClickable = true
    }

    // ---- Data ----------------------------------------------------------

    fun setChannels(list: List<Stream>) {
        channels = list
        focusRow = focusRow.coerceIn(0, max(0, list.size - 1))
        scrollY = 0f
        invalidate()
        if (list.isNotEmpty()) post { notifyFocus() }
    }

    private var invalidatePending = false

    fun setEpg(streamId: String, programmes: List<EpgProgramme>) {
        epg[streamId] = programmes
        if (!invalidatePending) {
            invalidatePending = true
            postDelayed({ invalidatePending = false; invalidate() }, 80)
        }
        if (channels.getOrNull(focusRow)?.streamId == streamId) notifyFocus()
    }

    fun focusedChannel(): Stream? = channels.getOrNull(focusRow)

    // ---- Lifecycle -----------------------------------------------------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Phones held upright: a slimmer channel column so the programmes get the width.
        channelColW = columnWidth(w)
        val area = w - channelColW
        if (area > 0) {
            val focusMinutes = (scrollX / pxPerMin)
            pxPerMin = max(3.4f * d, area / (hoursAcross * 60f))
            scrollX = (focusMinutes * pxPerMin).coerceIn(0f, maxScrollX())
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); rollWindow(); postDelayed(ticker, 60_000) }
    override fun onDetachedFromWindow() { removeCallbacks(ticker); super.onDetachedFromWindow() }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
        if (gainFocus) notifyFocus()
    }

    // ---- Programme helpers ---------------------------------------------

    private fun programmesFor(ch: Stream): List<EpgProgramme> {
        val id = ch.streamId ?: return emptyList()
        if (!epg.containsKey(id)) {
            val bulk = guideLookup?.invoke(ch)
            if (bulk != null) {
                epg[id] = bulk
            } else {
                epg[id] = null
                listener?.onNeedEpg(ch)
            }
        }
        return epg[id] ?: emptyList()
    }

    /** Call after the full guide arrives: rows that were still loading resolve from it. */
    fun guideLoaded() {
        val pending = epg.filterValues { it == null || it.isEmpty() }.keys.toList()
        for (id in pending) epg.remove(id)
        invalidate()
        notifyFocus()
    }

    private fun visiblePlaceholder(ch: Stream): EpgProgramme {
        val loaded = ch.streamId?.let { epg[it] } != null
        return EpgProgramme(if (loaded) "No programme information" else "Loading…", "", windowStart, windowEnd)
    }

    /** The programme under the focus time on a row, or a placeholder covering the window. */
    private fun programmeAt(ch: Stream, time: Long): EpgProgramme {
        val list = programmesFor(ch)
        return list.firstOrNull { time >= it.start && time < it.end }
            ?: list.firstOrNull { it.start > time }?.let { next ->
                // Gap: synthesize an empty block up to the next programme.
                val prevEnd = list.lastOrNull { it.end <= time }?.end ?: windowStart
                EpgProgramme("", "", prevEnd, next.start)
            }
            ?: if (list.isEmpty()) visiblePlaceholder(ch)
            else EpgProgramme("", "", list.last().end, windowEnd)
    }

    private fun notifyFocus() {
        val ch = channels.getOrNull(focusRow) ?: return
        val p = programmeAt(ch, focusTime)
        listener?.onFocusChanged(ch, p.takeIf { it.title.isNotBlank() && it.title != "Loading…" && it.title != "No programme information" })
    }

    // ---- Geometry ------------------------------------------------------

    private fun xFor(time: Long): Float = channelColW + (time - windowStart) / 60f * pxPerMin - scrollX
    private fun maxScrollX(): Float = max(0f, (windowEnd - windowStart) / 60f * pxPerMin - (width - channelColW))
    private fun maxScrollY(): Float = max(0f, channels.size * rowH - (height - headerH))

    private fun ensureFocusVisible() {
        val ch = channels.getOrNull(focusRow) ?: return
        val p = programmeAt(ch, focusTime)
        val startX = (max(p.start, windowStart) - windowStart) / 60f * pxPerMin
        val endX = (min(p.end, windowEnd) - windowStart) / 60f * pxPerMin
        val viewW = width - channelColW
        if (startX < scrollX) scrollX = startX
        else if (min(endX, startX + viewW * 0.6f) > scrollX + viewW) scrollX = startX - viewW * 0.25f
        scrollX = scrollX.coerceIn(0f, maxScrollX())

        val top = focusRow * rowH
        val viewH = height - headerH
        if (top < scrollY) scrollY = top
        else if (top + rowH > scrollY + viewH) scrollY = top + rowH - viewH
        scrollY = scrollY.coerceIn(0f, maxScrollY())
    }

    // ---- Drawing -------------------------------------------------------

    override fun onDraw(c: Canvas) {
        // Times are remembered as text: forget them when the time zone setting changes.
        Format.zoneId().let { z -> if (z != fittedZone) { fittedZone = z; fitted.clear() } }
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        val now = System.currentTimeMillis() / 1000
        val firstRow = max(0, (scrollY / rowH).toInt())
        val lastRow = min(channels.size - 1, ((scrollY + height - headerH) / rowH).toInt() + 1)

        // Programme area
        c.save()
        c.clipRect(channelColW, headerH, width.toFloat(), height.toFloat())
        for (row in firstRow..lastRow) {
            val ch = channels[row]
            val top = headerH + row * rowH - scrollY
            val focused = row == focusRow && hasFocus()
            if (focused) c.drawRect(channelColW, top, width.toFloat(), top + rowH, rowFocusPaint)
            val list = programmesFor(ch)
            val blocks = if (list.isEmpty()) listOf(visiblePlaceholder(ch)) else list
            for (p in blocks) {
                if (p.end <= windowStart || p.start >= windowEnd) continue
                val x1 = xFor(max(p.start, windowStart)) + gap / 2
                val x2 = xFor(min(p.end, windowEnd)) - gap / 2
                if (x2 < channelColW || x1 > width) continue
                val rect = drawRect.apply { set(x1, top + gap, x2, top + rowH - gap) }
                val isFocusedCell = focused && focusTime >= p.start && focusTime < p.end
                val paint = when {
                    isFocusedCell -> cellFocusPaint
                    now >= p.start && now < p.end -> cellNowPaint
                    p.end <= now -> cellPastPaint
                    else -> cellPaint
                }
                c.drawRoundRect(rect, corner, corner, paint)
                if (isFocusedCell) c.drawRoundRect(rect, corner, corner, focusStroke)
                // Text is pinned to the visible left edge so long blocks stay readable.
                val textLeft = max(rect.left, channelColW) + 8 * d
                val avail = rect.right - textLeft - 6 * d
                if (avail > 20 * d) {
                    val tp = if (isFocusedCell) titleFocusPaint else titlePaint
                    val sp = if (isFocusedCell) subFocusPaint else subPaint
                    val title = fit(p.title, tp, avail)
                    c.drawText(title, 0, title.length, textLeft, top + rowH / 2 - 2 * d, tp)
                    if (p.title.isNotBlank() && p.end > p.start && p.end - p.start < 24 * 3600) {
                        val sub = fitTimes(p.start, p.end, sp, avail)
                        c.drawText(sub, 0, sub.length, textLeft, top + rowH / 2 + 13 * d, sp)
                    }
                }
            }
        }
        // Now line
        if (now in windowStart..windowEnd) {
            val nx = xFor(now)
            c.drawLine(nx, headerH, nx, height.toFloat(), nowPaint)
        }
        c.restore()

        // Time header with the date on the left and a marker at "now"
        c.drawRect(0f, 0f, width.toFloat(), headerH, headerPaint)
        c.drawText(Format.dayMs(now * 1000), 12 * d, headerH - 10 * d, timePaint)
        c.save()
        c.clipRect(channelColW, 0f, width.toFloat(), headerH)
        var t = windowStart
        while (t <= windowEnd) {
            val x = xFor(t)
            if (x > channelColW - 40 * d && x < width) {
                c.drawLine(x, headerH - 8 * d, x, headerH, linePaint)
                c.drawText(Format.time(t), x + 6 * d, headerH - 10 * d, timePaint)
            }
            t += 1800
        }
        if (now in windowStart..windowEnd) {
            val nx = xFor(now)
            val path = markerPath.apply {
                rewind()
                moveTo(nx - 7 * d, headerH - 9 * d); lineTo(nx + 7 * d, headerH - 9 * d); lineTo(nx, headerH); close()
            }
            c.drawPath(path, markerPaint)
        }
        c.restore()

        // Channel column
        c.drawRect(0f, 0f, channelColW, height.toFloat(), colPaint)
        c.save()
        c.clipRect(0f, headerH, channelColW, height.toFloat())
        for (row in firstRow..lastRow) {
            val ch = channels[row]
            val top = headerH + row * rowH - scrollY
            if (row == focusRow && hasFocus()) c.drawRect(0f, top, channelColW, top + rowH, rowFocusPaint)
            c.drawLine(0f, top + rowH, channelColW, top + rowH, linePaint)
            val narrow = channelColW < 150 * d
            val logoW = (if (narrow) 34 else 44) * d; val logoH = (if (narrow) 24 else 30) * d
            val lx = (if (narrow) 6 else 8) * d; val ly = top + (rowH - logoH) / 2
            val bmp = logoFor(ch)
            if (bmp != null) {
                val scale = min(logoW / bmp.width, logoH / bmp.height)
                val w = bmp.width * scale; val h = bmp.height * scale
                c.drawBitmap(bmp, null, logoRect.apply { set(lx + (logoW - w) / 2, ly + (logoH - h) / 2, lx + (logoW - w) / 2 + w, ly + (logoH - h) / 2 + h) }, null)
            } else {
                placeholder?.setBounds(lx.toInt(), ly.toInt(), (lx + logoW).toInt(), (ly + logoH).toInt())
                placeholder?.draw(c)
            }
            val name = (if (favorites.contains(ch.streamId)) "★ " else "") + (ch.name ?: "")
            val nameAvail = channelColW - lx - logoW - (if (narrow) 10 else 16) * d
            channelPaint.textSize = (if (narrow) 11.5f else 13f) * d
            val nx = lx + logoW + (if (narrow) 5 else 8) * d
            val nameKey = "$name\u0000${nameAvail.toInt()}"
            val lines = names[nameKey] ?: wrapName(name, nameAvail).also { names[nameKey] = it }
            if (lines.second == null) {
                c.drawText(lines.first, 0, lines.first.length, nx, top + rowH / 2 + 5 * d, channelPaint)
            } else {
                // Long names take a second line instead of ending in "…" after a few letters.
                c.drawText(lines.first, 0, lines.first.length, nx, top + rowH / 2 - 3 * d, channelPaint)
                c.drawText(lines.second!!, 0, lines.second!!.length, nx, top + rowH / 2 + 13 * d, channelPaint)
            }
        }
        c.restore()
        c.drawLine(channelColW, 0f, channelColW, height.toFloat(), linePaint)
        c.drawLine(0f, headerH, width.toFloat(), headerH, linePaint)
    }

    /** Splits a channel name over at most two lines (breaking at a space when possible); the second line is ellipsized. */
    private fun wrapName(name: String, avail: Float): Pair<CharSequence, CharSequence?> {
        if (channelPaint.measureText(name) <= avail) return name to null
        val fit = channelPaint.breakText(name, true, avail, null)
        var cut = fit
        val space = name.lastIndexOf(' ', fit - 1)
        if (space > fit / 2) cut = space
        val first = name.substring(0, cut).trimEnd()
        val rest = name.substring(cut).trimStart()
        if (rest.isEmpty()) return first to null
        return first to TextUtils.ellipsize(rest, channelPaint, avail, TextUtils.TruncateAt.END)
    }

    private fun logoFor(ch: Stream): Bitmap? {
        val id = ch.streamId ?: return null
        if (logos.containsKey(id)) return logos[id]
        logos[id] = null
        val url = ch.icon?.takeIf { it.isNotBlank() } ?: return null
        Glide.with(context).asBitmap().load(url).override((88 * d).toInt(), (60 * d).toInt())
            .into(object : CustomTarget<Bitmap>() {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    logos[id] = resource; invalidate()
                }
                override fun onLoadCleared(placeholder: Drawable?) {}
            })
        return null
    }

    // ---- D-pad ---------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val ch = channels.getOrNull(focusRow) ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val p = programmeAt(ch, focusTime)
                if (p.end >= windowEnd) return true
                focusTime = p.end
                moved(); return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val p = programmeAt(ch, focusTime)
                val now = System.currentTimeMillis() / 1000
                if (p.start <= windowStart || p.start <= now && focusTime <= now) return false   // let focus leave to the category list
                focusTime = max(p.start - 1, windowStart)
                moved(); return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (focusRow >= channels.size - 1) return true
                focusRow++; moved(); return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (focusRow == 0) return false   // let focus leave to the top bar
                focusRow--; moved(); return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                event.startTracking(); return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            channels.getOrNull(focusRow)?.let { listener?.onChannelLongClick(it) }
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (!event.isCanceled && (event.flags and KeyEvent.FLAG_LONG_PRESS) == 0) {
                channels.getOrNull(focusRow)?.let { listener?.onChannelClick(it) }
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun moved() {
        ensureFocusVisible()
        invalidate()
        notifyFocus()
    }

    // ---- Touch ---------------------------------------------------------

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollX = (scrollX + dx).coerceIn(0f, maxScrollX())
            scrollY = (scrollY + dy).coerceIn(0f, maxScrollY())
            invalidate(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!focusAt(e.x, e.y)) return false
            requestFocus(); moved()
            channels.getOrNull(focusRow)?.let { listener?.onChannelClick(it) }
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (!focusAt(e.x, e.y)) return
            requestFocus(); moved()
            channels.getOrNull(focusRow)?.let { listener?.onChannelLongClick(it) }
        }
    })

    private fun focusAt(x: Float, y: Float): Boolean {
        if (y < headerH) return false
        val row = ((y - headerH + scrollY) / rowH).toInt()
        if (row !in channels.indices) return false
        focusRow = row
        if (x > channelColW) {
            focusTime = (windowStart + ((x - channelColW + scrollX) / pxPerMin * 60).toLong()).coerceIn(windowStart, windowEnd - 1)
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event) || super.onTouchEvent(event)

    private companion object {
        const val MAX_EPG_ROWS = 400
        const val MAX_LOGOS = 150
    }
}
