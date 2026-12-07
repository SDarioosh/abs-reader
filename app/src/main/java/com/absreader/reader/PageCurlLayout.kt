package com.absreader.reader

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Shader
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.core.graphics.withSave
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Hosts the navigator and draws a page-curl when the page turns, like a paper book.
 *
 * The navigator itself turns instantly; this view snapshots the page before the turn and draws
 * the old page folding away over the new one (or the previous page folding back over the old one).
 * Horizontal swipes are taken over from the navigator so the curl follows the finger. When
 * [Host.instantSwipeEnabled] (e-ink), a swipe is taken over too, but turns the page at once with no
 * movement on screen, as e-ink screens need.
 */
class PageCurlLayout(context: Context) : FrameLayout(context) {

    interface Host {
        /** Whether turns should curl right now (setting on, paginated, no controls or selection showing). */
        fun curlEnabled(): Boolean

        /** Whether swipes should turn the page instantly, without the navigator's sliding pages. */
        fun instantSwipeEnabled(): Boolean

        /** Whether the next page lies to the left, as in right-to-left books. */
        fun rightToLeft(): Boolean

        /** Turns the page without animation. Returns false if the navigator can't turn. */
        fun turn(forward: Boolean): Boolean

        /** Suspends until the turn shows on screen. Returns false if the page didn't move (start or end of the book). */
        suspend fun awaitTurn(): Boolean
    }

    var host: Host? = null
    lateinit var scope: CoroutineScope

    /** Color of the back of the page. */
    var paperColor: Int = 0xFFFFFFFF.toInt()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity * 4f
    private val longPress = ViewConfiguration.getLongPressTimeout()
    private val density = resources.displayMetrics.density

    // Turn state. `top` is the page that folds; `under` is drawn beneath it (null: the live navigator).
    private var turning = false
    private var forward = true
    private var ready = false
    private var top: Bitmap? = null
    private var under: Bitmap? = null
    private var spare: Bitmap? = null
    private val corner = PointF()
    private val point = PointF()
    private var animator: ValueAnimator? = null
    private var turnJob: Job? = null

    // Gesture state.
    private var tracking = false
    private var instantSwipe = false
    private var swallowing = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var velocity: VelocityTracker? = null
    private var dragStartPoint = PointF()

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgeShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val pageRect = Path()
    private val halfPlane = Path()
    private val kept = Path()
    private val folded = Path()
    private val flap = Path()
    private val reflect = Matrix()

    init {
        setWillNotDraw(false)
    }

    /** Turns the page with a curl, as for a tap or a key press. Turns instantly if curls are off. */
    fun turnAnimated(forward: Boolean) {
        val host = host ?: return
        if (!host.curlEnabled() || width == 0) {
            host.turn(forward)
            return
        }
        if (turning) {
            // A quick second tap: finish the current turn at once, then start the next.
            if (!ready) return
            animator?.end()
            if (turning) return
        }
        beginTurn(forward, cornerAtBottom = true) { animateTo(restingPoint(complete = true), TAP_DURATION, lift = true) { finishTurn(complete = true) } }
    }

