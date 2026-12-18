package com.ali.companion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Draws the character and all of its procedural animation:
 *  - breathing (slight vertical stretch) and a slow sway
 *  - mesh warp: the body/hair flows gently while head and feet stay planted
 *  - hop / squash / wiggle reactions, head tilt
 *  - cross-fade between expressions / outfits
 *  - floating emoji effects
 * The view is transparent; the character is anchored to the bottom-centre.
 */
class MascotView(context: Context) : View(context) {

    interface Listener {
        fun onDown()
        fun onDragTo(dx: Float, dy: Float)
        fun onRelease()
        fun onTap()
        fun onLongPress()
    }

    var listener: Listener? = null

    var running = true
        set(v) {
            field = v
            if (v) invalidate()
        }
    var lowPower = false
    var opacity = 1f
    var swayAmount = 0.014f

    /** mirror the picture (walking to the left) */
    var flip = false

    /** small body pulse while a voice is playing */
    var talking = false

    /** vertical bounce while walking, in px (0 = none) */
    var bobPx = 0f

    private val density = resources.displayMetrics.density
    val headroom = (30 * density).toInt()

    private var bmp: Bitmap? = null
    private var prev: Bitmap? = null
    private var fadeStart = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 20 * density
        textAlign = Paint.Align.CENTER
    }

    // mesh used for the flowing warp
    private val cols = 6
    private val rows = 14
    private val verts = FloatArray((cols + 1) * (rows + 1) * 2)

    // reactions
    private var hopStart = -10000L
    private var squashStart = -10000L
    private var wiggleStart = -10000L
    private var tiltTarget = 0f
    private var tiltCur = 0f

    private class Particle(
        val s: String, val x: Float, val y: Float,
        val vx: Float, val vy: Float, val born: Long, val life: Long
    )

    private val particles = ArrayList<Particle>()

    // touch
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = Handler(Looper.getMainLooper())
    private var downX = 0f
    /** where the last touch started on the character: 0 = top of the head, 1 = feet */
    var tapFrac = 0.5f
    private var downY = 0f
    private var moved = false
    private var longFired = false
    private val longRunnable = Runnable {
        longFired = true
        listener?.onLongPress()
    }

    fun setImage(b: Bitmap?, animate: Boolean) {
        if (b === bmp) return
        prev = if (animate) bmp else null
        bmp = b
        fadeStart = SystemClock.uptimeMillis()
        invalidate()
    }

    fun hop() { hopStart = SystemClock.uptimeMillis() }
    fun squash() { squashStart = SystemClock.uptimeMillis() }
    fun wiggle() { wiggleStart = SystemClock.uptimeMillis() }
    fun setTilt(deg: Float) { tiltTarget = deg }

    fun fx(emoji: String?) {
        if (emoji == null || width == 0) return
        val now = SystemClock.uptimeMillis()
        val w = width.toFloat()
        for (i in 0 until 3) {
            particles.add(
                Particle(
                    emoji,
                    w * (0.3f + 0.4f * Math.random().toFloat()),
                    headroom + (bmp?.height ?: 0) * 0.06f,
                    ((Math.random() - 0.5) * 18 * density).toFloat(),
                    (-(24 + Math.random() * 14) * density).toFloat(),
                    now + i * 130L,
                    1400L
                )
            )
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running) invalidate()
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(longRunnable)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val b = bmp
        if (b != null) {
            val t = now / 1000.0
            val w = width.toFloat()
            val h = height.toFloat()

            val breathe = sin(t * 2 * PI / 3.4).toFloat()
            var sy = 1f + 0.012f * breathe + (if (talking) 0.012f * sin(t * 13.0).toFloat() else 0f)
            var sx = 1f - 0.005f * breathe
            tiltCur += (tiltTarget - tiltCur) * 0.08f
            var rot = 1.1f * sin(t * 2 * PI / 5.3).toFloat() + tiltCur
            var dy = 0f

            val ht = (now - hopStart) / 480f
            if (ht in 0f..1f) dy -= 14 * density * sin(PI * ht).toFloat()
            val st = (now - squashStart) / 320f
            if (st in 0f..1f) {
                val k = sin(PI * st).toFloat()
                sy -= 0.07f * k
                sx += 0.05f * k
            }
            val wt = (now - wiggleStart) / 700f
            if (wt in 0f..1f) rot += 5f * sin(wt * 30).toFloat() * (1f - wt)

            if (bobPx > 0f) dy -= bobPx * abs(sin(t * 2 * PI * 2.2)).toFloat()

            canvas.save()
            canvas.translate(0f, dy)
            if (flip) canvas.scale(-1f, 1f, w / 2f, h / 2f)
            canvas.scale(sx, sy, w / 2f, h)
            canvas.rotate(rot, w / 2f, h)

            val f = ((now - fadeStart) / 220f).coerceIn(0f, 1f)
            val p = prev
            if (p != null) {
                if (f < 1f) {
                    paint.alpha = (255 * opacity).toInt()
                    drawMesh(canvas, p, (w - p.width) / 2f, h - p.height, t)
                } else {
                    prev = null
                }
            }
            paint.alpha = (255 * opacity * (if (prev != null) f else 1f)).toInt()
            drawMesh(canvas, b, (w - b.width) / 2f, h - b.height, t)
            canvas.restore()
        }
        drawParticles(canvas, now)

        if (running) {
            if (lowPower) postInvalidateDelayed(40) else postInvalidateOnAnimation()
        }
    }

    /** Draws the bitmap as a grid. Rows in the middle shift sideways; top and bottom stay fixed. */
    private fun drawMesh(c: Canvas, b: Bitmap, left: Float, top: Float, t: Double) {
        val bw = b.width.toFloat()
        val bh = b.height.toFloat()
        val amp = bw * swayAmount
        var i = 0
        for (r in 0..rows) {
            val yn = r.toFloat() / rows
            val weight = sin(PI * yn).toFloat()
            val off = amp * weight * sin(t * 1.7 + yn * 2.4).toFloat()
            for (cc in 0..cols) {
                verts[i++] = left + bw * cc / cols + off
                verts[i++] = top + bh * yn
            }
        }
        c.drawBitmapMesh(b, cols, rows, verts, 0, null, 0, paint)
    }

    private fun drawParticles(canvas: Canvas, now: Long) {
        var i = particles.size - 1
        while (i >= 0) {
            val p = particles[i]
            val age = now - p.born
            if (age > p.life) {
                particles.removeAt(i)
            } else if (age >= 0) {
                val frac = age.toFloat() / p.life
                val x = p.x + p.vx * age / 1000f
                val y = p.y + p.vy * age / 1000f
                fxPaint.alpha = (255 * (1f - frac)).toInt()
                canvas.drawText(p.s, x, y, fxPaint)
            }
            i--
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val b = bmp ?: return false
                val l = (width - b.width) / 2f
                val tp = (height - b.height).toFloat()
                if (e.x < l || e.x > l + b.width || e.y < tp || e.y > height.toFloat()) return false
                tapFrac = ((e.y - tp) / b.height.toFloat()).coerceIn(0f, 1f)
                downX = e.rawX
                downY = e.rawY
                moved = false
                longFired = false
                listener?.onDown()
                handler.postDelayed(longRunnable, 550)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (!moved && hypot(dx, dy) > slop) {
                    moved = true
                    handler.removeCallbacks(longRunnable)
                }
                if (moved) listener?.onDragTo(dx, dy)
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longRunnable)
                if (moved) listener?.onRelease() else if (!longFired) listener?.onTap()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longRunnable)
                if (moved) listener?.onRelease()
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}
