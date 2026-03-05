package com.devskin.sdk

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue
import com.devskin.sdk.sessionrecording.SessionRecorder
import com.devskin.sdk.sessionrecording.SessionRecordingActivityCallbacks
import com.devskin.sdk.transport.MobileTransport
import com.devskin.sdk.transport.TransportConfig

// MARK: - Callbacks
typealias BeforeSendCallback = (MutableMap<String, Any?>) -> MutableMap<String, Any?>?
typealias OnErrorCallback = (Throwable) -> Unit

// MARK: - Configuration
data class DevSkinConfig(
    val apiKey: String,
    val appId: String,
    val apiUrl: String = "https://api-monitoring.devskin.com",
    val debug: Boolean = false,
    val sessionRecording: SessionRecordingConfig = SessionRecordingConfig(),
    val performance: PerformanceConfig = PerformanceConfig(),
    val network: NetworkConfig = NetworkConfig(),
    val heatmap: HeatmapConfig = HeatmapConfig(),
    val privacy: PrivacyConfig = PrivacyConfig(),
    val beforeSend: BeforeSendCallback? = null,
    val onError: OnErrorCallback? = null
)

data class SessionRecordingConfig(
    val enabled: Boolean = true,
    val sampleRate: Double = 1.0,
    val maskAllTextInputs: Boolean = true
)

data class PerformanceConfig(
    val enabled: Boolean = true,
    val trackAppLaunch: Boolean = true,
    val trackScreenRender: Boolean = true,
    val trackNetworkLatency: Boolean = true
)

data class NetworkConfig(
    val enabled: Boolean = true,
    val captureRequestBody: Boolean = false,
    val captureResponseBody: Boolean = false,
    val ignoredUrls: List<String> = emptyList()
)

data class HeatmapConfig(
    val enabled: Boolean = true,
    val trackTouches: Boolean = true,
    val trackScrolls: Boolean = true,
    val trackGestures: Boolean = true
)

data class PrivacyConfig(
    val maskSensitiveData: Boolean = true,
    val respectDoNotTrack: Boolean = true
)

// MARK: - Event Types
enum class EventType(val value: String) {
    TRACK("track"),
    SCREEN("screen"),
    CRASH("crash"),
    ERROR("error"),
    PERFORMANCE("performance"),
    NETWORK("network"),
    TOUCH("touch"),
    GESTURE("gesture"),
    SESSION("session")
}

data class DevSkinEvent(
    val id: String = UUID.randomUUID().toString(),
    val type: EventType,
    val name: String,
    val timestamp: Long = System.currentTimeMillis(),
    val sessionId: String,
    val properties: Map<String, Any?>? = null,
    val context: EventContext
)

data class EventContext(
    val device: DeviceInfo,
    val app: AppInfo,
    val screen: ScreenInfo? = null,
    val location: LocationInfo? = null
)

data class DeviceInfo(
    val model: String,
    val manufacturer: String,
    val osName: String = "Android",
    val osVersion: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val screenDensity: Float,
    val locale: String,
    val timezone: String,
    val isEmulator: Boolean,
    val batteryLevel: Float?,
    val isCharging: Boolean?,
    val networkType: String?,
    val carrier: String?,
    // New fields for parity with React Native
    val deviceType: String = "phone", // "phone" or "tablet"
    val isRooted: Boolean = false,
    val orientation: String = "portrait", // "portrait" or "landscape"
    val totalMemory: Long? = null,
    val availableMemory: Long? = null,
    val totalStorage: Long? = null,
    val availableStorage: Long? = null
)

data class AppInfo(
    val name: String,
    val version: String,
    val build: String,
    val packageName: String
)

data class ScreenInfo(
    val name: String,
    val className: String? = null
)

data class LocationInfo(
    val country: String? = null,
    val region: String? = null,
    val city: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null
)

// MARK: - User
data class DevSkinUser(
    val id: String,
    var email: String? = null,
    var name: String? = null,
    var traits: Map<String, Any>? = null
)