    // region Gestures

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) swallowing = false
        if (swallowing) {
            // The rest of a swipe that already turned the page instantly.
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowing = false
            return true
        }
        if (dragging) {
            onDrag(ev)
            return true
        }
        if (turning && ev.actionMasked == MotionEvent.ACTION_DOWN) {
            // Touching mid-turn finishes the turn.
            if (ready) animator?.end()
        }
        if (track(ev)) {
            // Take the gesture away from the navigator.
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Watches for a horizontal swipe; returns true once one starts and the curl takes over. */
    private fun track(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                instantSwipe = !turning && host?.instantSwipeEnabled() == true
                tracking = instantSwipe || (!turning && host?.curlEnabled() == true)
                downX = ev.x
                downY = ev.y
                downTime = SystemClock.uptimeMillis()
                velocity?.recycle()
                velocity = VelocityTracker.obtain().also { it.addMovement(ev) }
            }
            MotionEvent.ACTION_POINTER_DOWN -> tracking = false
            MotionEvent.ACTION_MOVE -> if (tracking) {
                velocity?.addMovement(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                when {
                    // A long press starts a text selection; leave it to the navigator.
                    SystemClock.uptimeMillis() - downTime > longPress -> tracking = false
                    abs(dy) > touchSlop && abs(dy) > abs(dx) -> tracking = false
                    abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.2f -> {
                        tracking = false
                        val rtl = host?.rightToLeft() == true
                        val goForward = (dx < 0) != rtl
                        if (instantSwipe) {
                            host?.turn(goForward)
                            swallowing = true
                            return true
                        }
                        dragging = true
                        dragStartPoint.set(ev.x, ev.y)
                        beginTurn(goForward, cornerAtBottom = downY > height / 2f) { }
                        if (!turning) dragging = false
                        return dragging
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tracking = false
        }
        return false
    }

    private fun onDrag(ev: MotionEvent) {
        velocity?.addMovement(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                setPointFromFinger(ev.x, ev.y)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                val vt = velocity
                vt?.computeCurrentVelocity(1000)
                val vx = vt?.xVelocity ?: 0f
                // Toward the spine completes the turn.
                val towardSpine = if (cornerOnRight()) -vx else vx
                val complete = when {
                    ev.actionMasked == MotionEvent.ACTION_CANCEL -> false
                    abs(vx) > minFling -> (towardSpine > 0) == forward
                    else -> {
                        // How far the corner has travelled from where it lies flat.
                        val travelled = abs(point.x - corner.x) / (2f * width)
                        if (forward) travelled > 0.2f else travelled < 0.8f
                    }
                }
                val onFinish = { finishTurn(complete) }
                if (ready) settle(complete, onFinish) else pendingRelease = complete
            }
        }
    }

    /** The finger let go before the backward page was ready: settle once it is. */
    private var pendingRelease: Boolean? = null

    private fun settle(complete: Boolean, onFinish: () -> Unit) {
        val target = restingPoint(complete)
        val distance = hypot(target.x - point.x, target.y - point.y) / (2f * width)
        animateTo(target, (SETTLE_DURATION * distance.coerceIn(0.35f, 1f)).toLong(), lift = false) { onFinish() }
    }

    /** Places the folding corner for a finger at (x, y): it moves twice as fast as the finger. */
    private fun setPointFromFinger(x: Float, y: Float) {
        val dx = (x - dragStartPoint.x) * 2f
        // The corner lifts toward the middle of the page, never away from it.
        val dy = ((y - dragStartPoint.y) * 0.6f).let { if (corner.y > 0f) it.coerceAtMost(0f) else it.coerceAtLeast(0f) }
        val start = restingPoint(complete = false)
        point.set(start.x + dx, start.y + dy)
    }

    // endregion

    // region Turning

    private fun cornerOnRight() = host?.rightToLeft() != true

    /** Where the corner rests: flat on the page (P = C), or turned over past the spine. */
    private fun restingPoint(complete: Boolean): PointF {
        val flat = (complete != forward) // forward: starts flat, ends turned; backward: the reverse
        return if (flat) PointF(corner.x, corner.y)
        else PointF(if (cornerOnRight()) -width.toFloat() else 2f * width, corner.y)
    }

    private fun beginTurn(goForward: Boolean, cornerAtBottom: Boolean, then: () -> Unit) {
        val host = host ?: return
        val old = snapshot() ?: run { host.turn(goForward); return }
        forward = goForward
        corner.set(if (cornerOnRight()) width.toFloat() else 0f, if (cornerAtBottom) height.toFloat() else 0f)
        // Until the new page is ready, show the old one flat.
        if (forward) {
            top = old
            under = null
            point.set(corner.x, corner.y)
        } else {
            under = old
            top = null
            point.set(restingPoint(complete = false))
        }
        turning = true
        ready = false
        pendingRelease = null
        invalidate()
        if (!host.turn(goForward)) {
            abortTurn()
            return
        }
        turnJob = scope.launch {
            val moved = host.awaitTurn()
            if (!moved) {
                // Nowhere to go: put things back as they were.
                dragging = false
                abortTurn()
                return@launch
            }
            if (!forward) {
                top = snapshot() ?: run { abortTurn(); return@launch }
            }
            ready = true
            if (dragging) {
                invalidate()
            } else {
                val release = pendingRelease
                if (release != null) settle(release) { finishTurn(release) } else then()
            }
        }
    }

    private fun animateTo(target: PointF, duration: Long, lift: Boolean, onEnd: () -> Unit) {
        animator?.cancel()
        val from = PointF(point.x, point.y)
        val liftBy = if (lift) height * 0.12f * (if (corner.y > 0) -1 else 1) else 0f
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = if (lift) AccelerateDecelerateInterpolator() else DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                point.set(
                    from.x + (target.x - from.x) * t,
                    from.y + (target.y - from.y) * t + liftBy * sin(PI * t).toFloat(),
                )
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) animator = null
                    if (!cancelled) onEnd()
                }
            })
            start()
        }
    }

    /** Ends a turn; if it didn't complete, turns the navigator back first, under cover of the old page. */
    private fun finishTurn(complete: Boolean) {
        val host = host
        if (complete || host == null) {
            clearTurn()
            return
        }
        val wasForward = forward
        // The old page is showing flat: keep it on screen while the navigator goes back.
        val old = if (forward) top else under
        top = old
        under = null
        forward = true
        point.set(corner.x, corner.y)
        ready = false
        invalidate()
        host.turn(!wasForward)
        turnJob = scope.launch {
            host.awaitTurn()
            clearTurn()
        }
    }

    private fun abortTurn() {
        // The navigator didn't move (or can't be snapshotted): the live page is the old page.
        clearTurn()
    }

    private fun clearTurn() {
        turning = false
        ready = false
        dragging = false
        // Keep one bitmap for the next turn; drop the rest.
        spare = top ?: under
        top = null
        under = null
        invalidate()
    }

    // endregion

    // region Drawing

    private var capturing = false

    private fun snapshot(): Bitmap? = runCatching {
        if (width == 0 || height == 0) return null
        val reuse = spare?.takeIf { it.width == width && it.height == height && it !== top && it !== under }
        spare = null
        val bitmap = reuse ?: Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        val canvas = Canvas(bitmap)
        canvas.drawColor(paperColor)
        capturing = true
        try {
            draw(canvas)
        } finally {
            capturing = false
        }
        bitmap
    }.getOrNull()

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!turning || capturing) return
        if (!ready) {
            // Until the new page is on screen, the old one stays put.
            (if (forward) top else under)?.let { canvas.drawBitmap(it, 0f, 0f, bitmapPaint) }
            return
        }
        under?.let { canvas.drawBitmap(it, 0f, 0f, bitmapPaint) }
        val page = top ?: return
        drawCurl(canvas, page)
    }

    private fun drawCurl(canvas: Canvas, page: Bitmap) {
        val w = width.toFloat()
        val h = height.toFloat()
        // Keep the page attached at the spine: the corner can't be further from it than the page is wide.
        val spineX = if (cornerOnRight()) 0f else w
        val sx = point.x - spineX
        val sy = point.y - corner.y
        val reach = hypot(sx, sy)
        if (reach > w) point.set(spineX + sx * w / reach, corner.y + sy * w / reach)

        val vx = point.x - corner.x
        val vy = point.y - corner.y
        val len = hypot(vx, vy)
        if (len < 0.5f) {
            canvas.drawBitmap(page, 0f, 0f, bitmapPaint)
            return
        }
        // The fold is the perpendicular bisector of corner→point; the corner's side folds over.
        val nx = vx / len
        val ny = vy / len
        val mx = (corner.x + point.x) / 2f
        val my = (corner.y + point.y) / 2f
        val dx = -ny
        val dy = nx
        val big = 4f * (w + h)

        pageRect.rewind()
        pageRect.addRect(0f, 0f, w, h, Path.Direction.CW)
        halfPlane(mx, my, dx, dy, nx, ny, big)
        kept.rewind()
        kept.op(pageRect, halfPlane, Path.Op.INTERSECT)
        halfPlane(mx, my, dx, dy, -nx, -ny, big)
        folded.rewind()
        folded.op(pageRect, halfPlane, Path.Op.INTERSECT)

        // Reflection across the fold line.
        val a = dx * dx - dy * dy
        val b = 2f * dx * dy
        reflect.setValues(floatArrayOf(a, b, mx - (a * mx + b * my), b, -a, my - (b * mx - a * my), 0f, 0f, 1f))
        flap.rewind()
        folded.transform(reflect, flap)

        // 1. The rest of the turning page.
        canvas.withSave {
            clipPath(kept)
            drawBitmap(page, 0f, 0f, bitmapPaint)
        }

        // 2. Shadow the curl casts on the page beneath, along the fold.
        val shadowWidth = (len / 3f).coerceIn(4f * density, w / 5f)
        shadePaint.shader = LinearGradient(
            mx, my, mx - nx * shadowWidth, my - ny * shadowWidth,
            0x55000000, 0x00000000, Shader.TileMode.CLAMP,
        )
        canvas.withSave {
            clipPath(folded)
            drawRect(0f, 0f, w, h, shadePaint)
        }

        // 3. The flap: the back of the page, with the print faintly showing through.
        edgeShadowPaint.color = paperColor
        edgeShadowPaint.setShadowLayer(6f * density, 0f, 0f, 0x40000000)
        canvas.drawPath(flap, edgeShadowPaint)
        canvas.withSave {
            clipPath(flap)
            concat(reflect)
            drawBitmap(page, 0f, 0f, bitmapPaint)
        }
        paperPaint.color = paperColor
        paperPaint.alpha = 0xE0
        canvas.drawPath(flap, paperPaint)
        // Curvature: darker at the fold, lighter toward the flap's edge.
        val shadeWidth = (len / 2f).coerceAtLeast(1f)
        shadePaint.shader = LinearGradient(
            mx, my, mx + nx * shadeWidth, my + ny * shadeWidth,
            intArrayOf(0x30000000, 0x08000000, 0x18FFFFFF),
            floatArrayOf(0f, 0.4f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawPath(flap, shadePaint)
    }

    /** The half-plane on the side of the line through (mx, my) along (dx, dy) that (nx, ny) points to. */
    private fun halfPlane(mx: Float, my: Float, dx: Float, dy: Float, nx: Float, ny: Float, big: Float) {
        halfPlane.rewind()
        halfPlane.moveTo(mx + dx * big, my + dy * big)
        halfPlane.lineTo(mx - dx * big, my - dy * big)
        halfPlane.lineTo(mx - dx * big + nx * big, my - dy * big + ny * big)
        halfPlane.lineTo(mx + dx * big + nx * big, my + dy * big + ny * big)
        halfPlane.close()
    }

    // endregion

    override fun onDetachedFromWindow() {
        animator?.cancel()
        turnJob?.cancel()
        clearTurn()
        spare = null
        velocity?.recycle()
        velocity = null
        super.onDetachedFromWindow()
    }

    private companion object {
        const val TAP_DURATION = 450L
        const val SETTLE_DURATION = 380L
    }
}
