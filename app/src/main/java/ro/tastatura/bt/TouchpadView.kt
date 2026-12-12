package ro.tastatura.bt

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Un deget = mișcă cursorul, atingere scurtă = click stânga,
 * două degete = scroll, atingere scurtă cu două degete = click dreapta,
 * atinge o dată, apoi atinge din nou imediat și ține degetul jos = drag (ține click stânga apăsat).
 *
 * Pentru o mișcare fluidă:
 *  - se folosesc toate punctele intermediare raportate de ecran (istoric),
 *  - fracțiunile de pixel se păstrează (nu se pierd mișcările mici),
 *  - accelerație: mișcare lentă = precizie, mișcare rapidă = distanță mare,
 *  - distanțele se calculează în dp, deci merge la fel pe orice ecran.
 */
class TouchpadView(context: Context, private val output: () -> Output) : View(context) {

    /** Bluetooth or Wi-Fi, whichever mode is active right now. */
    private val hid: Output
        get() = output()

    /** 0.5 … 3.0, setat din bara de sensibilitate */
    var sensitivity = 1.0f

    private val density = resources.displayMetrics.density

    private var lastX = 0f
    private var lastY = 0f
    private var lastT = 0L
    private var downTime = 0L
    private var moved = 0f
    private var maxPointers = 1

    private var remX = 0f
    private var remY = 0f
    private var scrollAcc = 0f

    // pentru atingere dublă + tragere
    private var lastTapUp = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var dragging = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8A8A8A.toInt()
        textSize = 42f
        textAlign = Paint.Align.CENTER
    }

    init {
        setBackgroundColor(0xFF2A2A2A.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawText("Touchpad", width / 2f, height / 2f, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                resetAnchor(e.x, e.y, e.eventTime)
                downTime = e.eventTime
                moved = 0f; maxPointers = 1
                remX = 0f; remY = 0f; scrollAcc = 0f
                val nearLastTap = hypot(e.x - lastTapX, e.y - lastTapY) < 60f * density
                if (e.eventTime - lastTapUp < 300 && nearLastTap) {
                    dragging = true
                    hid.setButton(1, true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, e.pointerCount)
                resetAnchor(e.getX(0), e.getY(0), e.eventTime)
                scrollAcc = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                val twoFingers = e.pointerCount >= 2
                // punctele intermediare dintre două evenimente
                for (h in 0 until e.historySize) {
                    step(e.getHistoricalX(0, h), e.getHistoricalY(0, h), e.getHistoricalEventTime(h), twoFingers)
                }
                step(e.getX(0), e.getY(0), e.eventTime, twoFingers)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (e.actionIndex == 0) 1 else 0
                resetAnchor(e.getX(remaining), e.getY(remaining), e.eventTime)
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    // eliberăm butonul; dacă nu s-a mișcat, iese un dublu-click
                    hid.setButton(1, false)
                    dragging = false
                    lastTapUp = 0L
                } else if (e.eventTime - downTime < 250 && moved < 12f * density) {
                    hid.click(if (maxPointers >= 2) 2 else 1)
                    if (maxPointers == 1) {
                        lastTapUp = e.eventTime; lastTapX = e.x; lastTapY = e.y
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) { hid.setButton(1, false); dragging = false }
            }
        }
        return true
    }

    private fun resetAnchor(x: Float, y: Float, t: Long) {
        lastX = x; lastY = y; lastT = t
    }

    private fun step(x: Float, y: Float, t: Long, twoFingers: Boolean) {
        val dx = (x - lastX) / density   // în dp
        val dy = (y - lastY) / density
        val dt = (t - lastT).coerceAtLeast(1L)
        lastX = x; lastY = y; lastT = t
        moved += (abs(dx) + abs(dy)) * density

        if (twoFingers) {
            // scroll natural: degetele în sus => pagina coboară
            scrollAcc += dy
            val stepDp = 14f
            val steps = (scrollAcc / stepDp).toInt()
            if (steps != 0) {
                hid.move(0, 0, steps)
                scrollAcc -= steps * stepDp
            }
            return
        }

        // accelerație: viteza în dp/ms
        val speed = hypot(dx, dy) / dt
        val gain = sensitivity * (0.8f + 1.6f * min(speed, 1.5f))

        val fx = dx * gain + remX
        val fy = dy * gain + remY
        val ix = fx.toInt()
        val iy = fy.toInt()
        remX = fx - ix          // păstrăm fracțiunea pentru data viitoare
        remY = fy - iy
        if (ix != 0 || iy != 0) hid.move(ix, iy, 0)
    }
}
