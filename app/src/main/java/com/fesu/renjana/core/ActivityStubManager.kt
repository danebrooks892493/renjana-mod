package com.fesu.renjana.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.fesu.renjana.models.Instance
import com.fesu.renjana.utils.RenjanaLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * ActivityStubManager - Manages the pool of stub Activities and routes guest
 * Activity launches to appropriate stubs.
 *
 * Design:
 * - 10 stub Activities (StubActivity_0..StubActivity_9) are pre-registered in the manifest.
 * - Each stub is either FREE or OCCUPIED (bound to a guest Activity in a specific instance).
 * - When a guest wants to start a new Activity, we allocate a free stub and build an
 *   Intent targeting that stub with guest class info in extras.
 * - When a stub is destroyed, it is released back to the pool.
 *
 * Per-instance stack isolation:
 * - Each virtual instance maintains its own [ActivityStackEntry] list, tracking which
 *   stubs are used and what guest classes they host.
 * - Launch modes (standard, singleTop, singleTask, singleInstance) are enforced by
 *   inspecting the stack and either creating a new entry, reusing the top, or clearing
 *   back to an existing entry.
 */
object ActivityStubManager {

    private const val TAG = "ActivityStubManager"
    private const val TOTAL_STUBS = 10
    private const val STUB_PACKAGE = "com.fesu.renjana"

    // ─── Stub pool state ───────────────────────────────────

    /** Free stub indices available for allocation */
    private val freeStubs = ConcurrentLinkedDeque<Int>()

    /** Occupied stubs: stubIndex → StubRecord */
    private val occupiedStubs = ConcurrentHashMap<Int, StubRecord>()

    // ─── Per-instance stacks ───────────────────────────────

    /** instanceId → ordered stack of activity entries (top = last) */
    private val instanceStacks = ConcurrentHashMap<String, MutableList<ActivityStackEntry>>()

    // ─── Request code mapping for startActivityForResult ────

    /** "instanceId:stubIndex:stubRequestCode" → original guest request code */
    private val requestCodeMap = ConcurrentHashMap<String, Int>()

    /** stubIndex → allocation timestamp, guarding slots whose process is still starting. */
    private val allocationTimes = ConcurrentHashMap<Int, Long>()

    /**
     * How long a freshly-allocated slot is kept occupied even if its process has not
     * appeared in the process list yet — a just-started :pN process is briefly
     * invisible to ActivityManager, and handing its slot to a second launch would
     * put two guests in one process.
     */
    private const val ALLOCATION_GRACE_MS = 10_000L

    // ─── Instance cache (avoids runBlocking on main thread) ──

    /**
     * In-memory cache of recently-launched [Instance] objects, keyed by instance ID.
     *
     * Populated by [InstanceLauncher.launchInstance] right before it starts the
     * StubActivity, so that [StubActivity.attachBaseContext] / [onCreate] can resolve
     * the instance's `dataPath` / `packageName` synchronously without a `runBlocking`
     * database lookup on the main thread (which would risk an ANR).
     */
    private val instanceCache = ConcurrentHashMap<String, Instance>()

    /**
     * Cache [instance] so a subsequently-launched [StubActivity] can resolve it
     * without touching the database. Idempotent; safe to call repeatedly.
     */
    fun cacheInstance(instance: Instance) {
        instanceCache[instance.id] = instance
    }

    /**
     * @return the cached [Instance] for [instanceId], or `null` if not cached
     *         (e.g. process was restarted and the stub is being recreated).
     */
    fun getCachedInstance(instanceId: String): Instance? = instanceCache[instanceId]

    /**
     * @return the cached `dataPath` for [instanceId], or `null` if not cached.
     *         Convenience wrapper over [getCachedInstance] for [StubActivity.attachBaseContext].
     */
    fun getDataPathForInstance(instanceId: String): String? = instanceCache[instanceId]?.dataPath

    /**
     * Remove [instanceId] from the instance cache. Call when an instance is stopped
     * to avoid holding stale references.
     */
    fun clearInstanceCache(instanceId: String) {
        instanceCache.remove(instanceId)
    }

    // ─── StubActivity component name cache ──────────────────

    private val stubComponentNames = Array(TOTAL_STUBS) { i ->
        ComponentName(STUB_PACKAGE, "$STUB_PACKAGE.core.StubActivity_$i")
    }

    init {
        // All stubs start free
        for (i in 0 until TOTAL_STUBS) {
            freeStubs.addLast(i)
        }
    }

