package com.fesu.renjana.utils

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URL
import javax.net.ssl.SSLException
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Locks each guest process to the timezone returned for its first successful VPN IP lookup.
 */
object VpnTimezoneMatcher {
    private const val TAG = "VpnTimezoneMatcher"
    private const val PREFS_NAME = "vpn_timezone_preferences"
    private const val KEY_ENABLED = "match_vpn_timezone"
    private const val LOOKUP_URL = "https://ipwho.is/"
    private const val TIMEOUT_MS = 5_000
    private const val RETRY_DELAY_SECONDS = 10L

    private val availableTimeZones = TimeZone.getAvailableIDs().toSet()
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "VpnTimezoneLookup").apply { isDaemon = true }
        }
    private val lock = Any()
    private val readyCallbacks = mutableListOf<(String?) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var sessionStarted = false
    private var sessionEnabled = false
    private var lookupInFlight = false
    private var retryFuture: ScheduledFuture<*>? = null
    private var resolvedTimezoneId: String? = null
    private var sessionGeneration = 0L
    private var statusMessage = "Looking for a VPN network..."
    private var statusListener: ((String) -> Unit)? = null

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
        }
        return saved
    }

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (sessionStarted) return
            sessionStarted = true
            sessionGeneration++
            sessionEnabled = isEnabled(app)
            if (!sessionEnabled) return

            appContext = app
            // Do not expose the device timezone while waiting for the first VPN lookup.
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            statusMessage = "Looking for a VPN network..."

            val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (manager == null) {
                RenjanaLog.e(TAG, "ConnectivityManager is unavailable; waiting for VPN timezone")
                scheduleRetry()
                return
            }
            connectivityManager = manager
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refresh()
                override fun onLost(network: Network) = refresh()
                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) = refresh()
            }
            try {
                val vpnRequest = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .build()
                manager.registerNetworkCallback(vpnRequest, callback, Handler(Looper.getMainLooper()))
                networkCallback = callback
            } catch (e: Exception) {
                RenjanaLog.e(TAG, "Could not monitor VPN state; will keep retrying", e)
                scheduleRetry()
            }
        }

        refresh()
    }

    /**
     * Runs immediately when matching is disabled or its first VPN timezone is ready.
     * With matching enabled, guest application code must not start until this fires.
     */
    fun whenTimezoneReady(callback: (String?) -> Unit) {
        val result = synchronized(lock) {
            when {
                !sessionStarted || !sessionEnabled -> callback to null
                resolvedTimezoneId != null -> callback to resolvedTimezoneId
                else -> {
                    readyCallbacks += callback
                    null
                }
            }
        }
        result?.let { (readyCallback, timezoneId) -> readyCallback(timezoneId) }
    }

    fun isWaitingForTimezone(): Boolean = synchronized(lock) {
        sessionStarted && sessionEnabled && resolvedTimezoneId == null
    }

    fun setStatusListener(listener: ((String) -> Unit)?) {
        val currentStatus = synchronized(lock) {
            statusListener = listener
            statusMessage
        }
        listener?.let { mainHandler.post { it(currentStatus) } }
    }

    fun stop() {
        val manager: ConnectivityManager?
        val callback: ConnectivityManager.NetworkCallback?
        synchronized(lock) {
            manager = connectivityManager
            callback = networkCallback
            appContext = null
            connectivityManager = null
            networkCallback = null
            sessionStarted = false
            sessionEnabled = false
            lookupInFlight = false
            retryFuture?.cancel(false)
            retryFuture = null
            resolvedTimezoneId = null
            statusListener = null
            sessionGeneration++
            readyCallbacks.clear()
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

    private fun refresh() {
        val context: Context
        val requestGeneration: Long
        synchronized(lock) {
            if (!sessionStarted || !sessionEnabled || resolvedTimezoneId != null || lookupInFlight) return
            context = appContext ?: return
            requestGeneration = sessionGeneration
            retryFuture?.cancel(false)
            retryFuture = null
            lookupInFlight = true
        }

        executor.execute {
            var retry = false
            try {
                val manager = connectivityManager
                    ?: (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                if (manager == null) {
                    retry = true
                    return@execute
                }
                connectivityManager = manager

                val vpnNetworks = manager.allNetworks
                    .filter { network ->
                        manager.getNetworkCapabilities(network)
                            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    }
                    .sortedByDescending { it == manager.activeNetwork }
                if (vpnNetworks.isEmpty()) {
                    updateStatus("No VPN network is visible to Renjana. Check Proton VPN is connected.")
                    RenjanaLog.d(TAG, "No VPN network detected; checking again shortly")
                    retry = true
                    return@execute
                }

                updateStatus("VPN detected; checking its exit-IP timezone...")
                var matchingNetwork: Network? = null
                var timeZoneId: String? = null
                for (network in vpnNetworks) {
                    timeZoneId = lookupTimezone(network)
                    if (timeZoneId != null) {
                        matchingNetwork = network
                        break
                    }
                }
                if (timeZoneId == null) {
                    retry = true
                    RenjanaLog.w(TAG, "VPN timezone lookup failed; keeping guest launch paused")
                    return@execute
                }

                val currentCapabilities = matchingNetwork?.let(manager::getNetworkCapabilities)
                if (currentCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
                    retry = true
                    return@execute
                }

                val callbacks = synchronized(lock) {
                    if (!sessionStarted || !sessionEnabled ||
                        sessionGeneration != requestGeneration || resolvedTimezoneId != null
                    ) {
                        null
                    } else {
                        resolvedTimezoneId = timeZoneId
                        readyCallbacks.toList().also { readyCallbacks.clear() }
                    }
                }
                if (callbacks != null) {
                    TimeZone.setDefault(TimeZone.getTimeZone(timeZoneId))
                    updateStatus("VPN timezone matched: $timeZoneId")
                    RenjanaLog.i(TAG, "Guest timezone locked to $timeZoneId from VPN IP")
                    setStatusListener(null)
                    callbacks.forEach { it(timeZoneId) }
                }
            } catch (e: Exception) {
                retry = true
                updateStatus(lookupFailureStatus(e))
                RenjanaLog.w(TAG, "VPN timezone lookup failed; keeping guest launch paused: ${e.message}")
            } finally {
                synchronized(lock) { lookupInFlight = false }
                if (retry) scheduleRetry()
            }
        }
    }

    private fun scheduleRetry() {
        synchronized(lock) {
            if (!sessionStarted || !sessionEnabled || resolvedTimezoneId != null || retryFuture != null) return
            retryFuture = executor.schedule({
                synchronized(lock) { retryFuture = null }
                refresh()
            }, RETRY_DELAY_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun updateStatus(message: String) {
        val listener = synchronized(lock) {
            statusMessage = message
            statusListener
        }
        listener?.let { callback -> mainHandler.post { callback(message) } }
    }

    private fun lookupTimezone(network: Network): String? {
        val connection = network.openConnection(URL(LOOKUP_URL)) as HttpURLConnection
        try {
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                val statusCode = connection.responseCode
                val explanation = when (statusCode) {
                    HttpURLConnection.HTTP_UNAUTHORIZED, HttpURLConnection.HTTP_FORBIDDEN ->
                        "access denied"
                    429 -> "rate limited"
                    in 500..599 -> "service unavailable"
                    else -> "request rejected"
                }
                updateStatus("VPN detected; ipwho.is HTTP $statusCode ($explanation). Retrying...")
                RenjanaLog.w(TAG, "IP timezone service returned HTTP $statusCode")
                return null
            }

            val response = connection.inputStream.bufferedReader().use { it.readText() }
            val result = JSONObject(response)
            if (!result.optBoolean("success", false)) {
                val reason = result.optString("message", "lookup was rejected")
                updateStatus("VPN detected; ipwho.is $reason. Retrying...")
                RenjanaLog.w(TAG, "ipwho.is lookup failed: $reason")
                return null
            }
            val timeZoneId = result.optJSONObject("timezone")?.optString("id").orEmpty()
            if (timeZoneId !in availableTimeZones) {
                updateStatus("VPN detected, but ipwho.is returned an invalid timezone. Retrying...")
                RenjanaLog.w(TAG, "IP timezone service returned an invalid timezone")
                return null
            }
            return timeZoneId
        } catch (e: Exception) {
            updateStatus(lookupFailureStatus(e))
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun lookupFailureStatus(error: Exception): String = when (error) {
        is SocketTimeoutException -> "VPN detected; ipwho.is request timed out. Retrying..."
        is UnknownHostException -> "VPN detected; DNS lookup failed. Check Proton VPN connectivity."
        is SSLException -> "VPN detected; secure connection to ipwho.is failed. Retrying..."
        else -> "VPN detected; ipwho.is request failed (${error.javaClass.simpleName}). Retrying..."
    }
}
