package com.fesu.renjana.utils

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.fesu.renjana.hooks.CoreHooks
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Resolves the VPN exit-IP timezone ONCE per Renjana session and applies it to every
 * guest launch until the Renjana app is closed.
 *
 * The single check runs when the toggle is enabled in Settings (or at app start if it
 * was left enabled), in the MAIN process only. Guest apps run in separate :p0–:p9
 * processes, so the result is shared through a small JSON file instead of
 * SharedPreferences (which do not stay in sync across processes). A per-session
 * epoch is written by the main process at startup; closing the app starts a new
 * epoch, which invalidates the previous timezone and triggers one fresh check.
 */
object VpnTimezoneMatcher {
    private const val TAG = "VpnTimezoneMatcher"
    private const val STATE_FILE_NAME = "vpn_timezone_session.json"

    // Pre-file-state builds stored the toggle in SharedPreferences; kept for
    // one-time migration so updating the app does not silently reset the setting.
    private const val LEGACY_PREFS_NAME = "vpn_timezone_preferences"
    private const val LEGACY_KEY_ENABLED = "match_vpn_timezone"

    private const val LOOKUP_URL = "https://ipwho.is/"
    private const val TIMEOUT_MS = 5_000
    private const val RETRY_DELAY_SECONDS = 10L
    private const val GUEST_POLL_INTERVAL_MS = 1_000L