    // ──────────────────────────────────────────────
    // Public API: allocate & route
    // ──────────────────────────────────────────────

    /**
     * Build an Intent that launches a stub Activity for the given guest Activity.
     *
     * @param context        host Context used to start the Activity
     * @param instanceId     virtual container instance ID
     * @param guestClass     fully-qualified guest Activity class name
     * @param guestIntent    original Intent the guest wanted to send (extras, data, etc.)
     * @param apkPath        path to the guest APK
     * @param launchMode     one of [LAUNCH_STANDARD], [LAUNCH_SINGLE_TOP],
     *                       [LAUNCH_SINGLE_TASK], [LAUNCH_SINGLE_INSTANCE]
     * @return Intent targeting the allocated stub, or null if no stubs available
     */
    fun buildStubIntent(
        context: Context,
        instanceId: String,
        guestClass: String,
        guestIntent: Intent?,
        apkPath: String,
        launchMode: Int = LAUNCH_STANDARD,
        instance: Instance? = null,
        targetPackageName: String? = null,
        targetAppName: String? = null
    ): Intent? {
        val resolvedInstance = instance ?: getCachedInstance(instanceId)
        val effectivePackage = targetPackageName?.ifBlank { null }
            ?: resolvedInstance?.packageName.orEmpty()
        val effectiveAppName = targetAppName?.ifBlank { null }
            ?: resolvedInstance?.appName.orEmpty()

        val stackKey = stackKey(instanceId, effectivePackage)

        // Handle launch modes by inspecting the app-specific instance stack
        when (launchMode) {
            LAUNCH_SINGLE_TOP -> {
                val top = peekTop(stackKey)
                if (top != null && top.guestClassName == guestClass) {
                    // Reuse existing stub — deliver via onNewIntent
                    return buildReDeliveryIntent(top.stubIndex, guestIntent)
                }
            }
            LAUNCH_SINGLE_TASK, LAUNCH_SINGLE_INSTANCE -> {
                val existing = findInStack(stackKey, guestClass)
                if (existing != null) {
                    if (launchMode == LAUNCH_SINGLE_TASK) {
                        // Clear everything above this entry
                        clearAbove(stackKey, existing.stubIndex)
                    }
                    return buildReDeliveryIntent(existing.stubIndex, guestIntent)
                }
            }
        }

        // Standard or no existing entry found — allocate a new stub
        val stubIndex = allocateStub() ?: run {
            RenjanaLog.e(TAG, "No free stubs available for $guestClass in instance $instanceId (app=$effectivePackage)")
            return null
        }

        val intent = Intent().apply {
            component = stubComponentNames[stubIndex]
            putExtra(StubActivity.EXTRA_INSTANCE_ID, instanceId)
            putExtra(StubActivity.EXTRA_GUEST_ACTIVITY_CLASS, guestClass)
            putExtra(StubActivity.EXTRA_APK_PATH, apkPath)
            putExtra(StubActivity.EXTRA_STUB_INDEX, stubIndex)
            putExtra(StubActivity.EXTRA_LAUNCH_MODE, launchMode)
            putExtra(StubActivity.EXTRA_PACKAGE_NAME, effectivePackage)
            putExtra(StubActivity.EXTRA_APP_NAME, effectiveAppName)

            if (resolvedInstance != null) {
                putExtra(StubActivity.EXTRA_DATA_PATH, resolvedInstance.dataPath)
                if (resolvedInstance.accountId != null) {
                    putExtra(StubActivity.EXTRA_ACCOUNT_ID, resolvedInstance.accountId)
                }
                putExtra(StubActivity.EXTRA_ENABLE_GMS, resolvedInstance.config.enableGms)
                putExtra(StubActivity.EXTRA_ENABLE_FINGERPRINT, resolvedInstance.config.enableFingerprint)
                putExtra(StubActivity.EXTRA_SPOOF_SIGNATURE, resolvedInstance.config.spoofSignature)
                putExtra(StubActivity.EXTRA_ENABLE_ANTI_DETECTION, resolvedInstance.config.enableAntiDetection)
            }

            if (guestIntent != null) {
                putExtra(StubActivity.EXTRA_GUEST_ORIGINAL_INTENT, guestIntent)
            }
            // Flags for proper task behavior
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        // Push onto the app-specific instance stack
        pushToStack(stackKey, ActivityStackEntry(
            stubIndex = stubIndex,
            guestClassName = guestClass,
            launchMode = launchMode
        ))

        RenjanaLog.i(TAG, "Allocated StubActivity_$stubIndex for $guestClass (instance=$instanceId, app=$effectivePackage, mode=$launchMode)")
        return intent
    }

    /**
     * Allocate a free stub index. Returns null if all stubs are occupied.
     */
        fun allocateStub(): Int? {
        reconcileWithRunningProcesses()
        // All stubs share ONE process (:guest), so process liveness cannot tell slots
        // apart. The source of truth is (a) the per-instance activity stacks and
        // (b) slots occupied by LIVE StubActivity instances in THIS process
        // (onStubOccupied/onStubReleased). (b) matters in the guest process, where
        // stacks are empty but a live splash stub already owns its slot — the old
        // code handed that same slot out again, so the redirected activity shared
        // the splash's task/token and the guest's finish() killed both.
        val busy = (instanceStacks.values.flatten().map { it.stubIndex } + occupiedStubs.keys).toSet()
        val index = (0 until TOTAL_STUBS).firstOrNull { it !in busy }
        if (index != null) {
            freeStubs.remove(index)
            allocationTimes[index] = System.currentTimeMillis()
            RenjanaLog.d(TAG, "Allocated stub #$index (${TOTAL_STUBS - busy.size - 1} remaining)")
        }
        return index
    }

    /**
     * Release a slot from the MAIN process. onStubReleased() runs in the guest process,
     * so its stack edits never reach the allocator here.
     */
    fun releaseStubFromMain(instanceId: String, stubIndex: Int) {
        if (stubIndex < 0 || stubIndex >= TOTAL_STUBS) return
        occupiedStubs.remove(stubIndex)
        allocationTimes.remove(stubIndex)
        removeFromStack(instanceId, stubIndex)
        clearRequestCodes(instanceId, stubIndex)
        if (!freeStubs.contains(stubIndex)) freeStubs.addLast(stubIndex)
        RenjanaLog.d(TAG, "Stub #$stubIndex released from main process (instance=$instanceId)")
    }

    /**
     * Cross-process slot reconciliation.
     *
     * Every stub lives in its own process (:p0..:p9), but this singleton's state is
     * per-process: allocation happens in the main process while release happens in
     * the stub's process, so the main process's free list drifts and eventually
     * reports "no free stubs" forever. The source of truth is the OS itself — a
     * slot is occupied exactly when its process is alive — so refresh the free list
     * from ActivityManager before each allocation.
     *
     * Slots allocated within [ALLOCATION_GRACE_MS] are never freed here even when
     * their process is not yet listed: a spawning process is briefly invisible to
     * ActivityManager, and reusing its slot would land two guests in one process.
     */
    private fun reconcileWithRunningProcesses() {
        val app = try {
            com.fesu.renjana.RenjanaApplication.get()
        } catch (_: Throwable) { return }

        val runningProcessNames = try {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            am?.runningAppProcesses?.map { it.processName }?.toSet()
        } catch (_: Throwable) { null } ?: return

        val now = System.currentTimeMillis()
                // Every stub lives in :guest now. If that process is gone, nothing is occupied.
        if (runningProcessNames.none { it.endsWith(":guest") }) {
            occupiedStubs.clear()
            instanceStacks.clear()
            allocationTimes.clear()
            freeStubs.clear()
            for (i in 0 until TOTAL_STUBS) freeStubs.addLast(i)
            return
        }

        // Slots occupied by live StubActivity instances in this process are busy
        // even without a stack entry yet. NEVER remove occupiedStubs here: in the
        // guest process the stacks are empty and the old cleanup wiped the live
        // splash stub's record right before allocating its slot a second time.
        val busy = (instanceStacks.values.flatten().map { it.stubIndex } + occupiedStubs.keys).toSet()
        for (i in 0 until TOTAL_STUBS) {
            if (i in busy) {
                freeStubs.remove(i)
            } else {
                allocationTimes.remove(i)
                if (!freeStubs.contains(i)) freeStubs.addLast(i)
            }
        }
    }
    /**
     * Check how many free stubs remain.
     */
    fun freeStubCount(): Int = freeStubs.size

    /** Public component name for a stub slot (used by AppRuntimeRegistry.openApp). */
    fun stubComponentFor(stubIndex: Int): ComponentName =
        stubComponentNames[stubIndex.coerceIn(0, TOTAL_STUBS - 1)]

    // ──────────────────────────────────────────────
    // Called by StubActivity lifecycle
    // ──────────────────────────────────────────────

    /**
     * Called when a StubActivity's onCreate completes successfully.
     */
    fun onStubOccupied(instanceId: String, stubIndex: Int, guestClassName: String) {
        occupiedStubs[stubIndex] = StubRecord(
            instanceId = instanceId,
            guestClassName = guestClassName,
            stubIndex = stubIndex
        )
        RenjanaLog.d(TAG, "Stub #$stubIndex occupied by $guestClassName (instance=$instanceId)")
    }

    /**
     * Called when a StubActivity resumes.
     */
    fun onStubResumed(instanceId: String, stubIndex: Int) {
        RenjanaLog.v(TAG, "Stub #$stubIndex resumed (instance=$instanceId)")
    }

    /**
     * Called when a StubActivity is destroyed.
     */
    fun onStubReleased(instanceId: String, stubIndex: Int, guestClassName: String) {
        occupiedStubs.remove(stubIndex)
        if (!freeStubs.contains(stubIndex)) {
            freeStubs.addLast(stubIndex)
        }
        removeFromStack(instanceId, stubIndex)
        clearRequestCodes(instanceId, stubIndex)
        RenjanaLog.d(TAG, "Stub #$stubIndex released ($guestClassName, instance=$instanceId, ${freeStubs.size} free)")
    }

    private fun stackKey(instanceId: String, packageName: String? = null): String {
        return if (!packageName.isNullOrBlank()) "$instanceId:$packageName" else instanceId
    }

    /**
     * Release all stubs assigned to an instance and clear its cache.
     */
    fun releaseAllStubsForInstance(instanceId: String) {
        val occupiedCopy = HashMap(occupiedStubs)
        for ((index, record) in occupiedCopy) {
            if (record.instanceId == instanceId) {
                onStubReleased(instanceId, index, record.guestClassName)
            }
        }
        val matchingKeys = instanceStacks.keys.filter { it == instanceId || it.startsWith("$instanceId:") }
        for (key in matchingKeys) {
            instanceStacks.remove(key)
        }
        clearInstanceCache(instanceId)
        RenjanaLog.i(TAG, "All stubs and cache released for instance $instanceId")
    }

    // ──────────────────────────────────────────────
    // Activity result code management
    // ──────────────────────────────────────────────

    /**
     * Register a mapping from the stub's request code to the guest's original request code.
     * Called before startActivityForResult is invoked on the stub.
     *
     * @param instanceId    the virtual instance
     * @param stubIndex     which stub is initiating the launch
     * @param guestRequestCode the request code the guest Activity used
     * @param guestIntent   the intent being launched (for debugging)
     */
    fun registerRequestCode(instanceId: String, stubIndex: Int, guestRequestCode: Int, guestIntent: Intent) {
        // Use the guest's request code directly as the stub's request code
        // (simple 1:1 mapping; if collisions are needed, encode them)
        val key = requestCodeKey(instanceId, stubIndex, guestRequestCode)
        requestCodeMap[key] = guestRequestCode
        RenjanaLog.d(TAG, "Registered request code $guestRequestCode for stub[$stubIndex] in $instanceId")
    }

    /**
     * Resolve the guest's original request code from the stub's result callback.
     */
    fun resolveRequestCode(instanceId: String, stubIndex: Int, stubRequestCode: Int): Int {
        val key = requestCodeKey(instanceId, stubIndex, stubRequestCode)
        return requestCodeMap.remove(key) ?: stubRequestCode
    }

    private fun clearRequestCodes(instanceId: String, stubIndex: Int) {
        val prefix = "$instanceId:$stubIndex:"
        requestCodeMap.keys.removeAll { it.startsWith(prefix) }
    }

    private fun requestCodeKey(instanceId: String, stubIndex: Int, requestCode: Int): String {
        return "$instanceId:$stubIndex:$requestCode"
    }

    // ──────────────────────────────────────────────
    // Per-instance/app stack operations
    // ──────────────────────────────────────────────

    private fun getOrCreateStack(key: String): MutableList<ActivityStackEntry> {
        return instanceStacks.getOrPut(key) { mutableListOf() }
    }

    private fun pushToStack(key: String, entry: ActivityStackEntry) {
        synchronized(this) {
            getOrCreateStack(key).add(entry)
        }
    }

    private fun peekTop(key: String): ActivityStackEntry? {
        synchronized(this) {
            val stack = instanceStacks[key] ?: return null
            return stack.lastOrNull()
        }
    }

    private fun findInStack(key: String, guestClass: String): ActivityStackEntry? {
        synchronized(this) {
            val stack = instanceStacks[key] ?: return null
            return stack.find { it.guestClassName == guestClass }
        }
    }

    private fun removeFromStack(instanceId: String, stubIndex: Int) {
        synchronized(this) {
            val keysToRemove = mutableListOf<String>()
            for ((key, stack) in instanceStacks) {
                if (key == instanceId || key.startsWith("$instanceId:")) {
                    stack.removeAll { it.stubIndex == stubIndex }
                    if (stack.isEmpty()) {
                        keysToRemove.add(key)
                    }
                }
            }
            for (key in keysToRemove) {
                instanceStacks.remove(key)
            }
        }
    }

    private fun clearAbove(key: String, stubIndex: Int) {
        synchronized(this) {
            val stack = instanceStacks[key] ?: return
            val targetPos = stack.indexOfFirst { it.stubIndex == stubIndex }
            if (targetPos >= 0 && targetPos < stack.size - 1) {
                val toRemove = stack.subList(targetPos + 1, stack.size).toList()
                for (entry in toRemove) {
                    // Release the stubs that are above the target
                    val occupied = occupiedStubs.remove(entry.stubIndex)
                    if (occupied != null) {
                        freeStubs.addLast(entry.stubIndex)
                    }
                }
                stack.subList(targetPos + 1, stack.size).clear()
            }
        }
    }

    /**
     * Get a snapshot of the activity stack for a given instance/app (for debugging).
     */
    fun getStackSnapshot(instanceId: String, packageName: String? = null): List<ActivityStackEntry> {
        val key = stackKey(instanceId, packageName)
        synchronized(this) {
            return instanceStacks[key]?.toList() ?: emptyList()
        }
    }

    /**
     * Clear all state for a given instance. Called when a virtual instance is stopped.
     */
    fun clearInstance(instanceId: String) {
        synchronized(this) {
            val matchingKeys = instanceStacks.keys.filter { it == instanceId || it.startsWith("$instanceId:") }
            var totalCleared = 0
            for (key in matchingKeys) {
                val stack = instanceStacks.remove(key) ?: continue
                totalCleared += stack.size
                for (entry in stack) {
                    occupiedStubs.remove(entry.stubIndex)
                    freeStubs.addLast(entry.stubIndex)
                    clearRequestCodes(instanceId, entry.stubIndex)
                }
            }
            RenjanaLog.i(TAG, "Cleared all stubs for instance $instanceId ($totalCleared entries)")
        }
    }

    /**
     * Reset all state. Called on application shutdown.
     */
    fun reset() {
        synchronized(this) {
            occupiedStubs.clear()
            instanceStacks.clear()
            requestCodeMap.clear()
            allocationTimes.clear()
            freeStubs.clear()
            for (i in 0 until TOTAL_STUBS) {
                freeStubs.addLast(i)
            }
            RenjanaLog.i(TAG, "ActivityStubManager reset")
        }
    }

    // ──────────────────────────────────────────────
    // Re-delivery intent for singleTop/singleTask
    // ──────────────────────────────────────────────

    private fun buildReDeliveryIntent(stubIndex: Int, guestIntent: Intent?): Intent {
        return Intent().apply {
            component = stubComponentNames[stubIndex]
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (guestIntent != null) {
                putExtra(StubActivity.EXTRA_GUEST_ORIGINAL_INTENT, guestIntent)
            }
        }
    }

    // ──────────────────────────────────────────────
    // Launch mode constants
    // ──────────────────────────────────────────────

    const val LAUNCH_STANDARD = 0
    const val LAUNCH_SINGLE_TOP = 1
    const val LAUNCH_SINGLE_TASK = 2
    const val LAUNCH_SINGLE_INSTANCE = 3

    // ──────────────────────────────────────────────
    // Data classes
    // ──────────────────────────────────────────────

    /**
     * Record of an occupied stub.
     */
    data class StubRecord(
        val instanceId: String,
        val guestClassName: String,
        val stubIndex: Int
    )

    /**
     * Entry in a per-instance Activity stack.
     */
    data class ActivityStackEntry(
        val stubIndex: Int,
        val guestClassName: String,
        val launchMode: Int
    )
}