// MARK: - Breadcrumb
data class Breadcrumb(
    val category: String,
    val message: String,
    val level: BreadcrumbLevel = BreadcrumbLevel.INFO,
    val timestamp: Long = System.currentTimeMillis(),
    val data: Map<String, Any>? = null
)

enum class BreadcrumbLevel(val value: String) {
    DEBUG("debug"),
    INFO("info"),
    WARNING("warning"),
    ERROR("error"),
    FATAL("fatal")
}

// MARK: - Main SDK Class
object DevSkin {
    private var config: DevSkinConfig? = null
    private var sessionId: String = UUID.randomUUID().toString()
    private var currentUser: DevSkinUser? = null
    private var isInitialized = false
    private var applicationContext: Context? = null
    private var deviceInfo: DeviceInfo? = null
    private var appInfo: AppInfo? = null
    private var currentScreen: String = ""

    // Breadcrumbs
    private val breadcrumbs = mutableListOf<Breadcrumb>()
    private const val maxBreadcrumbs = 50
    private val breadcrumbLock = Any()

    private val eventQueue = ConcurrentLinkedQueue<DevSkinEvent>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var flushJob: Job? = null
    private val flushInterval = 30_000L // 30 seconds
    private val maxBatchSize = 100

    private val handler = Handler(Looper.getMainLooper())

    // MARK: - Initialization
    fun initialize(context: Context, config: DevSkinConfig) {
        if (isInitialized) {
            log("SDK already initialized")
            return
        }

        this.config = config
        this.applicationContext = context.applicationContext
        this.sessionId = UUID.randomUUID().toString()
        this.deviceInfo = collectDeviceInfo(context)
        this.appInfo = collectAppInfo(context)
        this.isInitialized = true

        setupFlushTimer()
        setupLifecycleCallbacks(context)
        setupCrashHandler()

        // Configure MobileTransport
        MobileTransport.configure(context, TransportConfig(
            apiKey = config.apiKey,
            appId = config.appId,
            apiUrl = config.apiUrl,
            debug = config.debug
        ))
        MobileTransport.setSessionId(sessionId)

        // Setup session recording
        if (config.sessionRecording.enabled) {
            setupSessionRecording(context)
        }

        // Track session start
        trackSessionStart()

        log("DevSkin SDK initialized with appId: ${config.appId}")
    }

    // MARK: - Public Methods
    fun track(eventName: String, properties: Map<String, Any>? = null) {
        if (!isInitialized) {
            log("SDK not initialized. Call initialize() first.")
            return
        }

        val event = createEvent(
            type = EventType.TRACK,
            name = eventName,
            properties = properties
        )

        enqueueEvent(event)
    }

    fun screen(screenName: String, properties: Map<String, Any>? = null) {
        if (!isInitialized) return

        val previousScreen = currentScreen
        currentScreen = screenName

        // Notify session recorder of screen change
        if (config?.sessionRecording?.enabled == true) {
            SessionRecorder.setCurrentScreen(screenName)
        }

        val props = (properties ?: emptyMap()).toMutableMap()
        props["screen_name"] = screenName
        if (previousScreen.isNotEmpty()) {
            props["previous_screen"] = previousScreen
        }

        // Add navigation breadcrumb
        if (previousScreen.isNotEmpty()) {
            addBreadcrumb(
                category = "navigation",
                message = "Navigated from $previousScreen to $screenName",
                level = BreadcrumbLevel.INFO,
                data = mapOf("from" to previousScreen, "to" to screenName)
            )
        }

        val event = createEvent(
            type = EventType.SCREEN,
            name = "screen_view",
            properties = props,
            screenInfo = ScreenInfo(name = screenName)
        )

        enqueueEvent(event)
    }

    fun identify(user: DevSkinUser) {
        if (!isInitialized) return

        this.currentUser = user

        val props = mutableMapOf<String, Any>(
            "user_id" to user.id
        )
        user.email?.let { props["email"] = it }
        user.name?.let { props["name"] = it }
        user.traits?.forEach { (key, value) -> props[key] = value }

        track("identify", props)
        log("User identified: ${user.id}")
    }