    private val availableTimeZones = TimeZone.getAvailableIDs().toSet()
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "VpnTimezoneLookup").apply { isDaemon = true }
        }
    private val lock = Any()

    private var appContext: Context? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var sessionStarted = false
    private var lookupInFlight = false
    private var retryFuture: ScheduledFuture<*>? = null

    private data class State(
        val epoch: Long,
        val enabled: Boolean,
        val timezoneId: String?
    )

    // ── Session lifecycle (main process) ─────────────────────────────────────

    /**
     * Marks the start of a Renjana session: writes a new epoch (invalidating any
     * timezone resolved in a previous session) and, if matching is already enabled,
     * runs the single per-session VPN IP timezone check. Call once from
     * Application.onCreate; only acts in the main process.
     */
    fun onAppSessionStart(context: Context) {
        val app = context.applicationContext
        if (!isMainProcess(app)) return
        val existing = readState(app)
        // First run after updating from an older build: carry the toggle over
        // from the legacy SharedPreferences instead of silently resetting it.
        val enabled = existing?.enabled ?: migrateEnabledFromLegacyPrefs(app)
        val epoch = System.currentTimeMillis()
        val saved = writeState(app, epoch, enabled, null)
        if (!saved) {
            RenjanaLog.e(TAG, "Could not mark the VPN timezone session start")
        }
        if (enabled) start(app)
    }

    fun isEnabled(context: Context): Boolean =
        readState(context)?.enabled == true

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val app = context.applicationContext
        val epoch = readState(app)?.epoch ?: System.currentTimeMillis()
        val saved = writeState(app, epoch, enabled, null)
        if (!saved) {
            RenjanaLog.e(TAG, "Could not save VPN timezone setting")
        }
        return saved
    }

    /** Starts the single VPN IP timezone check for this session (main process only). */
    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (sessionStarted) return
            sessionStarted = true
            appContext = app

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
                manager.registerNetworkCallback(vpnRequest, callback, android.os.Handler(android.os.Looper.getMainLooper()))
                networkCallback = callback
            } catch (e: Exception) {
                RenjanaLog.e(TAG, "Could not monitor VPN state; will keep retrying", e)
                scheduleRetry()
            }
        }

        refresh()
    }

    /** Ends the session's check and clears the resolved timezone. */
    fun stop() {
        val manager: ConnectivityManager?
        val callback: ConnectivityManager.NetworkCallback?
        val app: Context?
        synchronized(lock) {
            manager = connectivityManager
            callback = networkCallback
            app = appContext
            appContext = null
            connectivityManager = null
            networkCallback = null
            sessionStarted = false
            lookupInFlight = false
            retryFuture?.cancel(false)
            retryFuture = null
        }

        if (manager != null && callback != null) {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (e: IllegalArgumentException) {
                RenjanaLog.w(TAG, "VPN timezone network callback was already unregistered")
            }
        }
        if (app != null) {
            val current = readState(app)
            if (current != null) {
                writeState(app, current.epoch, current.enabled, null)
            }
        }
    }

    // ── Guest API (safe from any process) ────────────────────────────────────

    /** The timezone resolved for the current session, or null if none is valid yet. */
    fun resolvedTimeZoneId(context: Context): String? =
        readState(context)?.takeIf { it.enabled }?.timezoneId

    fun isWaitingForTimezone(context: Context): Boolean =
        isEnabled(context) && resolvedTimeZoneId(context) == null

    /**
     * Applies the session's VPN timezone to this process and runs [callback] with
     * its id (null when matching is disabled). If the check has not resolved yet,
     * waits on a background thread until it does.
     */
    fun whenTimezoneReady(context: Context, callback: (String?) -> Unit) {
        val app = context.applicationContext
        if (!isEnabled(app)) {
            RenjanaLog.i(TAG, "VPN timezone matching is disabled; launching guest without it")
            // Restore the device timezone if an earlier launch in this process had
            // locked it to a previous session's VPN timezone.
            TimeZone.setDefault(null)
            callback(null)
            return
        }
        val timezoneId = resolvedTimeZoneId(app)
        if (timezoneId != null) {
            TimeZone.setDefault(TimeZone.getTimeZone(timezoneId))
            callback(timezoneId)
            return
        }
        // Check still in progress: do not expose the device timezone while waiting.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Thread({
            while (true) {
                if (!isEnabled(app)) {
                    RenjanaLog.i(TAG, "Matching disabled while waiting; launching guest without VPN timezone")
                    TimeZone.setDefault(null)
                    callback(null)
                    return@Thread
                }
                val id = resolvedTimeZoneId(app)
                if (id != null) {
                    TimeZone.setDefault(TimeZone.getTimeZone(id))
                    RenjanaLog.i(TAG, "Guest timezone locked to $id from session VPN IP")
                    callback(id)
                    return@Thread
                }
                try {
                    Thread.sleep(GUEST_POLL_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "VpnTimezoneGuestWait").apply {
            isDaemon = true
            start()
        }
    }

    // ── Lookup (main process) ────────────────────────────────────────────────

    private fun refresh() {
        val context: Context
        synchronized(lock) {
            if (!sessionStarted || lookupInFlight) return
            context = appContext ?: return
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
                    RenjanaLog.d(TAG, "No VPN network detected; checking again shortly")
                    retry = true
                    return@execute
                }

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
                    RenjanaLog.w(TAG, "VPN timezone lookup failed; will retry")
                    return@execute
                }

                val currentCapabilities = matchingNetwork?.let(manager::getNetworkCapabilities)
                if (currentCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
                    retry = true
                    return@execute
                }

                val epoch = readState(context)?.epoch
                if (epoch == null || !writeState(context, epoch, true, timeZoneId)) {
                    retry = true
                    RenjanaLog.w(TAG, "Could not persist VPN timezone; will retry")
                } else {
                    RenjanaLog.i(TAG, "VPN exit-IP timezone for this session: $timeZoneId")
                }
            } catch (e: Exception) {
                retry = true
                RenjanaLog.w(TAG, "VPN timezone lookup failed; will retry: ${e.message}")
            } finally {
                synchronized(lock) { lookupInFlight = false }
                if (retry) scheduleRetry()
            }
        }
    }

    private fun scheduleRetry() {
        synchronized(lock) {
            if (!sessionStarted || retryFuture != null) return
            retryFuture = executor.schedule({
                synchronized(lock) { retryFuture = null }
                refresh()
            }, RETRY_DELAY_SECONDS, TimeUnit.SECONDS)
        }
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
                RenjanaLog.w(TAG, "IP timezone service returned HTTP $statusCode ($explanation)")
                return null
            }

            val response = connection.inputStream.bufferedReader().use { it.readText() }
            val result = JSONObject(response)
            if (!result.optBoolean("success", false)) {
                val reason = result.optString("message", "lookup was rejected")
                RenjanaLog.w(TAG, "ipwho.is lookup failed: $reason")
                return null
            }
            val timeZoneId = result.optJSONObject("timezone")?.optString("id").orEmpty()
            if (timeZoneId !in availableTimeZones) {
                RenjanaLog.w(TAG, "IP timezone service returned an invalid timezone")
                return null
            }
            return timeZoneId
        } finally {
            connection.disconnect()
        }
    }

    // ── Cross-process state file ─────────────────────────────────────────────

    private fun stateFile(context: Context): File =
        File(context.filesDir, STATE_FILE_NAME).apply { parentFile?.mkdirs() }

    private fun readState(context: Context): State? {
        val previous = CoreHooks.isContainerFileIo.get()
        // The state file lives under /data/user/0/com.fesu.renjana/files, which
        // AntiDetection cloaks as a container path in the guest (:guest/:p0-p9)
        // process. Without marking this thread as container file IO, the
        // File.exists()/File() anti-detection hooks make exists() return false
        // here, every guest-side read sees "no state" and the guest silently
        // falls back to the device timezone (and the TimeZone.getDefault() spoof
        // hook, which also calls resolvedTimeZoneId(), stays a no-op).
                CoreHooks.isContainerFileIo.set(true)
        return try {
            val file = stateFile(context)
            if (!file.exists()) return null
            val json = JSONObject(file.readText())
            State(
                epoch = json.getLong("epoch"),
                enabled = json.optBoolean("enabled", false),
                timezoneId = if (json.isNull("timezoneId")) null else json.optString("timezoneId")
            )
        } catch (e: Exception) {
            RenjanaLog.w(TAG, "Could not read VPN timezone state: ${e.message}")
            null
        } finally {
            CoreHooks.isContainerFileIo.set(previous)
        }
    }

    /** Writes the state atomically (temp file + rename) so guest processes never see a partial write. */
    private fun writeState(context: Context, epoch: Long, enabled: Boolean, timezoneId: String?): Boolean {
        val previous = CoreHooks.isContainerFileIo.get()
        // Same cloak concern as readState(): the temp file + rename dance must
        // not be redirected/hidden by the anti-detection File hooks when this
        // runs inside a guest process.
        CoreHooks.isContainerFileIo.set(true)
        return try {
            val target = stateFile(context)
            val temp = File(target.parentFile, "${target.name}.tmp")
            val json = JSONObject()
                .put("epoch", epoch)
                .put("enabled", enabled)
                .put("timezoneId", timezoneId ?: JSONObject.NULL)
            temp.writeText(json.toString())
            if (!temp.renameTo(target)) {
                temp.delete()
                false
            } else {
                true
            }
        } catch (e: Exception) {
            RenjanaLog.e(TAG, "Could not write VPN timezone state: ${e.message}")
            false
        } finally {
            CoreHooks.isContainerFileIo.set(previous)
        }
    }

    /** Writes the state atomically (temp file + rename) so guest processes never see a partial write. */
    private fun writeState(context: Context, epoch: Long, enabled: Boolean, timezoneId: String?): Boolean {
        val previous = CoreHooks.isContainerFileIo.get()
        // Same cloak concern as readState(): the temp file + rename dance must
        // not be redirected/hidden by the anti-detection File hooks when this
        // runs inside a guest process.
        CoreHooks.isContainerFileIo.set(true)
        try {
            val target = stateFile(context)
            val temp = File(target.parentFile, "${target.name}.tmp")
            val json = JSONObject()
                .put("epoch", epoch)
                .put("enabled", enabled)
                .put("timezoneId", timezoneId ?: JSONObject.NULL)
            temp.writeText(json.toString())
            if (!temp.renameTo(target)) {
                temp.delete()
                false
            } else {
                true
            }
        } catch (e: Exception) {
            RenjanaLog.e(TAG, "Could not write VPN timezone state: ${e.message}")
            false
        } finally {
            CoreHooks.isContainerFileIo.set(previous)
        }
    }

    private fun isMainProcess(context: Context): Boolean = try {
        Application.getProcessName() == context.packageName
    } catch (_: Throwable) {
        true
    }

    /** Reads the toggle from the SharedPreferences used by pre-file-state builds. */
    private fun migrateEnabledFromLegacyPrefs(app: Context): Boolean = try {
        app.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(LEGACY_KEY_ENABLED, false)
    } catch (_: Throwable) {
        false
    }
}
