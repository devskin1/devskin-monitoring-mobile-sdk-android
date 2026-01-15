package com.devskin.sdk.collectors

import com.devskin.sdk.DevSkin
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.TimeUnit

// MARK: - Network Collector
object NetworkCollector {
    private var isEnabled = false
    private var ignoredUrls: List<String> = emptyList()
    private var captureRequestBody = false
    private var captureResponseBody = false

    fun configure(
        ignoredUrls: List<String> = emptyList(),
        captureRequestBody: Boolean = false,
        captureResponseBody: Boolean = false
    ) {
        this.ignoredUrls = ignoredUrls
        this.captureRequestBody = captureRequestBody
        this.captureResponseBody = captureResponseBody
    }

    fun enable() {
        isEnabled = true
    }

    fun disable() {
        isEnabled = false
    }

    fun shouldTrack(url: String): Boolean {
        if (!isEnabled) return false

        // Check if URL should be ignored
        for (pattern in ignoredUrls) {
            if (url.contains(pattern)) {
                return false
            }
        }

        // Ignore DevSkin API calls
        if (url.contains("devskin.com") || url.contains("/v1/rum/") || url.contains("/v1/sdk/") || url.contains("/v1/errors/")) {
            return false
        }

        return true
    }

    fun trackRequest(
        url: String,
        method: String,
        statusCode: Int?,
        duration: Long,
        requestSize: Int?,
        responseSize: Int?,
        error: Throwable? = null
    ) {
        if (!shouldTrack(url)) return

        DevSkin.trackNetworkRequest(
            url = url,
            method = method,
            statusCode = statusCode,
            duration = duration,
            requestSize = requestSize,
            responseSize = responseSize,
            error = error
        )
    }
}

// MARK: - OkHttp Interceptor
class DevSkinNetworkInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()

        // Check if should track
        if (!NetworkCollector.shouldTrack(url)) {
            return chain.proceed(request)
        }

        val startTime = System.currentTimeMillis()
        var requestSize: Int? = null

        // Calculate request size
        request.body?.let { body ->
            try {
                val buffer = okio.Buffer()
                body.writeTo(buffer)
                requestSize = buffer.size.toInt()
            } catch (e: Exception) {
                // Ignore
            }
        }

        return try {
            val response = chain.proceed(request)
            val duration = System.currentTimeMillis() - startTime

            // Calculate response size
            val responseSize = response.body?.contentLength()?.toInt()

            NetworkCollector.trackRequest(
                url = url,
                method = request.method,
                statusCode = response.code,
                duration = duration,
                requestSize = requestSize,
                responseSize = responseSize
            )

            response
        } catch (e: IOException) {
            val duration = System.currentTimeMillis() - startTime

            NetworkCollector.trackRequest(
                url = url,
                method = request.method,
                statusCode = null,
                duration = duration,
                requestSize = requestSize,
                responseSize = null,
                error = e
            )

            throw e
        }
    }
}

// MARK: - OkHttp Client Extension
fun OkHttpClient.Builder.addDevSkinInterceptor(): OkHttpClient.Builder {
    return this.addInterceptor(DevSkinNetworkInterceptor())
}

// MARK: - Retrofit Helper
object DevSkinRetrofitHelper {
    fun createTrackedOkHttpClient(
        connectTimeout: Long = 30,
        readTimeout: Long = 30,
        writeTimeout: Long = 30,
        timeUnit: TimeUnit = TimeUnit.SECONDS
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(connectTimeout, timeUnit)
            .readTimeout(readTimeout, timeUnit)
            .writeTimeout(writeTimeout, timeUnit)
            .addInterceptor(DevSkinNetworkInterceptor())
            .build()
    }
}

// MARK: - URL Connection Tracker (for non-OkHttp)
object URLConnectionTracker {
    fun <T> trackConnection(
        url: String,
        method: String,
        requestBody: ByteArray? = null,
        block: () -> T
    ): T {
        if (!NetworkCollector.shouldTrack(url)) {
            return block()
        }

        val startTime = System.currentTimeMillis()
        var error: Throwable? = null
        var statusCode: Int? = null
        var responseSize: Int? = null

        return try {
            val result = block()

            // Try to extract info from result if it's a response
            if (result is java.net.HttpURLConnection) {
                statusCode = result.responseCode
                responseSize = result.contentLength
            }

            result
        } catch (e: Throwable) {
            error = e
            throw e
        } finally {
            val duration = System.currentTimeMillis() - startTime

            NetworkCollector.trackRequest(
                url = url,
                method = method,
                statusCode = statusCode,
                duration = duration,
                requestSize = requestBody?.size,
                responseSize = responseSize,
                error = error
            )
        }
    }
}

// MARK: - Volley Request Tracker
abstract class TrackedStringRequest(
    method: Int,
    url: String,
    private val listener: com.android.volley.Response.Listener<String>,
    errorListener: com.android.volley.Response.ErrorListener?
) : com.android.volley.toolbox.StringRequest(method, url, listener, errorListener) {

    private val startTime = System.currentTimeMillis()
    private val requestUrl = url
    private val requestMethod = when (method) {
        Method.GET -> "GET"
        Method.POST -> "POST"
        Method.PUT -> "PUT"
        Method.DELETE -> "DELETE"
        Method.PATCH -> "PATCH"
        else -> "UNKNOWN"
    }

    override fun deliverResponse(response: String) {
        val duration = System.currentTimeMillis() - startTime

        NetworkCollector.trackRequest(
            url = requestUrl,
            method = requestMethod,
            statusCode = 200, // Volley doesn't expose status code directly
            duration = duration,
            requestSize = body?.size,
            responseSize = response.length
        )

        super.deliverResponse(response)
    }

    override fun deliverError(error: com.android.volley.VolleyError) {
        val duration = System.currentTimeMillis() - startTime

        NetworkCollector.trackRequest(
            url = requestUrl,
            method = requestMethod,
            statusCode = error.networkResponse?.statusCode,
            duration = duration,
            requestSize = body?.size,
            responseSize = error.networkResponse?.data?.size,
            error = error
        )

        super.deliverError(error)
    }
}

// MARK: - Ktor Client Plugin
object DevSkinKtorPlugin {
    const val KEY = "DevSkinPlugin"

    // Usage example with Ktor:
    // val client = HttpClient {
    //     install(HttpRequestRetry)
    //     install(DevSkinKtorPlugin) {
    //         // config
    //     }
    // }
}
