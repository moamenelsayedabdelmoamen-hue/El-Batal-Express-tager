package com.example

import com.example.db.DeliveryOrderEntity
import com.example.storage.FirebaseStorageManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive verification suite covering all 8 required audit scenarios for:
 * 1) Captain profile photos on merchant order cards.
 * 2) Captain-uploaded order receipts in merchant confirmation & review dialogs.
 */
class OrderImagesAuditVerificationTest {

    @Before
    fun setUp() {
        FirebaseStorageManager.clearResolvedStorageUrlCacheForTest()
        FirebaseStorageManager.storageUrlResolverDelegateForTest = null
    }

    @After
    fun tearDown() {
        FirebaseStorageManager.clearResolvedStorageUrlCacheForTest()
        FirebaseStorageManager.storageUrlResolverDelegateForTest = null
    }

    // Scenario 1: Captain accepts order & real photo displays (even when placeholder/path fields coexist)
    @Test
    fun scenario1_captainAcceptsOrder_realPhotoResolvesWithoutFieldShadowing() = runTest {
        val captainPath = "captains/cap_101/profile/profile.jpg"
        val validDownloadUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/captains%2Fcap_101%2Fprofile%2Fprofile.jpg?alt=media&token=valid-cap-token"

        // Simulate a Firestore order doc where captainPhotoUrl had an Unsplash placeholder,
        // while captainPhotoPath holds the real Firebase Storage path.
        val extracted = FirebaseStorageManager.extractBestMediaReference(
            urlCandidates = listOf(
                "https://images.unsplash.com/photo-1507003211169-0a1dd7228f2d",
                "content://media/external/images/media/42"
            ),
            pathCandidates = listOf(captainPath)
        )

        assertEquals("", extracted.displayableUrl)
        assertEquals(captainPath, extracted.storagePath)

        val observedOrderIds = mutableListOf<String?>()
        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String = ""
            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
                observedOrderIds.add(orderId)
                return if (storagePath == captainPath && orderId == "ord_101") validDownloadUrl else ""
            }
        }

        val resolved = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = extracted.storagePath,
            orderId = "ord_101"
        )

        assertEquals(validDownloadUrl, resolved)
        assertTrue(FirebaseStorageManager.isValidDisplayableCaptainPhoto(resolved))
        assertEquals(listOf("ord_101"), observedOrderIds)
    }

    // Scenario 2: Captain uploads order receipt -> Merchant resolves and displays receipt with orderId context
    @Test
    fun scenario2_captainUploadsReceipt_merchantResolvesAndDisplaysReceipt() = runTest {
        val receiptPath = "orders/ord_202/receipts/receipt_1730000.jpg"
        val signedReceiptUrl =
            "https://storage.googleapis.com/el-batal-express-956ae.appspot.com/orders/ord_202/receipts/receipt_1730000.jpg?X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Date=20990101T000000Z&X-Goog-Expires=900&X-Goog-Signature=abc123"

        val extracted = FirebaseStorageManager.extractBestMediaReference(
            urlCandidates = listOf("content://com.captain.app.provider/cache/receipt.jpg"),
            pathCandidates = listOf(receiptPath)
        )
        assertEquals("", extracted.displayableUrl)
        assertEquals(receiptPath, extracted.storagePath)

        var capturedOrderId: String? = null
        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String {
                throw SecurityException("Storage SDK direct read denied, use callable fallback")
            }

            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
                capturedOrderId = orderId
                return if (storagePath == receiptPath && orderId == "ord_202") signedReceiptUrl else ""
            }
        }

        val resolved = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = extracted.storagePath,
            orderId = "ord_202"
        )

        assertEquals(signedReceiptUrl, resolved)
        assertEquals("ord_202", capturedOrderId)
        assertTrue(FirebaseStorageManager.isValidDisplayableOrderReceipt(resolved))
        assertTrue(FirebaseStorageManager.isFirebaseStorageUrl(resolved))
    }

    // Scenario 3: Reopening app preserves persisted Storage paths and re-resolves both images cleanly
    @Test
    fun scenario3_reopeningApp_reResolvesCaptainPhotoAndReceiptFromPersistedEntity() = runTest {
        val persistedOrder = DeliveryOrderEntity(
            id = 7,
            firestoreOrderId = "ord_reopen_303",
            customerName = "أحمد محمود",
            customerPhone = "01011112222",
            destinationAddress = "مدينة نصر",
            orderDetails = "وجبة عائلية",
            serviceFee = "30 جنيه",
            orderDate = "2026-01-01",
            status = "بانتظار تأكيد البيانات",
            captainId = "cap_303",
            captainName = "كابتن علي",
            captainPhotoUrl = "",
            captainPhotoStoragePath = "captains/cap_303/profile/profile.jpg",
            receiptImageUrl = "",
            receiptStoragePath = "orders/ord_reopen_303/receipts/rcpt_303.jpg"
        )

        val expectedCaptainUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/captains%2Fcap_303%2Fprofile%2Fprofile.jpg?alt=media&token=cap303"
        val expectedReceiptUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/orders%2Ford_reopen_303%2Freceipts%2Frcpt_303.jpg?alt=media&token=rcpt303"

        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String = when (storagePath) {
                persistedOrder.captainPhotoStoragePath -> expectedCaptainUrl
                persistedOrder.receiptStoragePath -> expectedReceiptUrl
                else -> ""
            }

            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String = ""
        }

        // First session resolves both
        val firstCaptain = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            persistedOrder.captainPhotoStoragePath,
            orderId = persistedOrder.firestoreOrderId
        )
        val firstReceipt = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            persistedOrder.receiptStoragePath,
            orderId = persistedOrder.firestoreOrderId
        )
        assertEquals(expectedCaptainUrl, firstCaptain)
        assertEquals(expectedReceiptUrl, firstReceipt)

        // Simulate app process restart (in-memory cache cleared, Room entity retains Storage paths)
        FirebaseStorageManager.clearResolvedStorageUrlCacheForTest()

        val reopenedCaptain = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            persistedOrder.captainPhotoStoragePath,
            orderId = persistedOrder.firestoreOrderId
        )
        val reopenedReceipt = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            persistedOrder.receiptStoragePath,
            orderId = persistedOrder.firestoreOrderId
        )
        assertEquals(expectedCaptainUrl, reopenedCaptain)
        assertEquals(expectedReceiptUrl, reopenedReceipt)
    }

    // Scenario 4: Weak internet failure does not poison cache and succeeds on retry
    @Test
    fun scenario4_weakInternetFailure_recoversCleanlyOnRetry() = runTest {
        val receiptPath = "orders/ord_weak_404/receipts/rcpt_weak.jpg"
        val recoveredUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/orders%2Ford_weak_404%2Freceipts%2Frcpt_weak.jpg?alt=media&token=recovered"

        val attemptCounter = AtomicInteger(0)
        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String {
                val attempt = attemptCounter.incrementAndGet()
                if (attempt == 1) {
                    throw RuntimeException("Simulated network timeout")
                }
                return recoveredUrl
            }

            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
                if (attemptCounter.get() == 1) {
                    throw RuntimeException("Simulated callable network failure")
                }
                return recoveredUrl
            }
        }

        // First attempt fails gracefully without throwing
        val firstResult = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = receiptPath,
            orderId = "ord_weak_404"
        )
        assertEquals("", firstResult)

        // Retry after network stabilizes succeeds cleanly
        val retryResult = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = receiptPath,
            orderId = "ord_weak_404",
            bypassCache = true
        )
        assertEquals(recoveredUrl, retryResult)
    }

    // Scenario 5: Missing images, local URIs, and placeholders fail gracefully without crashing
    @Test
    fun scenario5_missingOrInvalidImages_handledGracefullyWithoutCrash() = runTest {
        assertEquals("", FirebaseStorageManager.resolveFirebaseStorageDownloadUrl("", orderId = "ord_505"))
        assertEquals("", FirebaseStorageManager.resolveFirebaseStorageDownloadUrl("   ", orderId = "ord_505"))
        assertEquals("", FirebaseStorageManager.resolveFirebaseStorageDownloadUrl("content://media/123", orderId = "ord_505"))
        assertEquals("", FirebaseStorageManager.resolveFirebaseStorageDownloadUrl("file:///sdcard/receipt.jpg", orderId = "ord_505"))
        assertEquals("", FirebaseStorageManager.resolveFirebaseStorageDownloadUrl("https://images.unsplash.com/photo-1234", orderId = "ord_505"))

        assertFalse(FirebaseStorageManager.isValidDisplayableCaptainPhoto(""))
        assertFalse(FirebaseStorageManager.isValidDisplayableCaptainPhoto("https://images.unsplash.com/photo-1234"))
        assertFalse(FirebaseStorageManager.isValidDisplayableOrderReceipt(""))
        assertFalse(FirebaseStorageManager.isValidDisplayableOrderReceipt("content://media/99"))
        assertEquals("", FirebaseStorageManager.extractStoragePathFromUrl("../../etc/passwd"))
    }

    // Scenario 6: Another merchant attempting unauthorized access is denied & security rules stay strict
    @Test
    fun scenario6_crossMerchantUnauthorizedAccess_deniedAndZeroTrustRulesVerified() = runTest {
        val otherMerchantReceiptPath = "orders/ord_merchant_B/receipts/private_receipt.jpg"
        val otherCaptainPhotoPath = "captains/cap_other/profile/profile.jpg"

        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String {
                throw SecurityException("FirebaseStorageException: PERMISSION_DENIED")
            }

            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
                throw SecurityException("FirebaseFunctionsException: PERMISSION_DENIED")
            }
        }

        val deniedReceipt = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = otherMerchantReceiptPath,
            orderId = "ord_merchant_B"
        )
        val deniedCaptain = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = otherCaptainPhotoPath,
            orderId = "ord_merchant_B"
        )
        assertEquals("", deniedReceipt)
        assertEquals("", deniedCaptain)

        // Verify storage.rules keeps strict zero-trust ownership & no public read
        val storageRules = readWorkspaceFile("storage.rules")
        assertTrue(storageRules.contains("('userId' in orderData && orderData.userId == request.auth.uid)"))
        assertTrue(storageRules.contains("match /captains/{captainId}/profile/{fileName}"))
        assertTrue(storageRules.contains("isCaptainLinkedToActiveMerchant"))
        assertTrue(storageRules.contains("match /captains/{captainId}/documents/{docFile}"))
        assertTrue(storageRules.contains("allow read, write: if false;"))
        assertFalse(storageRules.contains("allow read: if true"))

        // Verify Cloud Function getMerchantOrderImageUrl enforces strict ownership & path allowlists
        val functionsSource = readWorkspaceFile("functions/src/index.ts")
        assertTrue(functionsSource.contains("export const getMerchantOrderImageUrl"))
        assertTrue(functionsSource.contains("isMerchantOwnerOfOrderData"))
        assertTrue(functionsSource.contains("isCaptainAssignedToOrderData"))
        assertTrue(functionsSource.contains("ORDER_RECEIPT_PATH_REGEX"))
        assertTrue(functionsSource.contains("CAPTAIN_PROFILE_PATH_REGEX"))
        assertTrue(functionsSource.contains("captainPhotoPath: candidate.profileImagePath"))
    }

    // Scenario 7: Expired Google Signed URL is detected, path extracted, and automatically refreshed
    @Test
    fun scenario7_expiredSignedUrl_detectedAndAutomaticallyRefreshed() = runTest {
        val expiredSignedReceiptUrl =
            "https://storage.googleapis.com/el-batal-express-956ae.appspot.com/orders/ord_707/receipts/rcpt_707.jpg" +
                "?X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Date=20200101T000000Z&X-Goog-Expires=900&X-Goog-Signature=deadbeef"
        val freshSignedReceiptUrl =
            "https://storage.googleapis.com/el-batal-express-956ae.appspot.com/orders/ord_707/receipts/rcpt_707.jpg" +
                "?X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Date=20990101T000000Z&X-Goog-Expires=900&X-Goog-Signature=freshsig"

        assertTrue(FirebaseStorageManager.isExpiredGoogleSignedUrl(expiredSignedReceiptUrl))
        assertFalse(FirebaseStorageManager.isValidDisplayableOrderReceipt(expiredSignedReceiptUrl))
        assertEquals(
            "orders/ord_707/receipts/rcpt_707.jpg",
            FirebaseStorageManager.extractStoragePathFromUrl(expiredSignedReceiptUrl)
        )

        var resolvedPathRequested = ""
        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String = ""
            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
                resolvedPathRequested = storagePath
                return if (storagePath == "orders/ord_707/receipts/rcpt_707.jpg" && orderId == "ord_707") {
                    freshSignedReceiptUrl
                } else {
                    ""
                }
            }
        }

        // Passing the expired URL directly MUST refresh it instead of echoing back the expired URL!
        val refreshed = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = expiredSignedReceiptUrl,
            orderId = "ord_707"
        )
        assertEquals("orders/ord_707/receipts/rcpt_707.jpg", resolvedPathRequested)
        assertEquals(freshSignedReceiptUrl, refreshed)
        assertTrue(FirebaseStorageManager.isValidDisplayableOrderReceipt(refreshed))
    }

    // Scenario 8: No redundant Storage/Firestore requests (caching, in-flight dedup, single canonical lookup) & secret-safe logs
    @Test
    fun scenario8_cachingDeduplicationCanonicalLookupAndSecretSafeLogging() = runTest {
        val receiptPath = "orders/ord_808/receipts/rcpt_808.jpg"
        val receiptUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/orders%2Ford_808%2Freceipts%2Frcpt_808.jpg?alt=media&token=secret-token-xyz"
        val captainUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/captains%2Fcap_808%2Fprofile%2Fprofile.jpg?alt=media&token=cap-secret-xyz"

        val sdkCalls = AtomicInteger(0)
        val callableCalls = AtomicInteger(0)

        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String {
                sdkCalls.incrementAndGet()
                delay(40)
                return when (storagePath) {
                    receiptPath -> receiptUrl
                    "captains/cap_808/profile/profile.jpg" -> captainUrl
                    else -> ""
                }
            }

            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
                callableCalls.incrementAndGet()
                return ""
            }
        }

        // 5 concurrent requests for the exact same receipt path must coalesce into 1 network call
        val concurrentResults = (1..5).map {
            async {
                FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(receiptPath, orderId = "ord_808")
            }
        }.awaitAll()
        assertTrue(concurrentResults.all { it == receiptUrl })
        assertEquals(1, sdkCalls.get())
        assertEquals(0, callableCalls.get())

        // Subsequent sequential call hits in-memory cache (0 additional calls)
        val cachedResult = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(receiptPath, orderId = "ord_808")
        assertEquals(receiptUrl, cachedResult)
        assertEquals(1, sdkCalls.get())

        // findCaptainPhotoInStorage must make ONLY 1 canonical lookup (NOT 31 folder scans!)
        val captainResolved = FirebaseStorageManager.findCaptainPhotoInStorage("cap_808", orderId = "ord_808")
        assertEquals(captainUrl, captainResolved)
        assertEquals(2, sdkCalls.get()) // 1 for receipt + 1 for captain canonical path

        // Secret-safe log sanitization must strip tokens & signed URL query strings
        val sanitizedFirebaseUrl = FirebaseStorageManager.sanitizePathForLog(receiptUrl)
        assertFalse(sanitizedFirebaseUrl.contains("secret-token-xyz"))
        assertFalse(sanitizedFirebaseUrl.contains("token="))

        val sanitizedSignedUrl = FirebaseStorageManager.sanitizePathForLog(
            "https://storage.googleapis.com/bucket/orders/ord_808/receipts/r.jpg?X-Goog-Signature=TOPSECRET"
        )
        assertFalse(sanitizedSignedUrl.contains("TOPSECRET"))
        assertFalse(sanitizedSignedUrl.contains("X-Goog-Signature"))
    }

    // Scenario 9: a URL authorized for one order must never be reused for another order sharing the same Storage path.
    @Test
    fun scenario9_orderScopedStorageUrlsNeverCrossReuseAcrossOrders() = runTest {
        val sharedCaptainPath = "captains/cap_shared/profile/profile.jpg"
        val orderAUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/captains%2Fcap_shared%2Fprofile%2Fprofile.jpg?alt=media&token=order-a-token"
        val orderBUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/captains%2Fcap_shared%2Fprofile%2Fprofile.jpg?alt=media&token=order-b-token"
        val callableRequests = mutableListOf<String?>()

        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String = ""

            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
                assertEquals(sharedCaptainPath, storagePath)
                callableRequests.add(orderId)
                return when (orderId) {
                    "ord_scope_a" -> orderAUrl
                    "ord_scope_b" -> orderBUrl
                    else -> ""
                }
            }
        }

        val firstOrderUrl = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            sharedCaptainPath,
            orderId = "ord_scope_a"
        )
        val secondOrderUrl = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            sharedCaptainPath,
            orderId = "ord_scope_b"
        )
        val cachedFirstOrderUrl = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            sharedCaptainPath,
            orderId = "ord_scope_a"
        )

        assertEquals(orderAUrl, firstOrderUrl)
        assertEquals(orderBUrl, secondOrderUrl)
        assertEquals(orderAUrl, cachedFirstOrderUrl)
        assertEquals(listOf("ord_scope_a", "ord_scope_b"), callableRequests)
    }

    // Scenario 10: an in-flight resolution started before logout cannot repopulate the cleared cache.
    @Test
    fun scenario10_inFlightStorageResolutionCannotRestoreCacheAfterSessionClear() = runTest {
        val receiptPath = "orders/ord_epoch_810/receipts/receipt.jpg"
        val staleUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/orders%2Ford_epoch_810%2Freceipts%2Freceipt.jpg?alt=media&token=old-session"
        val freshUrl =
            "https://firebasestorage.googleapis.com/v0/b/el-batal-express-956ae.appspot.com/o/orders%2Ford_epoch_810%2Freceipts%2Freceipt.jpg?alt=media&token=new-session"
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseFirst = kotlinx.coroutines.CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)

        FirebaseStorageManager.storageUrlResolverDelegateForTest = object : FirebaseStorageManager.StorageUrlResolverDelegate {
            override suspend fun getSdkDownloadUrl(storagePath: String): String {
                assertEquals(receiptPath, storagePath)
                return when (calls.incrementAndGet()) {
                    1 -> {
                        started.complete(Unit)
                        releaseFirst.await()
                        staleUrl
                    }
                    else -> freshUrl
                }
            }

            override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String = ""
        }

        val oldSessionRequest = async {
            FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(receiptPath, orderId = "ord_epoch_810")
        }
        started.await()

        // Simulate merchant logout while the previous session still has an image request in flight.
        FirebaseStorageManager.clearResolvedStorageUrlCache()
        releaseFirst.complete(Unit)
        assertEquals(staleUrl, oldSessionRequest.await())

        // The next session must do a fresh resolution rather than reading the stale URL from memory.
        val secondSessionUrl = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            receiptPath,
            orderId = "ord_epoch_810"
        )
        assertEquals(freshUrl, secondSessionUrl)
        assertEquals(2, calls.get())
    }

    private fun readWorkspaceFile(relativePath: String): String {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath)
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate workspace file: $relativePath from ${File(".").absolutePath}")
        return file.readText()
    }
}
