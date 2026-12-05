package com.example.db

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Coordinates authoritative server subscription verification calls per merchant UID so concurrent
 * triggers (startup listener, ON_RESUME, FCM signal, network reconnect, manual refresh) never run
 * overlapping `fetchAuthoritativeSubscription` executions for the same merchant.
 *
 * - Automatic triggers while an execution is already in-flight for the same UID are coalesced.
 * - Explicit manual refreshes (`forceManual = true`) while an execution is in-flight queue at most
 *   one immediate follow-up execution once the current run finishes, ensuring manual retry always
 *   fetches fresh server state without running concurrently.
 */
internal class SubscriptionRefreshCoordinator {

    private val lock = Any()
    private var activeUid: String? = null
    private var activeJob: Job? = null
    private var pendingManualRefreshUid: String? = null

    fun isInFlight(uid: String? = null): Boolean = synchronized(lock) {
        val jobActive = activeJob?.isActive == true
        if (!jobActive) return@synchronized false
        uid == null || activeUid == uid
    }

    /**
     * Launches [block] if no verification is currently running for [uid].
     * Returns `true` if a new job was started immediately, or `false` if coalesced into an in-flight
     * verification (or queued as a single follow-up when [forceManual] is `true`).
     */
    fun launchOrCoalesce(
        scope: CoroutineScope,
        uid: String,
        forceManual: Boolean = false,
        block: suspend (targetUid: String) -> Unit
    ): Boolean {
        val cleanUid = uid.trim()
        if (cleanUid.isBlank()) return false

        var previousJobToCancel: Job? = null
        synchronized(lock) {
            val running = activeJob?.isActive == true
            if (running && activeUid == cleanUid) {
                if (forceManual) {
                    pendingManualRefreshUid = cleanUid
                }
                return false
            }
            if (running && activeUid != cleanUid) {
                previousJobToCancel = activeJob
                pendingManualRefreshUid = null
            }
            activeUid = cleanUid
            activeJob = scope.launch {
                runLoop(cleanUid, block)
            }
        }
        previousJobToCancel?.cancel()
        return true
    }

    private suspend fun runLoop(
        initialUid: String,
        block: suspend (targetUid: String) -> Unit
    ) {
        var currentUid: String? = initialUid
        while (currentUid != null) {
            try {
                block(currentUid)
            } finally {
                synchronized(lock) {
                    if (activeUid == currentUid) {
                        val queuedUid = pendingManualRefreshUid
                        if (queuedUid != null && queuedUid == currentUid) {
                            pendingManualRefreshUid = null
                            currentUid = queuedUid
                        } else {
                            activeUid = null
                            activeJob = null
                            pendingManualRefreshUid = null
                            currentUid = null
                        }
                    } else {
                        currentUid = null
                    }
                }
            }
        }
    }

    fun cancelAll() {
        val jobToCancel = synchronized(lock) {
            val job = activeJob
            activeJob = null
            activeUid = null
            pendingManualRefreshUid = null
            job
        }
        jobToCancel?.cancel()
    }
}
