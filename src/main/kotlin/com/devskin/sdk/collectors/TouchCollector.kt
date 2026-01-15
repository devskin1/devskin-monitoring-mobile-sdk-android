package com.devskin.sdk.collectors

import android.app.Activity
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.*
import com.devskin.sdk.DevSkin
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

// MARK: - Touch Collector for Heatmap Data
object TouchCollector {
    private var isEnabled = AtomicBoolean(false)
    private var currentScreen: String = ""
    private var decorViewRef: WeakReference<View>? = null
    private var touchListener: View.OnTouchListener? = null

    fun enable() {
        isEnabled.set(true)
    }

    fun disable() {
        isEnabled.set(false)
        detachFromCurrentActivity()
    }

    fun setCurrentScreen(name: String) {
        currentScreen = name
    }

    fun attachToActivity(activity: Activity) {
        if (!isEnabled.get()) return

        val decorView = activity.window.decorView
        decorViewRef = WeakReference(decorView)

        // Use a TouchInterceptor to capture all touches
        touchListener = View.OnTouchListener { view, event ->
            handleTouchEvent(event, view)
            false // Don't consume the event
        }

        decorView.setOnTouchListener(touchListener)
    }

    fun detachFromCurrentActivity() {
        decorViewRef?.get()?.setOnTouchListener(null)
        decorViewRef = null
        touchListener = null
    }

    private fun handleTouchEvent(event: MotionEvent, rootView: View) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val touchedView = findViewAtPosition(rootView, event.rawX.toInt(), event.rawY.toInt())

                DevSkin.trackTouch(
                    type = "tap",
                    x = event.x,
                    y = event.y,
                    screenName = currentScreen,
                    elementId = getViewId(touchedView),
                    elementClass = touchedView?.javaClass?.simpleName
                )
            }
            MotionEvent.ACTION_UP -> {
                // Track tap end if needed
            }
        }
    }

    private fun findViewAtPosition(parent: View, x: Int, y: Int): View? {
        if (parent !is ViewGroup) {
            return if (isPointInsideView(x, y, parent)) parent else null
        }

        for (i in parent.childCount - 1 downTo 0) {
            val child = parent.getChildAt(i)
            val foundView = findViewAtPosition(child, x, y)
            if (foundView != null && foundView.visibility == View.VISIBLE) {
                return foundView
            }
        }

        return if (isPointInsideView(x, y, parent)) parent else null
    }

    private fun isPointInsideView(x: Int, y: Int, view: View): Boolean {
        val location = IntArray(2)
        view.getLocationOnScreen(location)

        val rect = Rect(
            location[0],
            location[1],
            location[0] + view.width,
            location[1] + view.height
        )

        return rect.contains(x, y)
    }

    private fun getViewId(view: View?): String? {
        if (view == null || view.id == View.NO_ID) return null

        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (e: Exception) {
            null
        }
    }
}

// MARK: - Gesture Detector Wrapper
class DevSkinGestureListener(
    private val screenName: String,
    private val originalListener: GestureDetector.OnGestureListener? = null
) : GestureDetector.SimpleOnGestureListener() {

    override fun onDown(e: MotionEvent): Boolean {
        return originalListener?.onDown(e) ?: true
    }

    override fun onShowPress(e: MotionEvent) {
        originalListener?.onShowPress(e)
    }

    override fun onSingleTapUp(e: MotionEvent): Boolean {
        DevSkin.trackTouch(
            type = "single_tap",
            x = e.x,
            y = e.y,
            screenName = screenName
        )
        return originalListener?.onSingleTapUp(e) ?: false
    }

    override fun onScroll(
        e1: MotionEvent?,
        e2: MotionEvent,
        distanceX: Float,
        distanceY: Float
    ): Boolean {
        return originalListener?.onScroll(e1, e2, distanceX, distanceY) ?: false
    }

    override fun onLongPress(e: MotionEvent) {
        DevSkin.trackTouch(
            type = "long_press",
            x = e.x,
            y = e.y,
            screenName = screenName
        )
        originalListener?.onLongPress(e)
    }

    override fun onFling(
        e1: MotionEvent?,
        e2: MotionEvent,
        velocityX: Float,
        velocityY: Float
    ): Boolean {
        val direction = when {
            Math.abs(velocityX) > Math.abs(velocityY) -> {
                if (velocityX > 0) "right" else "left"
            }
            else -> {
                if (velocityY > 0) "down" else "up"
            }
        }

        val velocity = Math.sqrt((velocityX * velocityX + velocityY * velocityY).toDouble()).toFloat()

        DevSkin.trackGesture(
            type = "fling",
            direction = direction,
            velocity = velocity,
            screenName = screenName
        )

        return originalListener?.onFling(e1, e2, velocityX, velocityY) ?: false
    }

    override fun onDoubleTap(e: MotionEvent): Boolean {
        DevSkin.trackTouch(
            type = "double_tap",
            x = e.x,
            y = e.y,
            screenName = screenName
        )
        return super.onDoubleTap(e)
    }
}

