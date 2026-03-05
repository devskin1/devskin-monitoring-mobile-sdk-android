package com.devskin.sdk.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

// MARK: - Mobile Transport Layer
object MobileTransport {
    private var config: TransportConfig? = null
    private var sessionId: String? = null
    private val queue = ConcurrentLinkedQueue<QueuedItem>()
    private val offlineQueue = ConcurrentLinkedQueue<QueuedItem>()
    private var flushJob: Job? = null
    private var isOnline = true

    private const val MAX_QUEUE_SIZE = 30
    private const val FLUSH_INTERVAL_MS = 5000L
    private const val MAX_RETRIES = 3

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun configure(context: Context, config: TransportConfig) {
        this.config = config
        startPeriodicFlush()
        setupNetworkMonitor(context)
    }

    fun setSessionId(sessionId: String) {
        this.sessionId = sessionId
    }

    // MARK: - Session Endpoints
    fun startSession(session: SessionData) {
        scope.launch {
            sendToBackend("/v1/rum/sessions", session.toJson())
        }
    }

    fun updateSession(sessionId: String, data: JSONObject) {
        scope.launch {
            sendToBackend("/v1/rum/sessions/$sessionId", data, "PUT")
        }
    }

    // MARK: - Event Endpoints
    fun sendEvent(event: EventData) {
        enqueue(QueueType.EVENT, event.toJson())
    }

    // MARK: - Error Endpoints
    fun sendError(error: CrashData) {
        scope.launch {
            val success = sendToBackend("/v1/errors/errors", error.toJson())
            if (!success) {
                enqueue(QueueType.ERROR, error.toJson())
            }
        }
    }

    // MARK: - Network Request
    fun sendNetworkRequest(request: NetworkRequestData) {
        enqueue(QueueType.NETWORK, request.toJson())
    }

    // MARK: - Performance Metric
    fun sendPerformanceMetric(metric: PerformanceMetricData) {
        enqueue(QueueType.PERFORMANCE, metric.toJson())
    }

    // MARK: - Heatmap/Touch Data
    fun sendTouchData(touch: TouchData) {
        val json = touch.toJson()
        json.put("type", touch.type.value)
        enqueue(QueueType.HEATMAP, json)
    }

    fun sendScrollData(scroll: ScrollData) {
        val json = scroll.toJson()
        json.put("type", "scroll")
        enqueue(QueueType.HEATMAP, json)
    }

    // MARK: - Session Recording
    fun sendRecordingEvents(events: JSONArray) {
        if (events.length() == 0) return
        scope.launch {
            val payload = JSONObject().apply {
                put("session_id", sessionId)
                put("events", events)
                put("timestamp", dateFormat.format(Date()))
            }
            sendToBackend("/v1/rum/recordings", payload)
        }
    }

    // MARK: - Screen View
    fun sendScreenView(screenView: ScreenViewData) {
        enqueue(QueueType.SCREEN, screenView.toJson())
    }

    // MARK: - Manual Flush
    fun flush() {
        scope.launch {
            performFlush()
        }
    }

    fun destroy() {
        flushJob?.cancel()
        scope.launch { performFlush() }
    }

    // MARK: - Private Methods
    private fun enqueue(type: QueueType, data: JSONObject) {
        val enrichedData = JSONObject(data.toString())
        enrichedData.put("applicationId", config?.appId)
        enrichedData.put("sessionId", sessionId ?: data.optString("sessionId"))
        enrichedData.put("platform", "mobile")

        val item = QueuedItem(type, enrichedData, System.currentTimeMillis(), 0)

        if (isOnline) {
            queue.add(item)
            if (queue.size >= MAX_QUEUE_SIZE) {
                scope.launch { performFlush() }
            }
        } else {
            offlineQueue.add(item)
        }
    }