    fun clearUser() {
        currentUser = null
        sessionId = UUID.randomUUID().toString()
        log("User cleared, new session started")
    }

    fun trackError(throwable: Throwable, context: Map<String, Any>? = null) {
        if (!isInitialized) return

        val props = mutableMapOf<String, Any>(
            "error_message" to (throwable.message ?: "Unknown error"),
            "error_type" to throwable.javaClass.simpleName,
            "stack_trace" to throwable.stackTraceToString()
        )

        context?.forEach { (key, value) -> props[key] = value }

        val event = createEvent(
            type = EventType.ERROR,
            name = "error",
            properties = props
        )

        enqueueEvent(event)
    }

    fun trackPerformance(
        metric: String,
        value: Double,
        unit: String = "ms",
        context: Map<String, Any>? = null
    ) {
        if (!isInitialized || config?.performance?.enabled != true) return

        val props = mutableMapOf<String, Any>(
            "metric" to metric,
            "value" to value,
            "unit" to unit
        )

        context?.forEach { (key, value) -> props[key] = value }

        val event = createEvent(
            type = EventType.PERFORMANCE,
            name = "performance_metric",
            properties = props
        )

        enqueueEvent(event)
    }

    fun trackNetworkRequest(
        url: String,
        method: String,
        statusCode: Int?,
        duration: Long,
        requestSize: Int?,
        responseSize: Int?,
        error: Throwable? = null
    ) {
        if (!isInitialized || config?.network?.enabled != true) return

        // Check if URL should be ignored
        config?.network?.ignoredUrls?.forEach { pattern ->
            if (url.contains(pattern)) return
        }

        val props = mutableMapOf<String, Any>(
            "url" to url,
            "method" to method,
            "duration_ms" to duration
        )

        statusCode?.let { props["status_code"] = it }
        requestSize?.let { props["request_size"] = it }
        responseSize?.let { props["response_size"] = it }
        error?.let { props["error"] = it.message ?: "Unknown error" }

        val event = createEvent(
            type = EventType.NETWORK,
            name = "network_request",
            properties = props
        )

        enqueueEvent(event)
    }

    fun trackTouch(
        type: String,
        x: Float,
        y: Float,
        screenName: String,
        elementId: String? = null,
        elementClass: String? = null,
        force: Float? = null,
        duration: Long? = null,
        direction: String? = null,
        velocity: Float? = null
    ) {
        if (!isInitialized || config?.heatmap?.trackTouches != true) return

        // Also record touch for session replay
        if (config?.sessionRecording?.enabled == true) {
            SessionRecorder.recordTouch(type, x, y, screenName)
        }

        val screenWidth = deviceInfo?.screenWidth?.toFloat() ?: 1f
        val screenHeight = deviceInfo?.screenHeight?.toFloat() ?: 1f

        val props = mutableMapOf<String, Any>(
            "touch_type" to type,
            "x" to x,
            "y" to y,
            "relativeX" to if (screenWidth > 0) x / screenWidth else 0f,
            "relativeY" to if (screenHeight > 0) y / screenHeight else 0f,
            "screen_name" to screenName,
            "screenWidth" to screenWidth,
            "screenHeight" to screenHeight
        )

        elementId?.let { props["element_id"] = it }
        elementClass?.let { props["element_class"] = it }
        force?.let { props["force"] = it }
        duration?.let { props["duration"] = it }
        direction?.let { props["direction"] = it }
        velocity?.let { props["velocity"] = it }

        val event = createEvent(
            type = EventType.TOUCH,
            name = "touch",
            properties = props,
            screenInfo = ScreenInfo(name = screenName)
        )

        enqueueEvent(event)
    }

    fun trackGesture(
        type: String,
        direction: String? = null,
        velocity: Float? = null,
        screenName: String
    ) {
        if (!isInitialized || config?.heatmap?.trackGestures != true) return

        val props = mutableMapOf<String, Any>(
            "gesture_type" to type,
            "screen_name" to screenName
        )

        direction?.let { props["direction"] = it }
        velocity?.let { props["velocity"] = it }

        val event = createEvent(
            type = EventType.GESTURE,
            name = "gesture",
            properties = props,
            screenInfo = ScreenInfo(name = screenName)
        )

        enqueueEvent(event)
    }

