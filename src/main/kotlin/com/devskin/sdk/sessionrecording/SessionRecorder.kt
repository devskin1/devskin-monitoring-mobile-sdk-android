package com.devskin.sdk.sessionrecording

import android.app.Activity
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.CopyOnWriteArraySet
import com.devskin.sdk.transport.MobileTransport

// MARK: - Session Recorder
object SessionRecorder {
    private var isRecording = false
    private var sampleRate: Double = 1.0
    private var maskAllTextInputs = true
    private val maskedViews = CopyOnWriteArraySet<Int>()
    private var captureHandler: Handler? = null
    private var captureRunnable: Runnable? = null
    private var flushHandler: Handler? = null
    private var flushRunnable: Runnable? = null
    private var sessionId: String = ""
    private var frameIndex: Int = 0
    private var currentActivityRef: WeakReference<Activity>? = null
    private var currentScreen: String = ""

    // rrweb-compatible event types
    private const val TYPE_FULL_SNAPSHOT = 2
    private const val TYPE_INCREMENTAL_SNAPSHOT = 3
    private const val TYPE_META = 4
    private const val TYPE_CUSTOM = 5

    // Incremental snapshot sources
    private const val SOURCE_MOUSE_INTERACTION = 2
    private const val SOURCE_SCROLL = 3

    private const val CAPTURE_INTERVAL_MS = 100L // 10 FPS
    private const val FLUSH_INTERVAL_MS = 5000L // 5 seconds
    private const val MAX_EVENTS = 100
    private val pendingEvents = Collections.synchronizedList(mutableListOf<JSONObject>())

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    // MARK: - Configuration
    fun configure(sampleRate: Double = 1.0, maskAllTextInputs: Boolean = true) {
        this.sampleRate = sampleRate
        this.maskAllTextInputs = maskAllTextInputs
    }

    fun setSessionId(sessionId: String) {
        this.sessionId = sessionId
    }

    fun setCurrentActivity(activity: Activity) {
        currentActivityRef = WeakReference(activity)
    }

    // MARK: - Start/Stop Recording
    fun startRecording() {
        if (isRecording) return

        // Apply sampling
        if (Math.random() > sampleRate) return

        isRecording = true
        frameIndex = 0

        captureHandler = Handler(Looper.getMainLooper())
        captureRunnable = object : Runnable {
            override fun run() {
                captureFrame()
                captureHandler?.postDelayed(this, CAPTURE_INTERVAL_MS)
            }
        }
        captureHandler?.post(captureRunnable!!)

        // Start periodic flush
        flushHandler = Handler(Looper.getMainLooper())
        flushRunnable = object : Runnable {
            override fun run() {
                flushEvents()
                flushHandler?.postDelayed(this, FLUSH_INTERVAL_MS)
            }
        }
        flushHandler?.postDelayed(flushRunnable!!, FLUSH_INTERVAL_MS)
    }

    fun stopRecording() {
        if (!isRecording) return

        isRecording = false
        captureRunnable?.let { captureHandler?.removeCallbacks(it) }
        captureHandler = null
        captureRunnable = null

        // Flush remaining events and stop flush timer
        flushEvents()
        flushRunnable?.let { flushHandler?.removeCallbacks(it) }
        flushHandler = null
        flushRunnable = null
    }

    fun setCurrentScreen(screenName: String) {
        if (screenName == currentScreen) return
        val previousScreen = currentScreen
        currentScreen = screenName

        if (isRecording) {
            // Add FullSnapshot for screen change
            pendingEvents.add(JSONObject().apply {
                put("type", TYPE_FULL_SNAPSHOT)
                put("data", JSONObject().apply {
                    put("screen", screenName)
                    put("previousScreen", previousScreen)
                })
                put("timestamp", System.currentTimeMillis())
            })

            // Add Meta event
            pendingEvents.add(JSONObject().apply {
                put("type", TYPE_META)
                put("data", JSONObject().apply {
                    put("href", screenName)
                })
                put("timestamp", System.currentTimeMillis())
            })

            checkFlush()
        }
    }

    fun recordTouch(type: String, x: Float, y: Float, screenName: String) {
        if (!isRecording) return
        pendingEvents.add(JSONObject().apply {
            put("type", TYPE_INCREMENTAL_SNAPSHOT)
            put("data", JSONObject().apply {
                put("source", SOURCE_MOUSE_INTERACTION)
                put("x", x.toDouble())
                put("y", y.toDouble())
                put("touchType", type)
                put("screenName", screenName)
            })
            put("timestamp", System.currentTimeMillis())
        })
        checkFlush()
    }