    private suspend fun performFlush() = withContext(Dispatchers.IO) {
        if (queue.isEmpty()) return@withContext

        val items = mutableListOf<QueuedItem>()
        while (queue.isNotEmpty() && items.size < MAX_QUEUE_SIZE) {
            queue.poll()?.let { items.add(it) }
        }

        // Group by type
        val grouped = items.groupBy { it.type }

        grouped.forEach { (type, typeItems) ->
            val dataArray = typeItems.map { it.data }
            val endpoint = getEndpoint(type)

            try {
                when {
                    type == QueueType.EVENT && dataArray.size > 1 -> {
                        val batchJson = JSONObject()
                        batchJson.put("events", JSONArray(dataArray))
                        sendToBackend("/v1/rum/events/batch", batchJson)
                    }
                    type == QueueType.HEATMAP -> {
                        val heatmapJson = JSONObject()
                        heatmapJson.put("heatmaps", JSONArray(dataArray))
                        heatmapJson.put("apiKey", config?.apiKey)
                        heatmapJson.put("appId", config?.appId)
                        sendToBackend(endpoint, heatmapJson)
                    }
                    else -> {
                        dataArray.forEach { data ->
                            sendToBackend(endpoint, data)
                        }
                    }
                }
            } catch (e: Exception) {
                // Re-queue failed items
                typeItems.filter { it.retryCount < MAX_RETRIES }.forEach {
                    queue.add(QueuedItem(it.type, it.data, it.timestamp, it.retryCount + 1))
                }
            }
        }

        log("Flushed ${items.size} items")
    }

    private fun startPeriodicFlush() {
        flushJob?.cancel()
        flushJob = scope.launch {
            while (isActive) {
                delay(FLUSH_INTERVAL_MS)
                performFlush()
            }
        }
    }

    private fun setupNetworkMonitor(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

            val networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val wasOffline = !isOnline
                    isOnline = true
                    if (wasOffline) {
                        flushOfflineQueue()
                    }
                }

                override fun onLost(network: Network) {
                    isOnline = false
                }
            }

            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()

            connectivityManager.registerNetworkCallback(request, networkCallback)
        }
    }

    private fun flushOfflineQueue() {
        while (offlineQueue.isNotEmpty()) {
            offlineQueue.poll()?.let { queue.add(it) }
        }
        scope.launch { performFlush() }
    }

    private fun getEndpoint(type: QueueType): String {
        return when (type) {
            QueueType.EVENT -> "/v1/rum/events"
            QueueType.ERROR -> "/v1/errors/errors"
            QueueType.NETWORK -> "/v1/rum/network-requests"
            QueueType.PERFORMANCE -> "/v1/rum/web-vitals"
            QueueType.HEATMAP -> "/v1/sdk/heatmap"
            QueueType.SCREEN -> "/v1/rum/page-views"
        }
    }

    private suspend fun sendToBackend(
        endpoint: String,
        data: JSONObject,
        method: String = "POST"
    ): Boolean = withContext(Dispatchers.IO) {
        val cfg = config ?: return@withContext false

        try {
            val url = URL("${cfg.apiUrl}$endpoint")
            val connection = url.openConnection() as HttpURLConnection

            val payload = JSONObject(data.toString())
            payload.put("apiKey", cfg.apiKey)
            payload.put("applicationId", cfg.appId)

            // Apply beforeSend hook
            cfg.beforeSend?.let { hook ->
                val processed = hook(payload)
                if (processed == null) return@withContext true // Skip sending
            }

            connection.apply {
                requestMethod = method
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
            connection.disconnect()

            log("Sent to $endpoint: $responseCode")

            responseCode in 200..399
        } catch (e: Exception) {
            log("Failed to send to $endpoint: ${e.message}")
            false
        }
    }

    private fun log(message: String) {
        if (config?.debug == true) {
            android.util.Log.d("DevSkin", message)
        }
    }

    private fun formatDate(date: Date): String = dateFormat.format(date)
}

// MARK: - Supporting Types
enum class QueueType {
    EVENT, ERROR, NETWORK, PERFORMANCE, HEATMAP, SCREEN
}

data class QueuedItem(
    val type: QueueType,
    val data: JSONObject,
    val timestamp: Long,
    val retryCount: Int
)