    fun flush() {
        scope.launch {
            sendEvents()
        }
    }

    // MARK: - Breadcrumbs
    fun addBreadcrumb(
        category: String,
        message: String,
        level: BreadcrumbLevel = BreadcrumbLevel.INFO,
        data: Map<String, Any>? = null
    ) {
        synchronized(breadcrumbLock) {
            val breadcrumb = Breadcrumb(
                category = category,
                message = message,
                level = level,
                data = data
            )
            breadcrumbs.add(breadcrumb)

            // Keep only last N breadcrumbs
            while (breadcrumbs.size > maxBreadcrumbs) {
                breadcrumbs.removeAt(0)
            }
        }
    }

    fun getBreadcrumbs(): List<Breadcrumb> {
        synchronized(breadcrumbLock) {
            return breadcrumbs.toList()
        }
    }

    fun clearBreadcrumbs() {
        synchronized(breadcrumbLock) {
            breadcrumbs.clear()
        }
    }

    // MARK: - Scroll Tracking
    fun trackScroll(
        scrollY: Float,
        contentHeight: Float,
        viewportHeight: Float,
        screenName: String? = null
    ) {
        if (!isInitialized || config?.heatmap?.trackScrolls != true) return

        val maxScrollY = contentHeight - viewportHeight
        if (maxScrollY <= 0) return

        val scrollDepth = ((scrollY / maxScrollY) * 100).coerceIn(0f, 100f).toInt()

        // Also record scroll for session replay
        if (config?.sessionRecording?.enabled == true) {
            SessionRecorder.recordScroll(scrollY, scrollDepth, screenName ?: currentScreen)
        }

        val props = mutableMapOf<String, Any>(
            "scrollDepth" to scrollDepth,
            "maxScrollDepth" to scrollDepth,
            "contentHeight" to contentHeight,
            "viewportHeight" to viewportHeight,
            "direction" to "down",
            "screen_name" to (screenName ?: currentScreen)
        )

        val event = createEvent(
            type = EventType.GESTURE,
            name = "scroll",
            properties = props,
            screenInfo = ScreenInfo(name = screenName ?: currentScreen)
        )

        enqueueEvent(event)
    }

    // MARK: - Private Methods
    private fun createEvent(
        type: EventType,
        name: String,
        properties: Map<String, Any?>? = null,
        screenInfo: ScreenInfo? = null
    ): DevSkinEvent {
        val context = EventContext(
            device = deviceInfo ?: collectDeviceInfo(applicationContext!!),
            app = appInfo ?: collectAppInfo(applicationContext!!),
            screen = screenInfo,
            location = null
        )

        return DevSkinEvent(
            type = type,
            name = name,
            sessionId = sessionId,
            properties = properties,
            context = context
        )
    }

    private fun enqueueEvent(event: DevSkinEvent) {
        eventQueue.add(event)

        if (eventQueue.size >= maxBatchSize) {
            scope.launch {
                sendEvents()
            }
        }
    }

