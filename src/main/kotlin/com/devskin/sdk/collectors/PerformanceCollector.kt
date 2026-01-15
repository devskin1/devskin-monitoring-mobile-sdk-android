package com.devskin.sdk.collectors

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import com.devskin.sdk.DevSkin
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// MARK: - Performance Collector
object PerformanceCollector {
    private var isEnabled = AtomicBoolean(false)
    private var appLaunchStartTime: Long = 0
    private val screenRenderTimes = ConcurrentHashMap<String, Long>()
    private var context: Context? = null

    // FPS Monitoring
    private var frameCallback: Choreographer.FrameCallback? = null
    private var frameCount = AtomicLong(0)
    private var lastFrameTime = AtomicLong(0)
    private var fpsHandler: Handler? = null
    private var fpsRunnable: Runnable? = null
    private val fpsValues = mutableListOf<Double>()

    // Memory monitoring
    private var memoryHandler: Handler? = null
    private var memoryRunnable: Runnable? = null

    fun initialize(ctx: Context) {
        context = ctx.applicationContext
    }

    fun enable() {
        isEnabled.set(true)
    }

    fun disable() {
        isEnabled.set(false)
        stopFPSMonitoring()
        stopMemoryMonitoring()
    }

    // MARK: - App Launch Tracking
    fun trackAppLaunchStart() {
        if (!isEnabled.get()) return
        appLaunchStartTime = SystemClock.elapsedRealtime()
    }

    fun trackAppLaunchEnd() {
        if (!isEnabled.get() || appLaunchStartTime == 0L) return

        val launchDuration = SystemClock.elapsedRealtime() - appLaunchStartTime

        DevSkin.trackPerformance(
            metric = "app_launch_time",
            value = launchDuration.toDouble(),
            unit = "ms",
            context = mapOf("cold_start" to true)
        )

        appLaunchStartTime = 0
    }

    // MARK: - Screen Render Tracking
    fun trackScreenRenderStart(screenName: String) {
        if (!isEnabled.get()) return
        screenRenderTimes[screenName] = SystemClock.elapsedRealtime()
    }

    fun trackScreenRenderEnd(screenName: String) {
        if (!isEnabled.get()) return

        val startTime = screenRenderTimes.remove(screenName) ?: return
        val renderDuration = SystemClock.elapsedRealtime() - startTime

        DevSkin.trackPerformance(
            metric = "screen_render_time",
            value = renderDuration.toDouble(),
            unit = "ms",
            context = mapOf("screen_name" to screenName)
        )
    }