data class TransportConfig(
    val apiKey: String,
    val appId: String,
    val apiUrl: String = "https://api-monitoring.devskin.com",
    val debug: Boolean = false,
    val beforeSend: ((JSONObject) -> JSONObject?)? = null
)

// MARK: - Data Classes
data class SessionData(
    val sessionId: String,
    val userId: String?,
    val anonymousId: String,
    val startedAt: Date,
    val platform: String,
    val device: DeviceData?,
    val app: AppData?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("sessionId", sessionId)
        put("anonymousId", anonymousId)
        put("startedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(startedAt))
        put("platform", platform)
        userId?.let { put("userId", it) }
        device?.let { put("device", it.toJson()) }
        app?.let { put("app", it.toJson()) }
    }
}

data class DeviceData(
    val type: DeviceType,
    val manufacturer: String?,
    val model: String?,
    val os: OSInfo,
    val screen: ScreenInfo,
    val memory: MemoryInfo?,
    val storage: StorageInfo?,
    val battery: BatteryInfo?,
    val network: NetworkInfo?,
    val isEmulator: Boolean,
    val isRooted: Boolean?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type.value)
        put("os", os.toJson())
        put("screen", screen.toJson())
        put("isEmulator", isEmulator)
        manufacturer?.let { put("manufacturer", it) }
        model?.let { put("model", it) }
        memory?.let { put("memory", it.toJson()) }
        storage?.let { put("storage", it.toJson()) }
        battery?.let { put("battery", it.toJson()) }
        network?.let { put("network", it.toJson()) }
        isRooted?.let { put("isRooted", it) }
    }
}

enum class DeviceType(val value: String) {
    PHONE("phone"), TABLET("tablet")
}

data class OSInfo(val name: String, val version: String, val apiLevel: Int?) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("version", version)
        apiLevel?.let { put("apiLevel", it) }
    }
}

data class ScreenInfo(val width: Int, val height: Int, val density: Float, var orientation: String) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("width", width)
        put("height", height)
        put("density", density)
        put("orientation", orientation)
    }
}

data class MemoryInfo(val total: Long, val available: Long) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("total", total)
        put("available", available)
    }
}

data class StorageInfo(val total: Long, val available: Long) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("total", total)
        put("available", available)
    }
}

data class BatteryInfo(val level: Float, val charging: Boolean) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("level", level)
        put("charging", charging)
    }
}

data class NetworkInfo(val type: String, val effectiveType: String?, val carrier: String?) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        effectiveType?.let { put("effectiveType", it) }
        carrier?.let { put("carrier", it) }
    }
}

data class AppData(
    val name: String,
    val version: String,
    val build: String,
    val packageName: String,
    val installSource: String?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("version", version)
        put("build", build)
        put("packageName", packageName)
        installSource?.let { put("installSource", it) }
    }
}

data class EventData(
    val eventName: String,
    val eventType: String,
    val timestamp: Date,
    val sessionId: String,
    val userId: String?,
    val anonymousId: String?,
    val properties: Map<String, Any>?,
    val screenName: String?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("eventName", eventName)
        put("eventType", eventType)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
        put("sessionId", sessionId)
        userId?.let { put("userId", it) }
        anonymousId?.let { put("anonymousId", it) }
        properties?.let { put("properties", JSONObject(it)) }
        screenName?.let { put("screenName", it) }
    }
}

data class CrashData(
    val message: String,
    val stack: String?,
    val type: CrashType,
    val timestamp: Date,
    val sessionId: String,
    val userId: String?,
    val screenName: String?,
    val breadcrumbs: List<Breadcrumb>?,
    val context: Map<String, Any>?,
    val device: DeviceData?,
    val app: AppData?,
    val isFatal: Boolean,
    val signal: String?,
    val anrDuration: Long?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("message", message)
        put("type", type.value)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
        put("sessionId", sessionId)
        put("isFatal", isFatal)
        stack?.let { put("stack", it) }
        userId?.let { put("userId", it) }
        screenName?.let { put("screenName", it) }
        breadcrumbs?.let { put("breadcrumbs", JSONArray(it.map { b -> b.toJson() })) }
        context?.let { put("context", JSONObject(it)) }
        device?.let { put("device", it.toJson()) }
        app?.let { put("app", it.toJson()) }
        signal?.let { put("signal", it) }
        anrDuration?.let { put("anrDuration", it) }
    }
}

