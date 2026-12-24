package com.fesu.renjana.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Sets the guest process timezone from the active VPN's public IP.
 *
 * The lookup is made over the VPN network using ipapi.co. If no VPN is active
 * or the lookup fails, the process uses the device timezone.
 */
object VpnTimezoneMatcher {
    private const val TAG = "VpnTimezoneMatcher"
    private const val PREFS_NAME = "vpn_timezone_preferences"
    private const val KEY_ENABLED = "match_vpn_timezone"
    private const val ACTION_SETTINGS_CHANGED =
        "com.fesu.renjana.action.VPN_TIMEZONE_SETTINGS_CHANGED"
    private const val EXTRA_ENABLED = "enabled"
    private const val LOOKUP_URL = "https://ipapi.co/json/"
    private const val TIMEOUT_MS = 5_000

    private val availableTimeZones = TimeZone.getAvailableIDs().toSet()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "VpnTimezoneLookup").apply { isDaemon = true }
    }
    private val generation = AtomicLong()
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var connectivityManager: ConnectivityManager? = null

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var settingsReceiver: BroadcastReceiver? = null

    @Volatile
    private var enabledInProcess: Boolean? = null

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .commit()
        if (!saved) {
            RenjanaLog.e(TAG, "Could not save VPN timezone setting")
            return false
        }

        context.sendBroadcast(
            Intent(ACTION_SETTINGS_CHANGED)
                .setPackage(context.packageName)
                .putExtra(EXTRA_ENABLED, enabled)
        )
        return true
    }

    fun start(context: Context) {
        synchronized(lock) {
            if (networkCallback != null) return

            val app = context.applicationContext
            val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (manager == null) {
                RenjanaLog.e(TAG, "ConnectivityManager is unavailable; VPN timezone matching is disabled")
                return
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    enabledInProcess = intent?.getBooleanExtra(EXTRA_ENABLED, isEnabled(app))
                    refresh(enabledInProcess)
                }
            }
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refresh()
                override fun onLost(network: Network) = refresh()
                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) = refresh()
            }

            try {
                val filter = IntentFilter(ACTION_SETTINGS_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    app.registerReceiver(receiver, filter)
                }
                manager.registerDefaultNetworkCallback(callback)
            } catch (e: Exception) {
                try {
                    app.unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                }
                RenjanaLog.e(TAG, "Could not monitor VPN state", e)
                return
            }

            appContext = app
            connectivityManager = manager
            settingsReceiver = receiver
            networkCallback = callback
            enabledInProcess = isEnabled(app)
        }

        refresh()
    }

    fun stop() {
        val app: Context?
        val manager: ConnectivityManager?
        val receiver: BroadcastReceiver?
        val callback: ConnectivityManager.NetworkCallback?
        synchronized(lock) {
            app = appContext
            manager = connectivityManager
            receiver = settingsReceiver
            callback = networkCallback
            appContext = null
            connectivityManager = null
            settingsReceiver = null
            networkCallback = null
            enabledInProcess = null
            generation.incrementAndGet()
        }

        if (app != null && receiver != null) {
            try {
                app.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                RenjanaLog.w(TAG, "VPN timezone settings receiver was already unregistered")
            }
        }
        if (manager != null && callback != null) {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (e: IllegalArgumentException) {
                RenjanaLog.w(TAG, "VPN timezone network callback was already unregistered")
            }
        }
        TimeZone.setDefault(null)
    }

    private fun refresh(enabledOverride: Boolean? = null) {
        val context = appContext ?: return
        val manager = connectivityManager ?: return
        val requestId = generation.incrementAndGet()

        executor.execute {
            if (requestId != generation.get()) return@execute
            if (!(enabledOverride ?: enabledInProcess ?: isEnabled(context))) {
                restoreDeviceTimezone(requestId)
                return@execute
            }

            try {
                val network = manager.activeNetwork
                val capabilities = network?.let(manager::getNetworkCapabilities)
                if (network == null || capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
                    restoreDeviceTimezone(requestId)
                    return@execute
                }

                val timeZoneId = lookupTimezone(network)
                if (requestId != generation.get()) return@execute

                val currentNetwork = manager.activeNetwork
                val currentCapabilities = currentNetwork?.let(manager::getNetworkCapabilities)
                if (currentNetwork != network ||
                    currentCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true
                ) {
                    restoreDeviceTimezone(requestId)
                    return@execute
                }

                if (timeZoneId == null) {
                    restoreDeviceTimezone(requestId)
                    return@execute
                }

                TimeZone.setDefault(TimeZone.getTimeZone(timeZoneId))
                RenjanaLog.i(TAG, "Guest timezone set to $timeZoneId from active VPN IP")
            } catch (e: Exception) {
                if (requestId == generation.get()) {
                    RenjanaLog.w(TAG, "VPN timezone lookup failed; using device timezone: ${e.message}")
                    restoreDeviceTimezone(requestId)
                }
            }
        }
    }

    private fun restoreDeviceTimezone(requestId: Long) {
        if (requestId != generation.get()) return
        TimeZone.setDefault(null)
        RenjanaLog.d(TAG, "Using device timezone ${TimeZone.getDefault().id}")
    }

    private fun lookupTimezone(network: Network): String? {
        val connection = network.openConnection(URL(LOOKUP_URL)) as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                RenjanaLog.w(TAG, "IP timezone service returned HTTP ${connection.responseCode}")
                return null
            }

            val response = connection.inputStream.bufferedReader().use { it.readText() }
            val timeZoneId = JSONObject(response).optString("timezone")
            if (timeZoneId !in availableTimeZones) {
                RenjanaLog.w(TAG, "IP timezone service returned an invalid timezone")
                return null
            }
            return timeZoneId
        } finally {
            connection.disconnect()
        }
    }
}