    fun recordScroll(scrollY: Float, scrollDepth: Int, screenName: String) {
        if (!isRecording) return
        pendingEvents.add(JSONObject().apply {
            put("type", TYPE_INCREMENTAL_SNAPSHOT)
            put("data", JSONObject().apply {
                put("source", SOURCE_SCROLL)
                put("y", scrollY.toDouble())
                put("scrollDepth", scrollDepth)
                put("screenName", screenName)
            })
            put("timestamp", System.currentTimeMillis())
        })
        checkFlush()
    }

    private fun checkFlush() {
        if (pendingEvents.size >= MAX_EVENTS) {
            flushEvents()
        }
    }

    private fun flushEvents() {
        if (pendingEvents.isEmpty()) return
        val eventsToSend = synchronized(pendingEvents) {
            val copy = JSONArray()
            pendingEvents.forEach { copy.put(it) }
            pendingEvents.clear()
            copy
        }
        MobileTransport.sendRecordingEvents(eventsToSend)
    }

    // MARK: - Mask Views
    fun maskView(view: View) {
        maskedViews.add(System.identityHashCode(view))
    }

    fun unmaskView(view: View) {
        maskedViews.remove(System.identityHashCode(view))
    }

    // MARK: - Private Methods
    private fun captureFrame() {
        if (!isRecording) return

        val activity = currentActivityRef?.get() ?: return
        val rootView = activity.window.decorView.rootView

        // Create DOM-like snapshot
        val snapshot = createSnapshot(rootView)

        // Send to backend
        sendSnapshot(snapshot)
        frameIndex++
    }

    private fun createSnapshot(view: View): SnapshotNode {
        val location = IntArray(2)
        view.getLocationOnScreen(location)

        val type = getNodeType(view)
        val shouldMask = maskedViews.contains(System.identityHashCode(view)) ||
                        (maskAllTextInputs && (view is EditText))

        val node = SnapshotNode(
            type = type,
            frame = FrameData(
                x = location[0].toFloat(),
                y = location[1].toFloat(),
                width = view.width.toFloat(),
                height = view.height.toFloat()
            ),
            attributes = getAttributes(view, shouldMask),
            children = mutableListOf(),
            text = if (shouldMask) "[MASKED]" else getViewText(view)
        )

        // Recursively capture children
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                if (child.visibility == View.VISIBLE && child.alpha > 0) {
                    node.children.add(createSnapshot(child))
                }
            }
        }

        return node
    }

    private fun getNodeType(view: View): String {
        return when (view) {
            is TextView -> "text"
            is Button -> "button"
            is EditText -> "text_field"
            is ImageView -> "image"
            is RecyclerView -> "recycler"
            is ListView -> "list"
            is ScrollView -> "scroll"
            is LinearLayout -> "linear_layout"
            is RelativeLayout -> "relative_layout"
            is FrameLayout -> "frame_layout"
            is Switch -> "switch"
            is SeekBar -> "slider"
            is ProgressBar -> "progress"
            is CheckBox -> "checkbox"
            is RadioButton -> "radio"
            is Spinner -> "spinner"
            else -> "view"
        }
    }

    private fun getViewText(view: View): String? {
        return when (view) {
            is TextView -> view.text?.toString()
            is Button -> view.text?.toString()
            else -> null
        }
    }

    private fun getAttributes(view: View, isMasked: Boolean): MutableMap<String, Any> {
        val attrs = mutableMapOf<String, Any>(
            "hidden" to (view.visibility != View.VISIBLE),
            "alpha" to view.alpha,
            "clickable" to view.isClickable,
            "enabled" to view.isEnabled
        )

        if (isMasked) {
            attrs["masked"] = true
        }

        // Add accessibility identifier if available
        view.contentDescription?.toString()?.let { attrs["contentDescription"] = it }

        // Add resource ID name
        if (view.id != View.NO_ID) {
            try {
                attrs["id"] = view.resources.getResourceEntryName(view.id)
            } catch (e: Exception) {
                // Resource name not found
            }
        }

        // Type-specific attributes
        when (view) {
            is TextView -> {
                attrs["fontSize"] = view.textSize
                attrs["textColor"] = String.format("#%06X", 0xFFFFFF and view.currentTextColor)
            }
            is ImageView -> {
                attrs["hasImage"] = view.drawable != null
                attrs["contentMode"] = view.scaleType.name.lowercase()
            }
            is ScrollView -> {
                attrs["scrollX"] = view.scrollX
                attrs["scrollY"] = view.scrollY
            }
            is ProgressBar -> {
                attrs["progress"] = view.progress
                attrs["max"] = view.max
            }
            is CompoundButton -> {
                attrs["checked"] = view.isChecked
            }
        }

        return attrs
    }

    private fun sendSnapshot(snapshot: SnapshotNode) {
        // Wrap as rrweb event: first frame = FullSnapshot, rest = IncrementalSnapshot (Custom with snapshot data)
        val eventType = if (frameIndex == 0) TYPE_FULL_SNAPSHOT else TYPE_CUSTOM
        val event = JSONObject().apply {
            put("type", eventType)
            put("data", JSONObject().apply {
                put("tag", "native_snapshot")
                put("payload", JSONObject().apply {
                    put("frameIndex", frameIndex)
                    put("snapshot", snapshot.toJson())
                    put("screenName", currentScreen)
                })
            })
            put("timestamp", System.currentTimeMillis())
        }

        pendingEvents.add(event)
        checkFlush()
    }
}