    // MARK: - FPS Monitoring
    fun startFPSMonitoring() {
        if (!isEnabled.get()) return

        fpsHandler = Handler(Looper.getMainLooper())
        frameCount.set(0)
        lastFrameTime.set(System.nanoTime())
        fpsValues.clear()

        frameCallback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                frameCount.incrementAndGet()
                Choreographer.getInstance().postFrameCallback(this)
            }
        }

        Choreographer.getInstance().postFrameCallback(frameCallback)

        // Calculate FPS every second
        fpsRunnable = object : Runnable {
            override fun run() {
                val currentTime = System.nanoTime()
                val elapsed = (currentTime - lastFrameTime.get()) / 1_000_000_000.0

                if (elapsed >= 1.0) {
                    val fps = frameCount.get() / elapsed
                    fpsValues.add(fps)

                    // Track slow frames (below 30 FPS)
                    if (fps < 30) {
                        DevSkin.trackPerformance(
                            metric = "slow_frame",
                            value = fps,
                            unit = "fps"
                        )
                    }

                    frameCount.set(0)
                    lastFrameTime.set(currentTime)
                }

                fpsHandler?.postDelayed(this, 1000)
            }
        }

        fpsHandler?.postDelayed(fpsRunnable!!, 1000)
    }

    fun stopFPSMonitoring() {
        frameCallback?.let {
            Choreographer.getInstance().removeFrameCallback(it)
        }
        frameCallback = null

        fpsRunnable?.let {
            fpsHandler?.removeCallbacks(it)
        }
        fpsRunnable = null
        fpsHandler = null

        // Send average FPS
        if (fpsValues.isNotEmpty()) {
            val avgFPS = fpsValues.average()
            DevSkin.trackPerformance(
                metric = "average_fps",
                value = avgFPS,
                unit = "fps"
            )
        }

        fpsValues.clear()
    }

    // MARK: - Memory Tracking
    fun trackMemoryUsage() {
        if (!isEnabled.get()) return

        val ctx = context ?: return
        val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)

        // Get app-specific memory
        val runtime = Runtime.getRuntime()
        val usedMemory = (runtime.totalMemory() - runtime.freeMemory()) / (1024.0 * 1024.0)
        val maxMemory = runtime.maxMemory() / (1024.0 * 1024.0)

        DevSkin.trackPerformance(
            metric = "memory_usage",
            value = usedMemory,
            unit = "MB",
            context = mapOf(
                "max_memory_mb" to maxMemory,
                "available_system_mb" to memoryInfo.availMem / (1024.0 * 1024.0)
            )
        )
    }

    fun startMemoryMonitoring(intervalMs: Long = 60000) {
        if (!isEnabled.get()) return

        memoryHandler = Handler(Looper.getMainLooper())
        memoryRunnable = object : Runnable {
            override fun run() {
                trackMemoryUsage()
                memoryHandler?.postDelayed(this, intervalMs)
            }
        }

        memoryHandler?.postDelayed(memoryRunnable!!, intervalMs)
    }

    fun stopMemoryMonitoring() {
        memoryRunnable?.let {
            memoryHandler?.removeCallbacks(it)
        }
        memoryRunnable = null
        memoryHandler = null
    }

    // MARK: - CPU Tracking
    fun trackCPUUsage() {
        if (!isEnabled.get()) return

        val cpuUsage = getCPUUsage()
        if (cpuUsage >= 0) {
            DevSkin.trackPerformance(
                metric = "cpu_usage",
                value = cpuUsage,
                unit = "percent"
            )
        }
    }

    private fun getCPUUsage(): Double {
        return try {
            val pid = Process.myPid()
            val reader = RandomAccessFile("/proc/$pid/stat", "r")
            val stat = reader.readLine()
            reader.close()

            val parts = stat.split(" ")
            if (parts.size >= 17) {
                val utime = parts[13].toLong()
                val stime = parts[14].toLong()
                val total = utime + stime

                // Simplified CPU calculation
                (total % 100).toDouble()
            } else {
                -1.0
            }
        } catch (e: Exception) {
            -1.0
        }
    }

    // MARK: - Native Memory Tracking
    fun trackNativeMemory() {
        if (!isEnabled.get()) return

        val nativeHeap = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)

        DevSkin.trackPerformance(
            metric = "native_memory",
            value = nativeHeap,
            unit = "MB"
        )
    }

    // MARK: - View Render Time
    fun measureViewRenderTime(view: View, viewName: String) {
        if (!isEnabled.get()) return

        val startTime = SystemClock.elapsedRealtime()

        view.viewTreeObserver.addOnGlobalLayoutListener {
            val renderTime = SystemClock.elapsedRealtime() - startTime

            DevSkin.trackPerformance(
                metric = "view_render_time",
                value = renderTime.toDouble(),
                unit = "ms",
                context = mapOf("view_name" to viewName)
            )
        }
    }
}

// MARK: - Activity Extensions
fun Activity.trackActivityRender() {
    val screenName = this.javaClass.simpleName
    PerformanceCollector.trackScreenRenderStart(screenName)

    window.decorView.viewTreeObserver.addOnGlobalLayoutListener {
        PerformanceCollector.trackScreenRenderEnd(screenName)
    }
}

// MARK: - Application Lifecycle Tracking
class PerformanceLifecycleTracker : android.app.Application.ActivityLifecycleCallbacks {
    private var activityCount = 0
    private var isInForeground = false
    private var foregroundStartTime: Long = 0

    override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {
        PerformanceCollector.trackScreenRenderStart(activity.javaClass.simpleName)
    }

    override fun onActivityStarted(activity: Activity) {
        activityCount++
        if (!isInForeground) {
            isInForeground = true
            foregroundStartTime = SystemClock.elapsedRealtime()
        }
    }

    override fun onActivityResumed(activity: Activity) {
        PerformanceCollector.trackScreenRenderEnd(activity.javaClass.simpleName)
    }

    override fun onActivityPaused(activity: Activity) {}

    override fun onActivityStopped(activity: Activity) {
        activityCount--
        if (activityCount == 0 && isInForeground) {
            isInForeground = false
            val foregroundDuration = SystemClock.elapsedRealtime() - foregroundStartTime

            DevSkin.trackPerformance(
                metric = "foreground_time",
                value = foregroundDuration.toDouble(),
                unit = "ms"
            )
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}

    override fun onActivityDestroyed(activity: Activity) {}
}
