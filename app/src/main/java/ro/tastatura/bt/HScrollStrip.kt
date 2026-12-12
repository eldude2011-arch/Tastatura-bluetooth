package ro.tastatura.bt

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Thin strip under the touchpad, just above the click buttons: slide left/right on it
 * for horizontal scroll (rows of films on Netflix/Disney, wide pages, timelines).
 *
 * Kept as a separate piece on purpose: to remove it, delete this file, the line that adds it
 * in MainActivity and hScroll() from Output / HidManager / WifiClient.
 *
 * A short tap does nothing; it only scrolls once the finger has clearly moved sideways.
 */
class HScrollStrip(context: Context, private val output: () -> Output) : View(context) {

    private val density = resources.displayMetrics.density
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var active = false
    private var acc = 0f

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4A4A4A.toInt()
        strokeWidth = maxOf(1f, density)
    }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6E6E6E.toInt()
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
    }

    init {
        // a bit darker than the touchpad, so you can tell where it is without it standing out
        setBackgroundColor(0xFF222222.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // fine vertical lines along the strip
        val gap = 14f * density
        val top = height * 0.3f
        val bottom = height * 0.7f
        var x = gap
        while (x < width) {
            if (abs(x - width / 2f) > 40f * density) canvas.drawLine(x, top, x, bottom, tick)
            x += gap
        }
        val baseline = height / 2f - (hint.descent() + hint.ascent()) / 2f
        canvas.drawText("◂  scroll  ▸", width / 2f, baseline, hint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x
                active = false
                acc = 0f
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!active) {
                    val dx = abs(e.x - downX)
                    val dy = abs(e.y - downY)
                    // starts only after a clear sideways move (not a tap, not a vertical slip)
                    if (dx > START_DP * density && dx > dy * 1.5f) {
                        active = true
                        lastX = e.x
                    }
                    return true
                }
                acc += (e.x - lastX) / density
                lastX = e.x
                val steps = (acc / STEP_DP).toInt()
                if (steps != 0) {
                    output().hScroll(steps)
                    acc -= steps * STEP_DP
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> active = false
        }
        return true
    }

    companion object {
        /** How far the finger must move sideways before scrolling starts. */
        private const val START_DP = 10f
        /** Finger distance for one scroll step. */
        private const val STEP_DP = 12f
    }
}
