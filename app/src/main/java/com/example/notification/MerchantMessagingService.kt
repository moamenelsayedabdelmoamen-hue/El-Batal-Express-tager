package com.example.notification

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.firestore
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.google.firebase.messaging.messaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.tasks.await

/**
 * Handles Firebase Cloud Messaging tokens and subscription/order push notifications
 * for the Merchant App.
 * Notification receipt triggers immediate server verification via `subscriptionRefreshSignals`;
 * notifications are NEVER treated as an authoritative state source on their own.
 */
class MerchantMessagingService : FirebaseMessagingService() {

    private val serviceExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
        Log.w(TAG, "Unhandled error in MerchantMessagingService coroutine: ${throwable.message}")
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + serviceExceptionHandler)

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        if (isTokenDetachmentInProgress) {
            Log.d(TAG, "Ignoring token refresh while the outgoing merchant session is being detached")
            return
        }
        Log.d(TAG, "FCM token refreshed")
        if (token.isNotBlank()) {
            clearHardRegistrationFailure()
            lastKnownToken = token
        }
        serviceScope.launch {
            persistTokenForCurrentMerchant(token)
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        val type = data["type"].orEmpty().ifBlank { data["eventType"].orEmpty() }
        val normalizedType = type.uppercase(java.util.Locale.ROOT)
        val orderId = data["orderId"] ?: data["order_id"]
        val title = message.notification?.title
            ?: data["title"]
            ?: when {
                normalizedType.startsWith("SUBSCRIPTION_") -> when (normalizedType) {
                    "SUBSCRIPTION_ACTIVATED" -> "تم تفعيل اشتراكك"
                    "SUBSCRIPTION_PLAN_CHANGED" -> "تم تحديث باقتك"
                    "SUBSCRIPTION_SUSPENDED" -> "تم إيقاف الاشتراك"
                    "SUBSCRIPTION_REJECTED" -> "تم رفض طلب الاشتراك"
                    "SUBSCRIPTION_RESUBMISSION_REQUIRED" -> "مطلوب إعادة إرسال الإيصال"
                    "SUBSCRIPTION_EXPIRED" -> "انتهت صلاحية اشتراكك"
                    "SUBSCRIPTION_RENEWED" -> "تم تجديد اشتراكك"
                    "SUBSCRIPTION_REACTIVATED" -> "تمت إعادة تفعيل اشتراكك"
                    "SUBSCRIPTION_CANCELLED" -> "تم إلغاء اشتراكك"
                    "SUBSCRIPTION_EXPIRING_SOON" -> "تنبيه قرب انتهاء الاشتراك"
                    else -> "تحديث على اشتراكك"
                }
                normalizedType.contains("RECEIPT") -> "تم استلام إيصال جديد"
                normalizedType.contains("CAPTAIN") && normalizedType.contains("ACCEPT") -> "الكابتن قبل الطلب"
                normalizedType.contains("CAPTAIN") -> "تحديث من الكابتن"
                normalizedType.contains("ORDER") -> "تحديث على طلبك"
                else -> "تنبيه جديد من البطل إكسبريس"
            }
        val body = message.notification?.body
            ?: data["body"]
            ?: data["message"]
            ?: "افتح التطبيق لمتابعة آخر التحديثات."

        val dedupeValue = data["dedupeKey"] ?: data["eventId"] ?: data["notificationId"] ?: orderId ?: type
        NotificationHelper.showRemoteEventNotification(
            context = applicationContext,
            type = type,
            title = title,
            body = body,
            notificationId = dedupeValue.hashCode(),
            orderId = orderId,
            inboxNotificationId = data["notificationId"],
            imageUrl = message.notification?.imageUrl?.toString() ?: data["imageUrl"]
        )

        if (normalizedType.startsWith("SUBSCRIPTION_")) {
            _subscriptionRefreshSignals.tryEmit(normalizedType)
        }
    }

    companion object {
        private const val TAG = "MerchantMessaging"
        private const val PREFS_NAME = "merchant_fcm_state"
        private const val KEY_HARD_FAILURE_UNTIL_MS = "hard_failure_cooldown_until_ms"
        private const val HARD_FAILURE_COOLDOWN_MS = 12L * 60L * 60L * 1000L // 12 hours

        private val _subscriptionRefreshSignals = MutableSharedFlow<String>(extraBufferCapacity = 16)
        val subscriptionRefreshSignals: SharedFlow<String> = _subscriptionRefreshSignals.asSharedFlow()

        private val tokenSyncMutex = kotlinx.coroutines.sync.Mutex()

        @Volatile
        private var appContext: android.content.Context? = null

        @Volatile
        private var fcmRegistrationHardFailed: Boolean = false

        @Volatile
        private var fcmHardFailureCooldownUntilMs: Long = 0L

        @Volatile
        private var isTokenDetachmentInProgress: Boolean = false

        @Volatile
        private var lastDetachedMerchantUid: String? = null

        @Volatile
        private var lastSyncedUid: String? = null

        @Volatile
        private var lastKnownToken: String? = null

        /**
         * Restores any persisted hard-failure cooldown (e.g. after TOO_MANY_REGISTRATIONS)
         * so cold restarts do not repeatedly re-enable Play Services FCM retries.
         */
        fun initializeCooldownStore(context: android.content.Context) {
            val safeCtx = context.applicationContext ?: context
            appContext = safeCtx
            val storedUntil = runCatching {
                safeCtx.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
                    .getLong(KEY_HARD_FAILURE_UNTIL_MS, 0L)
            }.getOrDefault(0L)
            val now = System.currentTimeMillis()
            if (storedUntil > now) {
                fcmHardFailureCooldownUntilMs = storedUntil
                fcmRegistrationHardFailed = true
                runCatching { Firebase.messaging.isAutoInitEnabled = false }
            } else if (storedUntil != 0L) {
                clearHardRegistrationFailure()
            }
        }

        internal fun isRegistrationHardFailedActive(nowMs: Long = System.currentTimeMillis()): Boolean {
            if (!fcmRegistrationHardFailed) return false
            val until = fcmHardFailureCooldownUntilMs
            if (until > 0L && nowMs >= until) {
                clearHardRegistrationFailure()
                return false
            }
            return true
        }

        private fun markHardRegistrationFailure(nowMs: Long = System.currentTimeMillis()) {
            val until = nowMs + HARD_FAILURE_COOLDOWN_MS
            fcmRegistrationHardFailed = true
            fcmHardFailureCooldownUntilMs = until
            runCatching { Firebase.messaging.isAutoInitEnabled = false }
            runCatching {
                appContext?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
                    ?.edit()
                    ?.putLong(KEY_HARD_FAILURE_UNTIL_MS, until)
                    ?.apply()
            }
        }

        private fun clearHardRegistrationFailure() {
            fcmRegistrationHardFailed = false
            fcmHardFailureCooldownUntilMs = 0L
            runCatching {
                appContext?.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
                    ?.edit()
                    ?.remove(KEY_HARD_FAILURE_UNTIL_MS)
                    ?.apply()
            }
        }

        internal fun shouldEnableAutoInitForSession(nowMs: Long = System.currentTimeMillis()): Boolean {
            return !isRegistrationHardFailedActive(nowMs)
        }

        internal fun markHardRegistrationFailureForTests(nowMs: Long = System.currentTimeMillis()) {
            markHardRegistrationFailure(nowMs)
        }

        internal fun isHardRegistrationFailure(throwable: Throwable?): Boolean {
            var current = throwable
            while (current != null) {
                val msg = current.message.orEmpty()
                if (
                    msg.contains("TOO_MANY_REGISTRATIONS", ignoreCase = true) ||
                    msg.contains("MISSING_INSTANCEID_SERVICE", ignoreCase = true) ||
                    msg.contains("INVALID_SENDER", ignoreCase = true)
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }

        internal fun resetSyncStateForTests() {
            fcmRegistrationHardFailed = false
            fcmHardFailureCooldownUntilMs = 0L
            lastSyncedUid = null
            lastKnownToken = null
            lastDetachedMerchantUid = null
            isTokenDetachmentInProgress = false
            appContext = null
        }

        /**
         * Called only after a fresh, verified merchant session has been established.
         * Re-enables FCM only when the device is not in a hard registration failure cooldown.
         */
        fun onMerchantSessionStarted(uid: String) {
            val cleanUid = uid.trim()
            val user = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return
            if (cleanUid.isBlank() || user.uid != cleanUid || !user.isEmailVerified) return
            lastDetachedMerchantUid = null
            lastSyncedUid = null
            if (!shouldEnableAutoInitForSession()) {
                runCatching { Firebase.messaging.isAutoInitEnabled = false }
                return
            }
            runCatching { Firebase.messaging.isAutoInitEnabled = true }
        }

        suspend fun syncCurrentFcmTokenForMerchant(uid: String) {
            val cleanUid = uid.trim()
            if (cleanUid.isBlank() || isRegistrationHardFailedActive()) return

            tokenSyncMutex.lock()
            try {
                if (
                    isRegistrationHardFailedActive() ||
                    isTokenDetachmentInProgress ||
                    lastDetachedMerchantUid == cleanUid
                ) return
                val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return
                if (authUser.uid != cleanUid || !authUser.isEmailVerified) return
                // Avoid hammering FirebaseInstanceId on every screen transition / listener re-attach.
                if (lastSyncedUid == cleanUid && !lastKnownToken.isNullOrBlank()) {
                    return
                }

                // Re-enable token generation only after a new verified merchant session is active.
                runCatching { Firebase.messaging.isAutoInitEnabled = true }
                val token = try {
                    Firebase.messaging.token.await()
                } catch (e: Exception) {
                    if (isHardRegistrationFailure(e)) {
                        markHardRegistrationFailure()
                        Log.w(
                            TAG,
                            "FCM registration hit hard device limit (TOO_MANY_REGISTRATIONS); disabling retries for 12h cooldown. Firestore real-time sync remains active."
                        )
                    } else {
                        Log.w(TAG, "Failed to sync current FCM token: ${e.message}")
                    }
                    return
                }

                if (token.isNotBlank()) {
                    lastKnownToken = token
                    runCatching { Firebase.messaging.isAutoInitEnabled = true }
                    persistToken(cleanUid, token)
                    lastSyncedUid = cleanUid
                }
            } finally {
                tokenSyncMutex.unlock()
            }
        }

        /**
         * Detaches this installation's token from the merchant before logout so the next
         * signed-in account cannot receive the previous merchant's notifications.
         */
        suspend fun clearCurrentFcmTokenForMerchant(uid: String) {
            val cleanUid = uid.trim()
            if (cleanUid.isBlank()) return

            // Serialize cleanup with every in-flight token read/write for this installation.
            tokenSyncMutex.lock()
            try {
                val cachedToken = lastKnownToken
                lastDetachedMerchantUid = cleanUid
                lastSyncedUid = null
                if (isRegistrationHardFailedActive() && cachedToken.isNullOrBlank()) {
                    return
                }
                isTokenDetachmentInProgress = true
                var resolvedToken = cachedToken
                try {
                kotlinx.coroutines.withTimeout(5_000L) {
                    if (resolvedToken.isNullOrBlank() && !isRegistrationHardFailedActive()) {
                        resolvedToken = Firebase.messaging.token.await()
                    }
                    if (!resolvedToken.isNullOrBlank()) {
                        val merchantRef = Firebase.firestore.collection("merchants").document(cleanUid)
                        val snapshot = merchantRef.get().await()
                        if (snapshot.exists() && snapshot.getString("fcmToken") == resolvedToken) {
                            merchantRef.update(
                                mapOf(
                                    "fcmToken" to FieldValue.delete(),
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            ).await()
                        }
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                if (ce !is kotlinx.coroutines.TimeoutCancellationException) throw ce
                Log.w(TAG, "Timed out detaching merchant FCM token; continuing sign-out.")
            } catch (e: Exception) {
                if (isHardRegistrationFailure(e)) {
                    markHardRegistrationFailure()
                }
                Log.w(TAG, "Failed to detach merchant FCM token: ${e.message}")
            } finally {
                lastKnownToken = null
                // Do not auto-register a replacement token for the outgoing merchant between cleanup and Auth sign-out.
                runCatching { Firebase.messaging.isAutoInitEnabled = false }
                if (!isRegistrationHardFailedActive() && !resolvedToken.isNullOrBlank()) {
                    try {
                        kotlinx.coroutines.withTimeout(3_000L) { Firebase.messaging.deleteToken().await() }
                    } catch (e: Exception) {
                        if (isHardRegistrationFailure(e)) {
                            markHardRegistrationFailure()
                        }
                        Log.w(TAG, "Failed to delete local FCM token: ${e.message}")
                    }
                }
                    isTokenDetachmentInProgress = false
                }
            } finally {
                tokenSyncMutex.unlock()
            }
        }

        private suspend fun persistTokenForCurrentMerchant(token: String) {
            if (token.isBlank()) return
            tokenSyncMutex.lock()
            try {
                if (isTokenDetachmentInProgress) return
                val user = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return
                if (!user.isEmailVerified || lastDetachedMerchantUid == user.uid) return
                persistToken(user.uid, token)
                lastSyncedUid = user.uid
            } finally {
                tokenSyncMutex.unlock()
            }
        }

        private suspend fun persistToken(uid: String, token: String) {
            try {
                val merchRef = Firebase.firestore.collection("merchants").document(uid)
                val snap = merchRef.get().await()
                if (!snap.exists() || snap.getString("accountType")?.trim()?.lowercase() != "merchant") {
                    return
                }
                val currentToken = snap.getString("fcmToken").orEmpty()
                if (currentToken == token) return
                merchRef.set(
                    mapOf(
                        "fcmToken" to token,
                        "updatedAt" to FieldValue.serverTimestamp()
                    ),
                    SetOptions.merge()
                ).await()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save FCM token to merchants/$uid: ${e.message}")
            }
        }
    }
}