enum class CrashType(val value: String) {
    JAVASCRIPT("javascript"), NATIVE("native"), ANR("anr"), OOM("oom")
}

data class Breadcrumb(
    val category: String,
    val message: String,
    val level: BreadcrumbLevel,
    val timestamp: Date,
    val data: Map<String, Any>?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("category", category)
        put("message", message)
        put("level", level.value)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
        data?.let { put("data", JSONObject(it)) }
    }
}

enum class BreadcrumbLevel(val value: String) {
    DEBUG("debug"), INFO("info"), WARNING("warning"), ERROR("error"), FATAL("fatal")
}

data class NetworkRequestData(
    val sessionId: String,
    val url: String,
    val method: String,
    val statusCode: Int?,
    val durationMs: Long,
    val requestSize: Int?,
    val responseSize: Int?,
    val errorMessage: String?,
    val timestamp: Date
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("sessionId", sessionId)
        put("url", url)
        put("method", method)
        put("durationMs", durationMs)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
        statusCode?.let { put("statusCode", it) }
        requestSize?.let { put("requestSize", it) }
        responseSize?.let { put("responseSize", it) }
        errorMessage?.let { put("errorMessage", it) }
    }
}

data class PerformanceMetricData(
    val sessionId: String,
    val metricName: String,
    val value: Double,
    val screenName: String?,
    val timestamp: Date,
    val context: Map<String, Any>?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("sessionId", sessionId)
        put("metricName", metricName)
        put("value", value)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
        screenName?.let { put("screenName", it) }
        context?.let { put("context", JSONObject(it)) }
    }
}

data class TouchData(
    val type: TouchType,
    val x: Float,
    val y: Float,
    val relativeX: Float,
    val relativeY: Float,
    val screenName: String,
    val screenWidth: Float,
    val screenHeight: Float,
    val timestamp: Date,
    val direction: String?,
    val velocity: Float?,
    val duration: Long?,
    val force: Float?,
    val elementType: String?,
    val elementId: String?,
    val elementLabel: String?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("x", x)
        put("y", y)
        put("relativeX", relativeX)
        put("relativeY", relativeY)
        put("screenName", screenName)
        put("screenWidth", screenWidth)
        put("screenHeight", screenHeight)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
        direction?.let { put("direction", it) }
        velocity?.let { put("velocity", it) }
        duration?.let { put("duration", it) }
        force?.let { put("force", it) }
        elementType?.let { put("elementType", it) }
        elementId?.let { put("elementId", it) }
        elementLabel?.let { put("elementLabel", it) }
    }
}

enum class TouchType(val value: String) {
    TAP("tap"), LONG_PRESS("longPress"), SWIPE("swipe"), PINCH("pinch"), SCROLL("scroll")
}

data class ScrollData(
    val screenName: String,
    val scrollDepth: Int,
    val maxScrollDepth: Int,
    val contentHeight: Float,
    val viewportHeight: Float,
    val direction: String,
    val timestamp: Date
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("screenName", screenName)
        put("scrollDepth", scrollDepth)
        put("maxScrollDepth", maxScrollDepth)
        put("contentHeight", contentHeight)
        put("viewportHeight", viewportHeight)
        put("direction", direction)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
    }
}

data class ScreenViewData(
    val sessionId: String,
    val screenName: String,
    val screenClass: String?,
    val timestamp: Date,
    val previousScreen: String?,
    val renderTime: Long?,
    val properties: Map<String, Any>?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("sessionId", sessionId)
        put("screenName", screenName)
        put("timestamp", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(timestamp))
        screenClass?.let { put("screenClass", it) }
        previousScreen?.let { put("previousScreen", it) }
        renderTime?.let { put("renderTime", it) }
        properties?.let { put("properties", JSONObject(it)) }
    }
}
