package com.devskin.sdk.collectors

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.os.Bundle
import com.devskin.sdk.transport.Breadcrumb
import com.devskin.sdk.transport.BreadcrumbLevel
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList

// MARK: - Breadcrumb Collector
object BreadcrumbCollector {
    private val breadcrumbs = CopyOnWriteArrayList<Breadcrumb>()
    private var maxBreadcrumbs: Int = 50

    fun configure(maxBreadcrumbs: Int) {
        this.maxBreadcrumbs = maxBreadcrumbs
    }

    // MARK: - Add Breadcrumb
    fun add(
        category: String,
        message: String,
        level: BreadcrumbLevel = BreadcrumbLevel.INFO,
        data: Map<String, Any>? = null
    ) {
        val breadcrumb = Breadcrumb(
            category = category,
            message = message,
            level = level,
            timestamp = Date(),
            data = data
        )

        breadcrumbs.add(breadcrumb)

        // Trim if exceeds max
        while (breadcrumbs.size > maxBreadcrumbs) {
            breadcrumbs.removeAt(0)
        }
    }

    // MARK: - Get All Breadcrumbs
    fun getAll(): List<Breadcrumb> = breadcrumbs.toList()

    // MARK: - Clear Breadcrumbs
    fun clear() {
        breadcrumbs.clear()
    }

    // MARK: - Convenience Methods
    fun navigation(from: String, to: String) {
        add(
            category = "navigation",
            message = "Navigated from $from to $to",
            level = BreadcrumbLevel.INFO,
            data = mapOf("from" to from, "to" to to)
        )
    }

    fun userAction(action: String, element: String? = null, screen: String? = null) {
        val data = mutableMapOf<String, Any>("action" to action)
        element?.let { data["element"] = it }
        screen?.let { data["screen"] = it }

        add(
            category = "user.action",
            message = "User $action",
            level = BreadcrumbLevel.INFO,
            data = data
        )
    }

    fun networkRequest(url: String, method: String, statusCode: Int?, duration: Long) {
        val status = statusCode?.toString() ?: "failed"
        add(
            category = "http",
            message = "$method $url - $status",
            level = if (statusCode != null && statusCode < 400) BreadcrumbLevel.INFO else BreadcrumbLevel.ERROR,
            data = mapOf(
                "url" to url,
                "method" to method,
                "statusCode" to (statusCode ?: 0),
                "duration" to duration
            )
        )
    }

    fun appLifecycle(event: String) {
        add(category = "app.lifecycle", message = event, level = BreadcrumbLevel.INFO)
    }

    fun log(message: String, level: BreadcrumbLevel = BreadcrumbLevel.DEBUG) {
        add(category = "console", message = message, level = level)
    }

    fun error(error: Throwable, context: String? = null) {
        add(
            category = "error",
            message = error.message ?: "Unknown error",
            level = BreadcrumbLevel.ERROR,
            data = mapOf(
                "type" to error.javaClass.simpleName,
                "context" to (context ?: "")
            )
        )
    }
}

// MARK: - Auto Breadcrumb Tracking
class AutoBreadcrumbTracker(private val application: Application) {

    fun startTracking() {
        // Activity lifecycle tracking
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var currentActivity: String? = null

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                val newActivity = activity.javaClass.simpleName
                currentActivity?.let { prev ->
                    BreadcrumbCollector.navigation(prev, newActivity)
                }
                currentActivity = newActivity
            }

            override fun onActivityStarted(activity: Activity) {
                BreadcrumbCollector.appLifecycle("Activity started: ${activity.javaClass.simpleName}")
            }

            override fun onActivityResumed(activity: Activity) {
                BreadcrumbCollector.appLifecycle("Activity resumed: ${activity.javaClass.simpleName}")
            }

            override fun onActivityPaused(activity: Activity) {
                BreadcrumbCollector.appLifecycle("Activity paused: ${activity.javaClass.simpleName}")
            }

            override fun onActivityStopped(activity: Activity) {
                BreadcrumbCollector.appLifecycle("Activity stopped: ${activity.javaClass.simpleName}")
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(activity: Activity) {
                BreadcrumbCollector.appLifecycle("Activity destroyed: ${activity.javaClass.simpleName}")
            }
        })

        // Memory warnings
        application.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) {
                val orientation = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
                    "landscape" else "portrait"

                BreadcrumbCollector.add(
                    category = "device",
                    message = "Configuration changed: orientation=$orientation",
                    level = BreadcrumbLevel.INFO,
                    data = mapOf("orientation" to orientation)
                )
            }

            override fun onLowMemory() {
                BreadcrumbCollector.add(
                    category = "device",
                    message = "Low memory warning",
                    level = BreadcrumbLevel.WARNING
                )
            }

            override fun onTrimMemory(level: Int) {
                val levelName = when (level) {
                    ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "running_moderate"
                    ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "running_low"
                    ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "running_critical"
                    ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "ui_hidden"
                    ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "background"
                    ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "moderate"
                    ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "complete"
                    else -> "unknown"
                }

                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                    BreadcrumbCollector.add(
                        category = "device",
                        message = "Trim memory: $levelName",
                        level = if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
                            BreadcrumbLevel.WARNING else BreadcrumbLevel.INFO,
                        data = mapOf("level" to levelName, "rawLevel" to level)
                    )
                }
            }
        })
    }
}