// MARK: - Snapshot Data Structures
data class SnapshotNode(
    val type: String,
    val frame: FrameData,
    val attributes: MutableMap<String, Any>,
    val children: MutableList<SnapshotNode>,
    var text: String?
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type)
        put("frame", frame.toJson())
        put("attributes", JSONObject(attributes as Map<*, *>))
        put("children", JSONArray(children.map { it.toJson() }))
        text?.let { put("text", it) }
    }
}

data class FrameData(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("x", x)
        put("y", y)
        put("width", width)
        put("height", height)
    }
}

// MARK: - View Extension for Masking
fun View.maskForRecording() {
    SessionRecorder.maskView(this)
}

fun View.unmaskForRecording() {
    SessionRecorder.unmaskView(this)
}

// MARK: - Sensitive Fields Auto-Detection
object SensitiveFieldDetector {
    private val sensitivePatterns = listOf(
        "password", "senha", "pwd", "pass",
        "credit", "card", "cartao", "cvv", "cvc",
        "ssn", "cpf", "rg", "social",
        "secret", "token", "key"
    )

    fun isSensitive(view: View): Boolean {
        // Check content description
        view.contentDescription?.toString()?.lowercase()?.let { desc ->
            for (pattern in sensitivePatterns) {
                if (desc.contains(pattern)) return true
            }
        }

        // Check resource ID
        if (view.id != View.NO_ID) {
            try {
                val resName = view.resources.getResourceEntryName(view.id).lowercase()
                for (pattern in sensitivePatterns) {
                    if (resName.contains(pattern)) return true
                }
            } catch (e: Exception) {
                // Resource name not found
            }
        }

        // Check if it's a password field
        if (view is EditText) {
            val inputType = view.inputType
            if (inputType and android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD != 0 ||
                inputType and android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD != 0 ||
                inputType and android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD != 0) {
                return true
            }
        }

        return false
    }

    fun autoMaskSensitiveViews(view: View) {
        if (isSensitive(view)) {
            SessionRecorder.maskView(view)
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                autoMaskSensitiveViews(view.getChildAt(i))
            }
        }
    }
}

// MARK: - Activity Lifecycle Integration
class SessionRecordingActivityCallbacks : android.app.Application.ActivityLifecycleCallbacks {
    override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {
        SessionRecorder.setCurrentActivity(activity)
        // Auto-mask sensitive fields
        activity.window.decorView.post {
            SensitiveFieldDetector.autoMaskSensitiveViews(activity.window.decorView)
        }
    }

    override fun onActivityStarted(activity: android.app.Activity) {}
    override fun onActivityResumed(activity: android.app.Activity) {
        SessionRecorder.setCurrentActivity(activity)
    }
    override fun onActivityPaused(activity: android.app.Activity) {}
    override fun onActivityStopped(activity: android.app.Activity) {}
    override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
    override fun onActivityDestroyed(activity: android.app.Activity) {}
}
