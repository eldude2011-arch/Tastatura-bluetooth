package ro.tastatura.bt

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Un deget = mișcă cursorul, atingere scurtă = click stânga,
 * două degete = scroll, atingere scurtă cu două degete = click dreapta.
 */
class TouchpadView(context: Context, private val hid: HidManager) : View(context) {

    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L
    private var moved = 0f
    private var scrollAcc = 0f
    private var maxPointers = 1
    private val sensitivity = 1.6f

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
                lastX = e.x; lastY = e.y
                downTime = e.eventTime
                moved = 0f; scrollAcc = 0f; maxPointers = 1
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                maxPointers = maxOf(maxPointers, e.pointerCount)
                lastX = e.getX(0); lastY = e.getY(0)
            }
            MotionEvent.ACTION_MOVE -> {
                val x = e.getX(0)
                val y = e.getY(0)
                val dx = x - lastX
                val dy = y - lastY
                lastX = x; lastY = y
                moved += abs(dx) + abs(dy)
                if (e.pointerCount >= 2) {
                    scrollAcc += dy
                    val steps = (scrollAcc / 30f).toInt()
                    if (steps != 0) {
                        hid.mouse(0, 0, 0, steps)
                        scrollAcc -= steps * 30f
                    }
                } else {
                    val mx = (dx * sensitivity).roundToInt()
                    val my = (dy * sensitivity).roundToInt()
                    if (mx != 0 || my != 0) hid.mouse(0, mx, my, 0)
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(remaining); lastY = e.getY(remaining)
            }
            MotionEvent.ACTION_UP -> {
                if (e.eventTime - downTime < 250 && moved < 30f) {
                    hid.click(if (maxPointers >= 2) 2 else 1)
                }
            }
        }
        return true
    }
}
