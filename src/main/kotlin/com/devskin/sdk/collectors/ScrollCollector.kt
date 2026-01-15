package com.devskin.sdk.collectors

import android.view.View
import android.widget.ScrollView
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.devskin.sdk.transport.MobileTransport
import com.devskin.sdk.transport.ScrollData
import java.util.*
import java.util.concurrent.ConcurrentHashMap

// MARK: - Scroll Collector for Scroll Depth Tracking
object ScrollCollector {
    private var isEnabled = false
    private var currentScreen: String = ""
    private val maxScrollDepth = ConcurrentHashMap<String, Int>()
    private var scrollStartY: Float = 0f

    fun enable() {
        isEnabled = true
    }

    fun disable() {
        isEnabled = false
    }

    fun setCurrentScreen(name: String) {
        currentScreen = name
        // Reset max scroll depth for new screen
        maxScrollDepth[name] = 0
    }

    // MARK: - Track ScrollView
    fun trackScroll(
        scrollY: Int,
        contentHeight: Int,
        viewportHeight: Int
    ) {
        if (!isEnabled || currentScreen.isEmpty()) return

        // Calculate scroll depth percentage
        val maxScrollY = contentHeight - viewportHeight
        if (maxScrollY <= 0) return

        val scrollDepth = minOf(100, (scrollY.toFloat() / maxScrollY * 100).toInt())

        // Only record if scrolled further
        val previousMax = maxScrollDepth[currentScreen] ?: 0
        if (scrollDepth <= previousMax) {
            scrollStartY = scrollY.toFloat()
            return
        }

        maxScrollDepth[currentScreen] = scrollDepth

        val direction = if (scrollY > scrollStartY) "down" else "up"

        val scrollData = ScrollData(
            screenName = currentScreen,
            scrollDepth = scrollDepth,
            maxScrollDepth = scrollDepth,
            contentHeight = contentHeight.toFloat(),
            viewportHeight = viewportHeight.toFloat(),
            direction = direction,
            timestamp = Date()
        )

        MobileTransport.sendScrollData(scrollData)
        scrollStartY = scrollY.toFloat()
    }

    // MARK: - Get Max Scroll Depth for Screen
    fun getMaxScrollDepth(screenName: String): Int {
        return maxScrollDepth[screenName] ?: 0
    }

    // MARK: - Reset
    fun reset() {
        maxScrollDepth.clear()
    }
}

// MARK: - ScrollView Extension
fun ScrollView.trackScrollDepth(screenName: String? = null) {
    screenName?.let { ScrollCollector.setCurrentScreen(it) }

    viewTreeObserver.addOnScrollChangedListener {
        val scrollY = scrollY
        val contentHeight = getChildAt(0)?.height ?: 0
        val viewportHeight = height

        ScrollCollector.trackScroll(scrollY, contentHeight, viewportHeight)
    }
}

// MARK: - NestedScrollView Extension
fun NestedScrollView.trackScrollDepth(screenName: String? = null) {
    screenName?.let { ScrollCollector.setCurrentScreen(it) }

    setOnScrollChangeListener { _, _, scrollY, _, _ ->
        val contentHeight = getChildAt(0)?.height ?: 0
        val viewportHeight = height

        ScrollCollector.trackScroll(scrollY, contentHeight, viewportHeight)
    }
}

// MARK: - RecyclerView Scroll Listener
class ScrollDepthScrollListener(
    private val screenName: String? = null
) : RecyclerView.OnScrollListener() {

    init {
        screenName?.let { ScrollCollector.setCurrentScreen(it) }
    }

    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
        super.onScrolled(recyclerView, dx, dy)

        val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return

        val totalItemCount = layoutManager.itemCount
        val lastVisiblePosition = layoutManager.findLastVisibleItemPosition()

        if (totalItemCount > 0) {
            val scrollDepth = ((lastVisiblePosition + 1).toFloat() / totalItemCount * 100).toInt()
            val currentMax = ScrollCollector.getMaxScrollDepth(screenName ?: "")

            if (scrollDepth > currentMax) {
                // Calculate approximate pixel values
                val itemHeight = recyclerView.height / (layoutManager.findLastVisibleItemPosition() - layoutManager.findFirstVisibleItemPosition() + 1)
                val contentHeight = itemHeight * totalItemCount
                val viewportHeight = recyclerView.height

                ScrollCollector.trackScroll(
                    scrollY = lastVisiblePosition * itemHeight,
                    contentHeight = contentHeight,
                    viewportHeight = viewportHeight
                )
            }
        }
    }
}

// MARK: - RecyclerView Extension
fun RecyclerView.trackScrollDepth(screenName: String? = null) {
    addOnScrollListener(ScrollDepthScrollListener(screenName))
}
