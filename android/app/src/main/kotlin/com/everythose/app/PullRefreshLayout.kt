package com.everythose.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Pull down at the top of a list to refresh it (a small stand-in for androidx SwipeRefreshLayout).
 * The content slides down and a thin ring fills in the gap; letting go of a full ring refreshes,
 * and the ring spins until [finish] is called.
 */
class PullRefreshLayout(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {

    var onRefresh: (() -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val trigger = 64 * d
    private val maxPull = 110 * d
    private val ring = 9 * d // radius

    private var refreshing = false
    private var pulling = false
    private var armed = false
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var animator: ValueAnimator? = null

    /** How far the content is pushed down, in pixels. */
    private var offset = 0f
        set(v) {
            field = v
            for (i in 0 until childCount) getChildAt(i).translationY = v
            invalidate()
        }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * d
        strokeCap = Paint.Cap.ROUND
    }
    private val muted = context.getColor(R.color.muted)
    private val strong = context.getColor(R.color.fg)
    private val box = RectF()

    /** Call when the refresh is done: the content slides back up. */
    fun finish() {
        if (!refreshing) return
        refreshing = false
        if (!pulling) slideTo(0f)
    }

    private fun atTop(): Boolean {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.VISIBLE) return !c.canScrollVertically(-1)
        }
        return false
    }

    override fun onInterceptTouchEvent(e: MotionEvent) = track(e)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        track(e)
        return true
    }

    /** Follows the finger. Returns true once it has become a pull, which takes the touch from the list. */
    private fun track(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointer = e.getPointerId(0)
                downX = e.x
                downY = e.y
                pulling = false
            }
            MotionEvent.ACTION_MOVE -> {
                val i = e.findPointerIndex(pointer)
                if (i < 0) return pulling
                val dy = e.getY(i) - downY
                if (!pulling && !refreshing && dy > slop && dy > abs(e.getX(i) - downX) && atTop()) {
                    pulling = true
                    armed = false
                    downY += slop // start from zero instead of jumping
                    animator?.cancel()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (pulling) {
                    offset = ((e.getY(i) - downY) * 0.5f).coerceIn(0f, maxPull)
                    val full = offset >= trigger
                    if (full && !armed) performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    armed = full
                }
            }
            MotionEvent.ACTION_POINTER_UP ->
                if (e.getPointerId(e.actionIndex) == pointer && pulling) release(false)
            MotionEvent.ACTION_UP -> if (pulling) release(armed)
            MotionEvent.ACTION_CANCEL -> if (pulling) release(false)
        }
        return pulling
    }

    private fun release(refresh: Boolean) {
        pulling = false
        armed = false
        pointer = MotionEvent.INVALID_POINTER_ID
        if (!refresh) return slideTo(0f)
        refreshing = true
        slideTo(trigger)
        onRefresh?.invoke() ?: finish()
    }

    private fun slideTo(target: Float) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(offset, target).apply {
            duration = 200
            addUpdateListener { offset = it.animatedValue as Float }
            start()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (offset <= ring) return
        val cx = width / 2f
        val cy = offset / 2
        box.set(cx - ring, cy - ring, cx + ring, cy + ring)
        val shown = (offset / trigger).coerceAtMost(1f)
        if (refreshing) {
            stroke.color = strong
            canvas.drawArc(box, (SystemClock.uptimeMillis() % 900) * 0.4f, 270f, false, stroke)
            postInvalidateOnAnimation()
        } else {
            stroke.color = if (armed) strong else muted
            stroke.alpha = (shown * 255).toInt()
            canvas.drawArc(box, -90f, 360f * shown, false, stroke)
        }
    }
}