    private suspend fun sendEvents() = withContext(Dispatchers.IO) {
        val eventsToSend = mutableListOf<DevSkinEvent>()

        while (eventQueue.isNotEmpty() && eventsToSend.size < maxBatchSize) {
            eventQueue.poll()?.let { eventsToSend.add(it) }
        }

        if (eventsToSend.isEmpty() || config == null) return@withContext

        try {
            val url = URL("${config!!.apiUrl}/v1/rum/events/batch")
            val connection = url.openConnection() as HttpURLConnection

            connection.apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-API-Key", config!!.apiKey)
                setRequestProperty("X-App-Id", config!!.appId)
                setRequestProperty("X-Platform", "mobile")
                doOutput = true
            }

            val eventsJsonArray = JSONArray()
            eventsToSend.forEach { eventsJsonArray.put(eventToJson(it)) }

            val payload = JSONObject().apply {
                put("events", eventsJsonArray)
                put("apiKey", config!!.apiKey)
                put("applicationId", config!!.appId)
            }

            // Apply beforeSend hook
            config?.beforeSend?.let { beforeSend ->
                val payloadMap = mutableMapOf<String, Any?>(
                    "events" to eventsToSend.map { eventToJson(it) },
                    "apiKey" to config!!.apiKey,
                    "applicationId" to config!!.appId
                )
                val processed = beforeSend(payloadMap)
                if (processed == null) {
                    log("beforeSend returned null, skipping send")
                    return@withContext
                }
            }

            OutputStreamWriter(connection.outputStream).use {
                it.write(payload.toString())
            }

            val responseCode = connection.responseCode
            log("Events sent: ${eventsToSend.size}, status: $responseCode")

            connection.disconnect()
        } catch (e: Exception) {
            log("Failed to send events: ${e.message}")
            config?.onError?.invoke(e)
            eventsToSend.forEach { eventQueue.add(it) }
        }
    }

    private fun eventToJson(event: DevSkinEvent): JSONObject {
        return JSONObject().apply {
            put("applicationId", config!!.appId)
            put("eventName", event.name)
            put("eventType", event.type.value)
            put("timestamp", formatDateISO(Date(event.timestamp)))
            put("sessionId", event.sessionId)
            currentUser?.id?.let { put("userId", it) }
            event.properties?.let { put("properties", JSONObject(it)) }
            event.context.screen?.let { put("pageUrl", "mobile://${it.name}") }
            event.context.screen?.let { put("pageTitle", it.name) }
        }
    }

    private fun deviceInfoToJson(device: DeviceInfo): JSONObject {
        return JSONObject().apply {
            put("model", device.model)
            put("manufacturer", device.manufacturer)
            put("os_name", device.osName)
            put("os_version", device.osVersion)
            put("screen_width", device.screenWidth)
            put("screen_height", device.screenHeight)
            put("screen_density", device.screenDensity)
            put("locale", device.locale)
            put("timezone", device.timezone)
            put("is_emulator", device.isEmulator)
            device.batteryLevel?.let { put("battery_level", it) }
            device.isCharging?.let { put("is_charging", it) }
            device.networkType?.let { put("network_type", it) }
            device.carrier?.let { put("carrier", it) }
        }
    }

    private fun appInfoToJson(app: AppInfo): JSONObject {
        return JSONObject().apply {
            put("name", app.name)
            put("version", app.version)
            put("build", app.build)
            put("package_name", app.packageName)
        }
    }

    private fun screenInfoToJson(screen: ScreenInfo): JSONObject {
        return JSONObject().apply {
            put("name", screen.name)
            screen.className?.let { put("class_name", it) }
        }
    }

    private fun collectDeviceInfo(context: Context): DeviceInfo {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val displayMetrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getMetrics(displayMetrics)

        return DeviceInfo(
            model = Build.MODEL,
            manufacturer = Build.MANUFACTURER,
            osVersion = Build.VERSION.RELEASE,
            screenWidth = displayMetrics.widthPixels,
            screenHeight = displayMetrics.heightPixels,
            screenDensity = displayMetrics.density,
            locale = Locale.getDefault().toString(),
            timezone = TimeZone.getDefault().id,
            isEmulator = isEmulator(),
            batteryLevel = getBatteryLevel(context),
            isCharging = isCharging(context),
            networkType = getNetworkType(context),
            carrier = getCarrier(context),
            deviceType = getDeviceType(context),
            isRooted = checkRooted(),
            orientation = getOrientation(context),
            totalMemory = getTotalMemory(),
            availableMemory = getAvailableMemory(context),
            totalStorage = getTotalStorage(),
            availableStorage = getAvailableStorage()
        )
    }

    private fun getDeviceType(context: Context): String {
        val metrics = context.resources.displayMetrics
        val widthInches = metrics.widthPixels / metrics.xdpi
        val heightInches = metrics.heightPixels / metrics.ydpi
        val diagonalInches = kotlin.math.sqrt((widthInches * widthInches + heightInches * heightInches).toDouble())
        return if (diagonalInches >= 7.0) "tablet" else "phone"
    }

    private fun checkRooted(): Boolean {
        // Check for common root indicators
        val rootPaths = arrayOf(
            "/system/app/Superuser.apk",
            "/sbin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su",
            "/data/local/su",
            "/su/bin/su"
        )

        for (path in rootPaths) {
            if (java.io.File(path).exists()) {
                return true
            }
        }

        // Check for Magisk
        val magiskPaths = arrayOf("/sbin/.magisk", "/data/adb/magisk")
        for (path in magiskPaths) {
            if (java.io.File(path).exists()) {
                return true
            }
        }

        return false
    }

    private fun getOrientation(context: Context): String {
        val rotation = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
        return when (rotation) {
            android.view.Surface.ROTATION_90, android.view.Surface.ROTATION_270 -> "landscape"
            else -> "portrait"
        }
    }

    private fun getTotalMemory(): Long? {
        return try {
            val activityManager = applicationContext?.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val memInfo = android.app.ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memInfo)
            memInfo.totalMem / 1024 / 1024 // MB
        } catch (e: Exception) {
            null
        }
    }

    private fun getAvailableMemory(context: Context): Long? {
        return try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val memInfo = android.app.ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(memInfo)
            memInfo.availMem / 1024 / 1024 // MB
        } catch (e: Exception) {
            null
        }
    }

    private fun getTotalStorage(): Long? {
        return try {
            val stat = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            val blockSize = stat.blockSizeLong
            val totalBlocks = stat.blockCountLong
            (totalBlocks * blockSize) / 1024 / 1024 // MB
        } catch (e: Exception) {
            null
        }
    }

    private fun getAvailableStorage(): Long? {
        return try {
            val stat = android.os.StatFs(android.os.Environment.getDataDirectory().path)
            val blockSize = stat.blockSizeLong
            val availableBlocks = stat.availableBlocksLong
            (availableBlocks * blockSize) / 1024 / 1024 // MB
        } catch (e: Exception) {
            null
        }
    }

    private fun collectAppInfo(context: Context): AppInfo {
        val packageInfo = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }

        val appName = try {
            context.applicationInfo.loadLabel(context.packageManager).toString()
        } catch (e: Exception) {
            "Unknown"
        }

        return AppInfo(
            name = appName,
            version = packageInfo?.versionName ?: "0.0.0",
            build = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo?.longVersionCode?.toString() ?: "0"
            } else {
                @Suppress("DEPRECATION")
                packageInfo?.versionCode?.toString() ?: "0"
            },
            packageName = context.packageName
        )
    }

    private fun isEmulator(): Boolean {
        return (Build.FINGERPRINT.startsWith("generic")
                || Build.FINGERPRINT.startsWith("unknown")
                || Build.MODEL.contains("google_sdk")
                || Build.MODEL.contains("Emulator")
                || Build.MODEL.contains("Android SDK built for x86")
                || Build.MANUFACTURER.contains("Genymotion")
                || Build.BRAND.startsWith("generic") && Build.DEVICE.startsWith("generic")
                || "google_sdk" == Build.PRODUCT)
    }

    private fun getBatteryLevel(context: Context): Float? {
        return try {
            val batteryIntent = context.registerReceiver(null,
                android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) level.toFloat() / scale.toFloat() * 100 else null
        } catch (e: Exception) {
            null
        }
    }

    private fun isCharging(context: Context): Boolean? {
        return try {
            val batteryIntent = context.registerReceiver(null,
                android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            val status = batteryIntent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == android.os.BatteryManager.BATTERY_STATUS_FULL
        } catch (e: Exception) {
            null
        }
    }

    private fun getNetworkType(context: Context): String? {
        return try {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val activeNetwork = connectivityManager.activeNetworkInfo
            when (activeNetwork?.type) {
                android.net.ConnectivityManager.TYPE_WIFI -> "wifi"
                android.net.ConnectivityManager.TYPE_MOBILE -> "cellular"
                else -> "unknown"
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun getCarrier(context: Context): String? {
        return try {
            val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
            telephonyManager.networkOperatorName
        } catch (e: Exception) {
            null
        }
    }

    private fun setupSessionRecording(context: Context) {
        SessionRecorder.configure(
            sampleRate = config!!.sessionRecording.sampleRate,
            maskAllTextInputs = config!!.sessionRecording.maskAllTextInputs
        )
        SessionRecorder.setSessionId(sessionId)

        // Register activity lifecycle callbacks for recording
        val app = context.applicationContext as? Application
        app?.registerActivityLifecycleCallbacks(SessionRecordingActivityCallbacks())

        SessionRecorder.startRecording()
        log("Session recording started")
    }

    private fun setupFlushTimer() {
        flushJob?.cancel()
        flushJob = scope.launch {
            while (isActive) {
                delay(flushInterval)
                sendEvents()
            }
        }
    }

    private fun setupLifecycleCallbacks(context: Context) {
        val app = context.applicationContext as? Application ?: return

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

            override fun onActivityStarted(activity: Activity) {
                track("app_foreground")
            }

            override fun onActivityResumed(activity: Activity) {
                val screenName = activity.javaClass.simpleName
                screen(screenName)
            }

            override fun onActivityPaused(activity: Activity) {}

            override fun onActivityStopped(activity: Activity) {
                track("app_background")
                flush()
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun setupCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val props = mapOf(
                "thread_name" to thread.name,
                "error_message" to (throwable.message ?: "Unknown"),
                "error_type" to throwable.javaClass.simpleName,
                "stack_trace" to throwable.stackTraceToString()
            )

            val event = createEvent(
                type = EventType.CRASH,
                name = "crash",
                properties = props
            )

            eventQueue.add(event)

            // Synchronous send for crash
            runBlocking {
                sendEvents()
            }

            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun trackSessionStart() {
        scope.launch {
            createSession()
        }
        track("session_start", mapOf("session_id" to sessionId))
    }

    private suspend fun createSession() = withContext(Dispatchers.IO) {
        val cfg = config ?: return@withContext
        val device = deviceInfo ?: return@withContext
        val app = appInfo ?: return@withContext

        try {
            val url = URL("${cfg.apiUrl}/v1/rum/sessions")
            val connection = url.openConnection() as HttpURLConnection

            val payload = JSONObject().apply {
                put("sessionId", sessionId)
                put("applicationId", cfg.appId)
                put("platform", "mobile-android")
                put("anonymousId", UUID.randomUUID().toString())
                put("startedAt", formatDateISO(Date()))
                put("deviceType", device.deviceType)
                put("deviceModel", "${device.manufacturer} ${device.model}")
                put("osName", device.osName)
                put("osVersion", device.osVersion)
                put("screenWidth", device.screenWidth)
                put("screenHeight", device.screenHeight)
                put("apiKey", cfg.apiKey)
                currentUser?.id?.let { put("userId", it) }
            }

            connection.apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-API-Key", cfg.apiKey)
                setRequestProperty("X-App-Id", cfg.appId)
                setRequestProperty("X-Platform", "mobile")
                doOutput = true
            }

            OutputStreamWriter(connection.outputStream).use {
                it.write(payload.toString())
            }

            val responseCode = connection.responseCode
            log("Session created: $sessionId, status: $responseCode")
            connection.disconnect()
        } catch (e: Exception) {
            log("Failed to create session: ${e.message}")
        }
    }

    private val isoDateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun formatDateISO(date: Date): String = isoDateFormat.format(date)

    private fun log(message: String) {
        if (config?.debug == true) {
            android.util.Log.d("DevSkin", message)
        }
    }
}

// MARK: - Activity Extension for Screen Tracking
fun Activity.trackScreen(screenName: String? = null) {
    DevSkin.screen(screenName ?: this.javaClass.simpleName)
}

// MARK: - View Extension for Touch Tracking
fun View.trackTouches(screenName: String) {
    this.setOnTouchListener { v, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                DevSkin.trackTouch(
                    type = "tap",
                    x = event.x,
                    y = event.y,
                    screenName = screenName,
                    elementId = if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else null,
                    elementClass = v.javaClass.simpleName
                )
            }
        }
        false
    }
}