// MARK: - Scale Gesture Listener
class DevSkinScaleListener(
    private val screenName: String,
    private val originalListener: ScaleGestureDetector.OnScaleGestureListener? = null
) : ScaleGestureDetector.SimpleOnScaleGestureListener() {

    private var initialSpan: Float = 0f

    override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
        initialSpan = detector.currentSpan
        return originalListener?.onScaleBegin(detector) ?: true
    }

    override fun onScale(detector: ScaleGestureDetector): Boolean {
        return originalListener?.onScale(detector) ?: true
    }

    override fun onScaleEnd(detector: ScaleGestureDetector) {
        val direction = if (detector.currentSpan > initialSpan) "zoom_in" else "zoom_out"

        DevSkin.trackGesture(
            type = "pinch",
            direction = direction,
            velocity = detector.scaleFactor,
            screenName = screenName
        )

        originalListener?.onScaleEnd(detector)
    }
}

// MARK: - Scroll Tracker
class ScrollTracker(private val screenName: String) {
    private var scrollStartY: Int = 0
    private var isScrolling = false
    private val handler = Handler(Looper.getMainLooper())
    private var scrollEndRunnable: Runnable? = null

    fun attachToScrollView(scrollView: android.widget.ScrollView) {
        scrollView.viewTreeObserver.addOnScrollChangedListener {
            if (!isScrolling) {
                isScrolling = true
                scrollStartY = scrollView.scrollY
            }

            // Cancel previous end runnable
            scrollEndRunnable?.let { handler.removeCallbacks(it) }

            // Schedule scroll end detection
            scrollEndRunnable = Runnable {
                isScrolling = false
                val scrollDistance = scrollView.scrollY - scrollStartY
                val direction = if (scrollDistance > 0) "down" else "up"

                DevSkin.trackGesture(
                    type = "scroll",
                    direction = direction,
                    velocity = Math.abs(scrollDistance).toFloat(),
                    screenName = screenName
                )
            }

            handler.postDelayed(scrollEndRunnable!!, 150)
        }
    }

    fun attachToRecyclerView(recyclerView: androidx.recyclerview.widget.RecyclerView) {
        recyclerView.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            private var totalDy = 0

            override fun onScrollStateChanged(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                newState: Int
            ) {
                if (newState == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_IDLE) {
                    val direction = if (totalDy > 0) "down" else "up"

                    DevSkin.trackGesture(
                        type = "scroll",
                        direction = direction,
                        velocity = Math.abs(totalDy).toFloat(),
                        screenName = screenName
                    )

                    totalDy = 0
                }
            }

            override fun onScrolled(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                dx: Int,
                dy: Int
            ) {
                totalDy += dy
            }
        })
    }
}

// MARK: - Activity Extension
fun Activity.enableTouchTracking() {
    TouchCollector.setCurrentScreen(this.javaClass.simpleName)
    TouchCollector.attachToActivity(this)
}

// MARK: - View Extensions
fun View.trackTouchesForHeatmap(screenName: String) {
    this.setOnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                DevSkin.trackTouch(
                    type = "tap",
                    x = event.x,
                    y = event.y,
                    screenName = screenName,
                    elementId = if (v.id != View.NO_ID) {
                        try { v.resources.getResourceEntryName(v.id) } catch (e: Exception) { null }
                    } else null,
                    elementClass = v.javaClass.simpleName
                )
            }
        }
        false
    }
}

// MARK: - Compose Interop
object ComposeGestureTracker {
    fun trackTap(x: Float, y: Float, screenName: String, elementName: String? = null) {
        DevSkin.trackTouch(
            type = "tap",
            x = x,
            y = y,
            screenName = screenName,
            elementId = elementName
        )
    }

    fun trackLongPress(x: Float, y: Float, screenName: String, elementName: String? = null) {
        DevSkin.trackTouch(
            type = "long_press",
            x = x,
            y = y,
            screenName = screenName,
            elementId = elementName
        )
    }

    fun trackSwipe(direction: String, velocity: Float, screenName: String) {
        DevSkin.trackGesture(
            type = "swipe",
            direction = direction,
            velocity = velocity,
            screenName = screenName
        )
    }
}
