package com.devskin.sdk.collectors

import android.os.Handler
import android.os.Looper
import com.devskin.sdk.transport.CrashData
import com.devskin.sdk.transport.CrashType
import com.devskin.sdk.transport.MobileTransport
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

// MARK: - ANR (Application Not Responding) Collector
object ANRCollector {
    private var isEnabled = false
    private var sessionId: String = ""
    private var currentScreen: String = ""
    private var scheduledFuture: ScheduledFuture<*>? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadScheduledExecutor()

    // ANR threshold in milliseconds (typically 5 seconds, but we detect earlier)
    private const val ANR_THRESHOLD_MS = 5000L
    private const val CHECK_INTERVAL_MS = 1000L

    @Volatile
    private var lastResponseTime: Long = System.currentTimeMillis()

    @Volatile
    private var isMainThreadResponsive = true

    fun enable() {
        isEnabled = true
        startMonitoring()
    }

    fun disable() {
        isEnabled = false
        stopMonitoring()
    }

    fun setSessionId(sessionId: String) {
        this.sessionId = sessionId
    }

    fun setCurrentScreen(screen: String) {
        this.currentScreen = screen
    }

    private fun startMonitoring() {
        stopMonitoring()

        scheduledFuture = executor.scheduleAtFixedRate({
            checkMainThread()
        }, CHECK_INTERVAL_MS, CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopMonitoring() {
        scheduledFuture?.cancel(true)
        scheduledFuture = null
    }

    private fun checkMainThread() {
        if (!isEnabled) return

        val checkStartTime = System.currentTimeMillis()
        isMainThreadResponsive = false

        // Post to main thread and wait for response
        mainHandler.post {
            isMainThreadResponsive = true
            lastResponseTime = System.currentTimeMillis()
        }

        // Wait a bit and check if main thread responded
        Thread.sleep(100)

        if (!isMainThreadResponsive) {
            val timeSinceLastResponse = System.currentTimeMillis() - lastResponseTime

            if (timeSinceLastResponse >= ANR_THRESHOLD_MS) {
                reportANR(timeSinceLastResponse)
            }
        }
    }

    private fun reportANR(duration: Long) {
        // Get main thread stack trace
        val mainThreadStack = getMainThreadStackTrace()

        val crashData = CrashData(
            message = "Application Not Responding (ANR)",
            stack = mainThreadStack,
            type = CrashType.ANR,
            timestamp = Date(),
            sessionId = sessionId,
            userId = null,
            screenName = currentScreen,
            breadcrumbs = BreadcrumbCollector.getAll(),
            context = mapOf(
                "anr_duration_ms" to duration,
                "screen" to currentScreen
            ),
            device = try { DeviceCollector.collect() } catch (e: Exception) { null },
            app = try { DeviceCollector.collectAppInfo() } catch (e: Exception) { null },
            isFatal = false, // ANR might recover
            signal = null,
            anrDuration = duration
        )

        MobileTransport.sendError(crashData)

        // Add breadcrumb
        BreadcrumbCollector.add(
            category = "anr",
            message = "ANR detected: ${duration}ms",
            level = com.devskin.sdk.transport.BreadcrumbLevel.ERROR,
            data = mapOf("duration" to duration)
        )
    }

    private fun getMainThreadStackTrace(): String {
        val mainThread = Looper.getMainLooper().thread
        val stackTrace = mainThread.stackTrace

        return stackTrace.joinToString("\n") { element ->
            "    at ${element.className}.${element.methodName}(${element.fileName}:${element.lineNumber})"
        }
    }
}

// MARK: - StrictMode ANR Detection (Alternative)
object StrictModeANRDetector {
    // This is a placeholder for using StrictMode to detect ANR
    // In production, you might want to use StrictMode.setThreadPolicy
    // with penaltyLog() or penaltyListener() to detect slow operations

    fun enable() {
        // StrictMode.setThreadPolicy(
        //     StrictMode.ThreadPolicy.Builder()
        //         .detectDiskReads()
        //         .detectDiskWrites()
        //         .detectNetwork()
        //         .penaltyLog()
        //         .build()
        // )
    }
}
