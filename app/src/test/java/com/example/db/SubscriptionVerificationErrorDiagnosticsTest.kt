package com.example.db

import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.firebase.FirebaseException
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.functions.FirebaseFunctionsException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubscriptionVerificationErrorDiagnosticsTest {

    private fun newFunctionsException(
        message: String,
        code: FirebaseFunctionsException.Code,
        details: Any? = null
    ): FirebaseFunctionsException {
        val ctor = FirebaseFunctionsException::class.java.getDeclaredConstructor(
            String::class.java,
            FirebaseFunctionsException.Code::class.java,
            Any::class.java
        )
        ctor.isAccessible = true
        return ctor.newInstance(message, code, details)
    }

    private class FakeAuthVerifier(
        private var user: SubscriptionAuthState? = SubscriptionAuthState("merchant_uid_123", true),
        private val initialTokenResults: ArrayDeque<Result<Boolean>> = ArrayDeque(listOf(Result.success(true))),
        private val forcedTokenResults: ArrayDeque<Result<Boolean>> = ArrayDeque(listOf(Result.success(true))),
        private val reloadHandler: () -> Result<SubscriptionAuthState?> = { Result.success(user) }
    ) : SubscriptionAuthVerifier {
        var initialTokenCalls = 0
        var forcedTokenCalls = 0
        var reloadCalls = 0

        override fun currentUser(): SubscriptionAuthState? = user

        override suspend fun ensureValidIdToken(forceRefresh: Boolean): Result<Boolean> {
            return if (forceRefresh) {
                forcedTokenCalls++
                if (forcedTokenResults.size > 1) forcedTokenResults.removeFirst() else forcedTokenResults.first()
            } else {
                initialTokenCalls++
                if (initialTokenResults.size > 1) initialTokenResults.removeFirst() else initialTokenResults.first()
            }
        }

        override suspend fun reloadUser(): Result<SubscriptionAuthState?> {
            reloadCalls++
            val res = reloadHandler()
            res.onSuccess { reloaded -> user = reloaded }
            return res
        }
    }

    private class FakeFirestoreReader(
        private val canonicalHandler: (String) -> RawSubscriptionSnapshot? = { RawSubscriptionSnapshot(exists = false) },
        private val queryHandler: (String) -> List<RawSubscriptionSnapshot> = { emptyList() },
        private val merchantHandler: (String) -> SubscriptionMerchantServerResult = { SubscriptionMerchantServerResult(null, null) }
    ) : SubscriptionFirestoreReader {
        var canonicalCalls = 0
        var queryCalls = 0
        var merchantCalls = 0

        override suspend fun readCanonicalSubscription(uid: String): RawSubscriptionSnapshot? {
            canonicalCalls++
            return canonicalHandler(uid)
        }

        override suspend fun queryMerchantSubscriptions(uid: String): List<RawSubscriptionSnapshot> {
            queryCalls++
            return queryHandler(uid)
        }

        override suspend fun readMerchantDocument(uid: String): SubscriptionMerchantServerResult {
            merchantCalls++
            return merchantHandler(uid)
        }
    }

    // -------------------------------------------------------------------------
    // 1. FirebaseException with inner cause + base FirebaseException classification
    // -------------------------------------------------------------------------

    @Test
    fun firebaseExceptionWithInnerCauseReportsUnderlyingCauseInsteadOfGenericName() {
        val wrappedNetwork = ExecutionException(FirebaseException("Internal wrapper", IOException("Unable to resolve host")))
        val detailNetwork = inspectSubscriptionVerificationError(wrappedNetwork)
        assertEquals("NETWORK_ERROR", detailNetwork.errorCode)
        assertEquals("IOException", detailNetwork.rootCauseClass)
        assertNotEquals("FirebaseException", detailNetwork.errorCode)

        val wrappedAuth = FirebaseException(
            "Token fetch failed",
            FirebaseAuthException("ERROR_USER_TOKEN_EXPIRED", "The user's credential is no longer valid.")
        )
        val detailAuth = inspectSubscriptionVerificationError(wrappedAuth)
        assertEquals("AUTH_ERROR_USER_TOKEN_EXPIRED", detailAuth.errorCode)
        assertEquals("FirebaseAuthException", detailAuth.rootCauseClass)
        assertTrue(detailAuth.isAuthRelated)

        val rawAppCheck = FirebaseException("App Check token attestation failed")
        val detailAppCheck = inspectSubscriptionVerificationError(rawAppCheck)
        assertEquals("APP_CHECK_ERROR", detailAppCheck.errorCode)
        assertNotEquals("FirebaseException", detailAppCheck.errorCode)

        val rawShaBlocked = FirebaseException("Requests from this Android client application com.aistudio.elbatal.xydbca are blocked.")
        assertEquals("FIREBASE_API_KEY_OR_SHA_ERROR", subscriptionVerificationErrorCode(rawShaBlocked))
    }

    @Test
    fun executionExceptionReportsUnderlyingNetworkAndInvalidResponseAndNoCycleLoop() {
        val wrapped = ExecutionException(CompletionException(IOException("offline")))
        assertEquals("NETWORK_ERROR", subscriptionVerificationErrorCode(wrapped))

        val wrappedInvalid = ExecutionException(IllegalStateException("invalid callable response"))
        assertEquals("INVALID_RESPONSE", subscriptionVerificationErrorCode(wrappedInvalid))

        val error = IllegalStateException("invalid response")
        assertEquals(error, unwrapSubscriptionVerificationError(error))
    }

    // -------------------------------------------------------------------------
    // 2. FirebaseAuthException
    // -------------------------------------------------------------------------

    @Test
    fun firebaseAuthExceptionExtractsAuthErrorCodeAndRedactsSensitiveStrings() {
        val authEx = FirebaseAuthException(
            "ERROR_USER_DISABLED",
            "User disabled bearer=eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig email=test@merchant.com phone=01012345678"
        )
        val detail = inspectSubscriptionVerificationError(authEx)
        assertEquals("AUTH_ERROR_USER_DISABLED", detail.errorCode)
        assertEquals("ERROR_USER_DISABLED", detail.firebaseErrorCode)
        assertEquals("FirebaseAuthException", detail.rootCauseClass)
        assertFalse(detail.safeMessage.orEmpty().contains("eyJhbGci"))
        assertFalse(detail.safeMessage.orEmpty().contains("test@merchant.com"))
        assertFalse(detail.safeMessage.orEmpty().contains("01012345678"))
    }

    // -------------------------------------------------------------------------
    // 3. FirebaseFunctionsException
    // -------------------------------------------------------------------------

    @Test
    fun firebaseFunctionsExceptionReportsExactCodeAndFlags() {
        val unauth = newFunctionsException("Unauthenticated caller", FirebaseFunctionsException.Code.UNAUTHENTICATED)
        val detailUnauth = inspectSubscriptionVerificationError(ExecutionException(unauth))
        assertEquals("UNAUTHENTICATED", detailUnauth.errorCode)
        assertEquals("FUNCTIONS_UNAUTHENTICATED", detailUnauth.firebaseErrorCode)
        assertTrue(detailUnauth.isAuthRelated)
        assertFalse(detailUnauth.isTransient)

        val unavailable = newFunctionsException("Service unavailable", FirebaseFunctionsException.Code.UNAVAILABLE)
        val detailUnavailable = inspectSubscriptionVerificationError(unavailable)
        assertEquals("UNAVAILABLE", detailUnavailable.errorCode)
        assertTrue(detailUnavailable.isTransient)
    }

    // -------------------------------------------------------------------------
    // 4. FirebaseFirestoreException
    // -------------------------------------------------------------------------

    @Test
    fun firebaseFirestoreExceptionReportsExactCodeAndFlags() {
        val permDenied = FirebaseFirestoreException(
            "Missing or insufficient permissions.",
            FirebaseFirestoreException.Code.PERMISSION_DENIED
        )
        val detail = inspectSubscriptionVerificationError(ExecutionException(permDenied))
        assertEquals("PERMISSION_DENIED", detail.errorCode)
        assertEquals("FIRESTORE_PERMISSION_DENIED", detail.firebaseErrorCode)
        assertFalse(detail.isTransient)

        val unavailable = FirebaseFirestoreException(
            "Failed to get document from server.",
            FirebaseFirestoreException.Code.UNAVAILABLE
        )
        assertTrue(inspectSubscriptionVerificationError(unavailable).isTransient)
    }

    // -------------------------------------------------------------------------
    // 5. Google Play Services ApiException
    // -------------------------------------------------------------------------

    @Test
    fun playServicesApiExceptionReportsStatusCodeAndTransience() {
        val netApi = ApiException(Status(CommonStatusCodes.NETWORK_ERROR, "Play Services network error"))
        val detailNet = inspectSubscriptionVerificationError(FirebaseException("GMS wrapper", netApi))
        assertTrue(detailNet.errorCode.startsWith("PLAY_SERVICES_"))
        assertTrue(detailNet.errorCode.contains("7"))
        assertEquals("ApiException", detailNet.rootCauseClass)
        assertTrue(detailNet.isTransient)

        val devApi = ApiException(Status(CommonStatusCodes.DEVELOPER_ERROR, "SHA-1 mismatch"))
        val detailDev = inspectSubscriptionVerificationError(devApi)
        assertTrue(detailDev.errorCode.startsWith("PLAY_SERVICES_"))
        assertTrue(detailDev.errorCode.contains("10"))
        assertTrue(detailDev.isAuthRelated)
        assertFalse(detailDev.isTransient)
    }

    // -------------------------------------------------------------------------
    // 6. Network outage (transient single retry, fails closed, never active)
    // -------------------------------------------------------------------------

    @Test
    fun networkOutageRetriesOncePerSourceAndFailsClosedWithoutActivatingSubscription() = runTest {
        val callableCalls = AtomicInteger(0)
        val auth = FakeAuthVerifier()
        val firestore = FakeFirestoreReader(
            canonicalHandler = { throw FirebaseNetworkException("No internet connection") },
            queryHandler = { throw IOException("Network unreachable") },
            merchantHandler = { throw FirebaseFirestoreException("Offline", FirebaseFirestoreException.Code.UNAVAILABLE) }
        )
        val repo = MerchantSubscriptionRepository(
            callableInvoker = { _, _, _ ->
                callableCalls.incrementAndGet()
                throw FirebaseNetworkException("No internet connection")
            },
            authVerifier = auth,
            firestoreReader = firestore,
            retryDelayMs = 0L
        )

        val result = repo.fetchAuthoritativeSubscription("merchant_uid_123")

        assertFalse(result.verifiedFromServer)
        assertEquals(2, callableCalls.get()) // initial + 1 transient retry only
        assertEquals(2, firestore.canonicalCalls)
        assertEquals(2, firestore.queryCalls)
        assertEquals(2, firestore.merchantCalls)
        assertEquals(0, auth.forcedTokenCalls) // no unnecessary forced token refresh on pure network outage
        assertNotNull(result.diagnostics)
        assertNotEquals("FirebaseException", result.errorCode)

        val resolved = SubscriptionSyncResolver.resolve(
            subscriptionDoc = result.subscriptionSnapshot ?: RawSubscriptionSnapshot(exists = false),
            merchantDoc = result.merchantSnapshot ?: RawSubscriptionSnapshot(exists = false),
            isOnline = true,
            hasVerifiedServerOnce = result.verifiedFromServer,
            serverError = result.errorMessage
        )
        assertFalse(resolved.isSubscribed)
        assertFalse(resolved.canRequestCaptain())
        assertEquals("error", resolved.status)
    }

    // -------------------------------------------------------------------------
    // 7. Expired ID Token (single reload + getIdToken(true), no unnecessary loops)
    // -------------------------------------------------------------------------

    @Test
    fun expiredIdTokenRefreshesOnceAndSucceedsOnRetry() = runTest {
        val callableCalls = AtomicInteger(0)
        val auth = FakeAuthVerifier(
            initialTokenResults = ArrayDeque(listOf(Result.success(true))),
            forcedTokenResults = ArrayDeque(listOf(Result.success(true)))
        )
        val nowMs = System.currentTimeMillis()
        val repo = MerchantSubscriptionRepository(
            callableInvoker = { _, _, _ ->
                val attempt = callableCalls.incrementAndGet()
                if (attempt == 1) {
                    throw newFunctionsException("ID token expired", FirebaseFunctionsException.Code.UNAUTHENTICATED)
                }
                mapOf(
                    "exists" to true,
                    "status" to "active",
                    "planId" to "pkg_pro",
                    "planName" to "باقة البرو",
                    "maxCaptains" to 4,
                    "endDateMillis" to (nowMs + 86_400_000L * 15),
                    "activeCaptainsCount" to 1
                )
            },
            authVerifier = auth,
            firestoreReader = FakeFirestoreReader(),
            retryDelayMs = 0L
        )

        val result = repo.fetchAuthoritativeSubscription("merchant_uid_123")

        assertTrue(result.verifiedFromServer)
        assertEquals(2, callableCalls.get())
        assertEquals(1, auth.reloadCalls)
        assertEquals(1, auth.forcedTokenCalls) // refreshed ONCE only
        assertEquals("active", result.subscriptionSnapshot?.status)
        assertEquals(true, result.diagnostics?.forcedTokenRefreshUsed)
    }

    @Test
    fun permanentlyExpiredIdTokenFailsClosedAfterSingleForcedRefresh() = runTest {
        val callableCalls = AtomicInteger(0)
        val auth = FakeAuthVerifier(
            initialTokenResults = ArrayDeque(
                listOf(Result.failure(FirebaseAuthException("ERROR_USER_TOKEN_EXPIRED", "Expired")))
            ),
            forcedTokenResults = ArrayDeque(
                listOf(Result.failure(FirebaseAuthException("ERROR_USER_TOKEN_EXPIRED", "Revoked")))
            )
        )
        val firestore = FakeFirestoreReader()
        val repo = MerchantSubscriptionRepository(
            callableInvoker = { _, _, _ ->
                callableCalls.incrementAndGet()
                emptyMap<String, Any>()
            },
            authVerifier = auth,
            firestoreReader = firestore,
            retryDelayMs = 0L
        )

        val result = repo.fetchAuthoritativeSubscription("merchant_uid_123")

        assertFalse(result.verifiedFromServer)
        assertEquals("AUTH_ERROR_USER_TOKEN_EXPIRED", result.errorCode)
        assertEquals(1, auth.reloadCalls)
        assertEquals(1, auth.forcedTokenCalls)
        assertEquals(0, callableCalls.get()) // never calls server without valid ID token
        assertEquals(0, firestore.canonicalCalls)
        assertFalse(result.diagnostics?.idTokenValidated == true)
    }

    @Test
    fun missingAuthSessionIsRejectedEvenIfUidProvided() = runTest {
        val auth = FakeAuthVerifier(user = null)
        val repo = MerchantSubscriptionRepository(
            callableInvoker = { _, _, _ -> emptyMap<String, Any>() },
            authVerifier = auth,
            firestoreReader = FakeFirestoreReader(),
            retryDelayMs = 0L
        )

        val result = repo.fetchAuthoritativeSubscription("merchant_uid_123")

        assertFalse(result.verifiedFromServer)
        assertEquals("UNAUTHENTICATED", result.errorCode)
        assertEquals(false, result.diagnostics?.authUserPresent)
    }

    // -------------------------------------------------------------------------
    // 8. Cloud Function succeeds AND Firestore fails
    // -------------------------------------------------------------------------

    @Test
    fun cloudFunctionSucceedsWhileFirestoreFailsStillVerifiesAndRecordsFirestoreErrors() = runTest {
        val nowMs = System.currentTimeMillis()
        val firestore = FakeFirestoreReader(
            queryHandler = {
                throw FirebaseFirestoreException("Denied", FirebaseFirestoreException.Code.PERMISSION_DENIED)
            },
            merchantHandler = {
                throw FirebaseFirestoreException("Unavailable", FirebaseFirestoreException.Code.UNAVAILABLE)
            }
        )
        val repo = MerchantSubscriptionRepository(
            callableInvoker = { _, _, _ ->
                mapOf(
                    "exists" to true,
                    "status" to "active",
                    "planId" to "pkg_gold",
                    "planName" to "الباقة الذهبية",
                    "maxCaptains" to 5,
                    "endDateMillis" to (nowMs + 86_400_000L * 20),
                    "activeCaptainsCount" to 2
                )
            },
            authVerifier = FakeAuthVerifier(),
            firestoreReader = firestore,
            retryDelayMs = 0L
        )

        val result = repo.fetchAuthoritativeSubscription("merchant_uid_123")

        assertTrue(result.verifiedFromServer)
        assertNull(result.errorMessage)
        assertEquals("active", result.subscriptionSnapshot?.status)
        assertEquals(5, result.subscriptionSnapshot?.maxCaptains)
        assertEquals(2, result.activeCaptainsCount)

        val attempts = result.diagnostics?.attempts.orEmpty()
        assertTrue(attempts.first { it.source == "getMerchantSubscription" }.succeeded)
        assertFalse(attempts.first { it.source == "subscriptions query" }.succeeded)
        assertEquals("PERMISSION_DENIED", attempts.first { it.source == "subscriptions query" }.error?.errorCode)
        assertFalse(attempts.first { it.source == "merchants/{uid}" }.succeeded)
        assertEquals("UNAVAILABLE", attempts.first { it.source == "merchants/{uid}" }.error?.errorCode)
    }

    // -------------------------------------------------------------------------
    // 9. Cloud Function fails AND allowed Firestore subscription read succeeds
    // -------------------------------------------------------------------------

    @Test
    fun cloudFunctionFailsWhileAllowedFirestoreReadSucceedsVerifiesAuthoritatively() = runTest {
        val nowMs = System.currentTimeMillis()
        val activeFirestoreDoc = RawSubscriptionSnapshot(
            exists = true,
            isFromCache = false,
            subscriptionId = "merchant_uid_123",
            status = "active",
            planId = "pkg_basic",
            planName = "الباقة الأساسية",
            maxCaptains = 2,
            endDateMillis = nowMs + 86_400_000L * 10
        )
        val firestore = FakeFirestoreReader(
            canonicalHandler = { activeFirestoreDoc },
            queryHandler = { listOf(activeFirestoreDoc) },
            merchantHandler = { SubscriptionMerchantServerResult(snapshot = null, document = null) }
        )
        val repo = MerchantSubscriptionRepository(
            callableInvoker = { _, _, _ ->
                throw newFunctionsException("Not deployed", FirebaseFunctionsException.Code.NOT_FOUND)
            },
            authVerifier = FakeAuthVerifier(),
            firestoreReader = firestore,
            retryDelayMs = 0L
        )

        val result = repo.fetchAuthoritativeSubscription("merchant_uid_123")

        assertTrue(result.verifiedFromServer)
        assertNull(result.errorMessage)
        assertEquals("active", result.subscriptionSnapshot?.status)
        assertEquals(2, result.subscriptionSnapshot?.maxCaptains)

        val attempts = result.diagnostics?.attempts.orEmpty()
        val fnAttempt = attempts.first { it.source == "getMerchantSubscription" }
        assertFalse(fnAttempt.succeeded)
        assertEquals("NOT_FOUND", fnAttempt.error?.errorCode)
        assertTrue(attempts.first { it.source == "subscriptions/{uid}" }.succeeded)
        assertTrue(attempts.first { it.source == "subscriptions query" }.succeeded)
    }

    // -------------------------------------------------------------------------
    // 10. All verification sources fail (no Firestore error masking!)
    // -------------------------------------------------------------------------

    @Test
    fun allVerificationSourcesFailRecordsEverySourceIndependentlyWithoutMasking() = runTest {
        val repo = MerchantSubscriptionRepository(
            callableInvoker = { _, _, _ ->
                throw FirebaseException("App Check token invalid")
            },
            authVerifier = FakeAuthVerifier(),
            firestoreReader = FakeFirestoreReader(
                canonicalHandler = {
                    throw FirebaseFirestoreException("Denied sub doc", FirebaseFirestoreException.Code.PERMISSION_DENIED)
                },
                queryHandler = {
                    throw FirebaseFirestoreException("Denied sub query", FirebaseFirestoreException.Code.PERMISSION_DENIED)
                },
                merchantHandler = {
                    throw FirebaseFirestoreException("Unavailable merchant", FirebaseFirestoreException.Code.UNAVAILABLE)
                }
            ),
            retryDelayMs = 0L
        )

        val result = repo.fetchAuthoritativeSubscription("merchant_uid_123")

        assertFalse(result.verifiedFromServer)
        assertNotNull(result.errorCode)
        assertNotEquals("FirebaseException", result.errorCode)
        assertTrue(result.errorCode!!.contains("APP_CHECK_ERROR"))
        assertTrue(result.errorCode!!.contains("PERMISSION_DENIED"))
        assertTrue(result.errorCode!!.contains("UNAVAILABLE"))

        val attempts = result.diagnostics?.attempts.orEmpty()
        assertEquals("APP_CHECK_ERROR", attempts.first { it.source == "getMerchantSubscription" }.error?.errorCode)
        assertEquals("PERMISSION_DENIED", attempts.first { it.source == "subscriptions/{uid}" }.error?.errorCode)
        assertEquals("PERMISSION_DENIED", attempts.first { it.source == "subscriptions query" }.error?.errorCode)
        assertEquals("UNAVAILABLE", attempts.first { it.source == "merchants/{uid}" }.error?.errorCode)

        val summary = result.diagnostics!!.toSafeSummaryString()
        assertFalse(summary.contains("merchant_uid_123")) // raw UID anonymized
        assertTrue(summary.contains("getMerchantSubscription=FAIL(APP_CHECK_ERROR)"))
        assertTrue(summary.contains("subscriptions/{uid}=FAIL(PERMISSION_DENIED)"))
        assertTrue(summary.contains("subscriptions query=FAIL(PERMISSION_DENIED)"))
        assertTrue(summary.contains("merchants/{uid}=FAIL(UNAVAILABLE)"))
    }

    // -------------------------------------------------------------------------
    // 11. Preventing duplicate concurrent calls (SubscriptionRefreshCoordinator)
    // -------------------------------------------------------------------------

    @Test
    fun refreshCoordinatorCoalescesConcurrentAutoCallsAndQueuesSingleManualRefresh() = runTest {
        val coordinator = SubscriptionRefreshCoordinator()
        val firstRunGate = CompletableDeferred<Unit>()
        val executionCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val activeNow = AtomicInteger(0)

        val started1 = coordinator.launchOrCoalesce(this, "merchant_1", forceManual = false) {
            val current = activeNow.incrementAndGet()
            maxConcurrent.accumulateAndGet(current, ::maxOf)
            val runNumber = executionCount.incrementAndGet()
            if (runNumber == 1) {
                firstRunGate.await()
            }
            activeNow.decrementAndGet()
        }
        // Multiple automatic refreshes while first is in-flight -> coalesced
        val started2 = coordinator.launchOrCoalesce(this, "merchant_1", forceManual = false) {
            executionCount.incrementAndGet()
        }
        val started3 = coordinator.launchOrCoalesce(this, "merchant_1", forceManual = false) {
            executionCount.incrementAndGet()
        }
        // Manual refreshes while first is in-flight -> queued as ONE follow-up run (not concurrent!)
        val startedManual1 = coordinator.launchOrCoalesce(this, "merchant_1", forceManual = true) {
            executionCount.incrementAndGet()
        }
        val startedManual2 = coordinator.launchOrCoalesce(this, "merchant_1", forceManual = true) {
            executionCount.incrementAndGet()
        }

        assertTrue(started1)
        assertFalse(started2)
        assertFalse(started3)
        assertFalse(startedManual1)
        assertFalse(startedManual2)
        assertTrue(coordinator.isInFlight("merchant_1"))

        firstRunGate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, maxConcurrent.get()) // NEVER overlapped concurrently!
        assertEquals(2, executionCount.get()) // 1 initial + 1 queued manual follow-up
        assertFalse(coordinator.isInFlight("merchant_1"))
    }

    // -------------------------------------------------------------------------
    // 12. Subscription states: Active, Expired, Suspended, Non-existent
    // -------------------------------------------------------------------------

    @Test
    fun subscriptionResolverCorrectlyDistinguishesActiveExpiredSuspendedAndNonExistent() {
        val nowMs = 1_750_000_000_000L

        // Active
        val activeState = SubscriptionSyncResolver.resolve(
            subscriptionDoc = RawSubscriptionSnapshot(
                exists = true,
                isFromCache = false,
                status = "active",
                planId = "pkg_pro",
                planName = "باقة البرو",
                maxCaptains = 3,
                price = 500,
                endDateMillis = nowMs + 86_400_000L * 10
            ),
            merchantDoc = RawSubscriptionSnapshot(exists = false),
            isOnline = true,
            nowMillis = nowMs,
            hasVerifiedServerOnce = true
        )
        assertTrue(activeState.isSubscribed)
        assertTrue(activeState.canRequestCaptain(nowMs))
        assertFalse(activeState.isExpired)
        assertFalse(activeState.isSuspended)
        assertEquals("active", activeState.status)

        // Expired
        val expiredState = SubscriptionSyncResolver.resolve(
            subscriptionDoc = RawSubscriptionSnapshot(
                exists = true,
                isFromCache = false,
                status = "active",
                planId = "pkg_pro",
                planName = "باقة البرو",
                maxCaptains = 3,
                price = 500,
                endDateMillis = nowMs - 1_000L
            ),
            merchantDoc = RawSubscriptionSnapshot(exists = false),
            isOnline = true,
            nowMillis = nowMs,
            hasVerifiedServerOnce = true
        )
        assertFalse(expiredState.isSubscribed)
        assertFalse(expiredState.canRequestCaptain(nowMs))
        assertTrue(expiredState.isExpired)
        assertEquals("expired", expiredState.status)

        // Suspended
        val suspendedState = SubscriptionSyncResolver.resolve(
            subscriptionDoc = RawSubscriptionSnapshot(
                exists = true,
                isFromCache = false,
                status = "suspended",
                planId = "pkg_pro",
                planName = "باقة البرو",
                maxCaptains = 3,
                price = 500,
                endDateMillis = nowMs + 86_400_000L * 10,
                reason = "موقوف من الإدارة"
            ),
            merchantDoc = RawSubscriptionSnapshot(exists = false),
            isOnline = true,
            nowMillis = nowMs,
            hasVerifiedServerOnce = true
        )
        assertFalse(suspendedState.isSubscribed)
        assertFalse(suspendedState.canRequestCaptain(nowMs))
        assertTrue(suspendedState.isSuspended)
        assertEquals("suspended", suspendedState.status)

        // Non-existent / Unsubscribed
        val unsubscribedState = SubscriptionSyncResolver.resolve(
            subscriptionDoc = RawSubscriptionSnapshot(exists = false, isFromCache = false),
            merchantDoc = RawSubscriptionSnapshot(exists = false, isFromCache = false),
            isOnline = true,
            nowMillis = nowMs,
            hasVerifiedServerOnce = true
        )
        assertFalse(unsubscribedState.isSubscribed)
        assertFalse(unsubscribedState.canRequestCaptain(nowMs))
        assertEquals("unsubscribed", unsubscribedState.status)
    }
}
