package com.devskin.sdk.collectors

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.telephony.TelephonyManager
import android.util.DisplayMetrics
import android.view.WindowManager
import com.devskin.sdk.transport.*
import java.io.File

// MARK: - Device Collector
object DeviceCollector {
    private var cachedDeviceData: DeviceData? = null
    private var cachedAppData: AppData? = null
    private var context: Context? = null

    fun initialize(ctx: Context) {
        context = ctx.applicationContext
    }

    // MARK: - Collect Device Info
    fun collect(): DeviceData {
        cachedDeviceData?.let { return it }

        val ctx = context ?: throw IllegalStateException("DeviceCollector not initialized")

        val windowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val displayMetrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getMetrics(displayMetrics)

        val deviceData = DeviceData(
            type = getDeviceType(displayMetrics),
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            os = OSInfo(
                name = "Android",
                version = Build.VERSION.RELEASE,
                apiLevel = Build.VERSION.SDK_INT
            ),
            screen = ScreenInfo(
                width = displayMetrics.widthPixels,
                height = displayMetrics.heightPixels,
                density = displayMetrics.density,
                orientation = getOrientation(displayMetrics)
            ),
            memory = getMemoryInfo(ctx),
            storage = getStorageInfo(),
            battery = getBatteryInfo(ctx),
            network = getNetworkInfo(ctx),
            isEmulator = isEmulator(),
            isRooted = isRooted()
        )

        cachedDeviceData = deviceData
        return deviceData
    }

    // MARK: - Collect App Info
    fun collectAppInfo(): AppData {
        cachedAppData?.let { return it }

        val ctx = context ?: throw IllegalStateException("DeviceCollector not initialized")

        val packageInfo = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }

        val appName = try {
            ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
        } catch (e: Exception) {
            "Unknown"
        }

        val appData = AppData(
            name = appName,
            version = packageInfo?.versionName ?: "0.0.0",
            build = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo?.longVersionCode?.toString() ?: "0"
            } else {
                @Suppress("DEPRECATION")
                packageInfo?.versionCode?.toString() ?: "0"
            },
            packageName = ctx.packageName,
            installSource = getInstallSource(ctx)
        )

        cachedAppData = appData
        return appData
    }

    // MARK: - Update Orientation
    fun updateOrientation() {
        val ctx = context ?: return
        val windowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val displayMetrics = DisplayMetrics()

        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getMetrics(displayMetrics)

        cachedDeviceData?.screen?.orientation = getOrientation(displayMetrics)
    }

    // MARK: - Private Methods
    private fun getDeviceType(displayMetrics: DisplayMetrics): DeviceType {
        val widthDp = displayMetrics.widthPixels / displayMetrics.density
        val heightDp = displayMetrics.heightPixels / displayMetrics.density
        val screenSize = Math.sqrt((widthDp * widthDp + heightDp * heightDp).toDouble())

        return if (screenSize >= 600) DeviceType.TABLET else DeviceType.PHONE
    }

    private fun getOrientation(displayMetrics: DisplayMetrics): String {
        return if (displayMetrics.widthPixels > displayMetrics.heightPixels) "landscape" else "portrait"
    }

    private fun getMemoryInfo(ctx: Context): MemoryInfo? {
        return try {
            val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)

            MemoryInfo(
                total = memoryInfo.totalMem,
                available = memoryInfo.availMem
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun getStorageInfo(): StorageInfo? {
        return try {
            val path = Environment.getDataDirectory()
            val stat = StatFs(path.path)

            val total = stat.blockCountLong * stat.blockSizeLong
            val available = stat.availableBlocksLong * stat.blockSizeLong

            StorageInfo(total = total, available = available)
        } catch (e: Exception) {
            null
        }
    }

    private fun getBatteryInfo(ctx: Context): BatteryInfo? {
        return try {
            val batteryManager = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val status = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                           status == BatteryManager.BATTERY_STATUS_FULL

            BatteryInfo(level = level.toFloat(), charging = isCharging)
        } catch (e: Exception) {
            null
        }
    }

    private fun getNetworkInfo(ctx: Context): NetworkInfo {
        var networkType = "unknown"
        var effectiveType: String? = null
        var carrier: String? = null

        try {
            val telephonyManager = ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            carrier = telephonyManager.networkOperatorName

            val connectivityManager = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager

            @Suppress("DEPRECATION")
            val activeNetwork = connectivityManager.activeNetworkInfo

            @Suppress("DEPRECATION")
            when (activeNetwork?.type) {
                android.net.ConnectivityManager.TYPE_WIFI -> {
                    networkType = "wifi"
                }
                android.net.ConnectivityManager.TYPE_MOBILE -> {
                    networkType = "cellular"

                    @Suppress("DEPRECATION")
                    effectiveType = when (activeNetwork.subtype) {
                        TelephonyManager.NETWORK_TYPE_GPRS,
                        TelephonyManager.NETWORK_TYPE_EDGE,
                        TelephonyManager.NETWORK_TYPE_CDMA,
                        TelephonyManager.NETWORK_TYPE_1xRTT,
                        TelephonyManager.NETWORK_TYPE_IDEN -> "2g"

                        TelephonyManager.NETWORK_TYPE_UMTS,
                        TelephonyManager.NETWORK_TYPE_EVDO_0,
                        TelephonyManager.NETWORK_TYPE_EVDO_A,
                        TelephonyManager.NETWORK_TYPE_HSDPA,
                        TelephonyManager.NETWORK_TYPE_HSUPA,
                        TelephonyManager.NETWORK_TYPE_HSPA,
                        TelephonyManager.NETWORK_TYPE_EVDO_B,
                        TelephonyManager.NETWORK_TYPE_EHRPD,
                        TelephonyManager.NETWORK_TYPE_HSPAP -> "3g"

                        TelephonyManager.NETWORK_TYPE_LTE -> "4g"

                        TelephonyManager.NETWORK_TYPE_NR -> "5g"

                        else -> "unknown"
                    }
                }
            }
        } catch (e: Exception) {
            // Permission might be denied
        }

        return NetworkInfo(type = networkType, effectiveType = effectiveType, carrier = carrier)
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

    private fun isRooted(): Boolean {
        // Check for common root paths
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
            if (File(path).exists()) {
                return true
            }
        }

        // Check for Magisk
        if (File("/sbin/.magisk").exists()) {
            return true
        }

        // Try to execute su command
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("/system/xbin/which", "su"))
            process.inputStream.bufferedReader().readLine() != null
        } catch (e: Exception) {
            false
        }
    }

    private fun getInstallSource(ctx: Context): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val installSourceInfo = ctx.packageManager.getInstallSourceInfo(ctx.packageName)
                when (installSourceInfo.installingPackageName) {
                    "com.android.vending" -> "play_store"
                    "com.amazon.venezia" -> "amazon_store"
                    else -> "sideload"
                }
            } else {
                @Suppress("DEPRECATION")
                when (ctx.packageManager.getInstallerPackageName(ctx.packageName)) {
                    "com.android.vending" -> "play_store"
                    "com.amazon.venezia" -> "amazon_store"
                    else -> "sideload"
                }
            }
        } catch (e: Exception) {
            "unknown"
        }
    }
}
