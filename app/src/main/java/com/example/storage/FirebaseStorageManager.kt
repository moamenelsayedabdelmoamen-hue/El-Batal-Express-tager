package com.example.storage

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.firestore
import com.google.firebase.functions.functions
import com.google.firebase.storage.StorageMetadata
import com.google.firebase.storage.storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class StorageUploadResult(
    val downloadUrl: String,
    val storagePath: String,
    val sizeBytes: Long = 0L
)

enum class MigrationStepStatus {
    PENDING,
    FETCHED_OLD_IMAGE,
    UPLOADED_TO_STORAGE,
    VERIFIED_UPLOAD,
    VERIFIED_READABLE_URL,
    UPDATED_FIRESTORE,
    SUCCESS,
    FAILED
}

data class ImageMigrationRecord(
    val id: String,
    val merchantUid: String,
    val legacyUrl: String,
    val newFirebaseUrl: String? = null,
    val storagePath: String? = null,
    val status: MigrationStepStatus = MigrationStepStatus.PENDING,
    val errorMessage: String? = null,
    val attemptCount: Int = 1,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Official Firebase Storage Manager for El-Batal Express Merchant App.
 *
 * Responsibilities:
 * 1. Uploads all new merchant images exclusively to Firebase Storage.
 * 2. Preserves existing remote URLs (including legacy external URLs) for backward compatibility.
 * 3. Protects existing merchant logos from being lost or overwritten by local URIs if an upload fails.
 * 4. Provides an explicit, opt-in 6-step safe migration mechanism for legacy images with audit logging and retry support.
 */
object FirebaseStorageManager {
    private const val TAG = "FirebaseStorageManager"

    private fun safeLogD(msg: String) {
        try {
            Log.d(TAG, msg)
        } catch (_: Throwable) {}
    }

    private fun safeLogW(msg: String) {
        try {
            Log.w(TAG, msg)
        } catch (_: Throwable) {}
    }

    private fun safeLogE(msg: String, t: Throwable? = null) {
        try {
            if (t != null) Log.e(TAG, msg, t) else Log.e(TAG, msg)
        } catch (_: Throwable) {}
    }

    // In-memory audit log of migration records per merchant, enabling inspection and retry of failed items
    private val migrationAuditLog = ConcurrentHashMap<String, ImageMigrationRecord>()
    private val resolvedStorageUrlCache = ConcurrentHashMap<String, String>()
    private data class FailedStorageResolution(val diagCode: String, val expiresAtMs: Long)
    private val failedStorageResolutionCache = ConcurrentHashMap<String, FailedStorageResolution>()
    private val storageUrlCacheLock = Any()
    private val storageUrlCacheEpoch = AtomicLong(0L)

    private const val MAX_RESOLVED_STORAGE_URL_CACHE_ENTRIES = 256
    private const val MAX_FAILED_STORAGE_CACHE_ENTRIES = 256
    private const val NEGATIVE_CACHE_TTL_DENIED_MS = 120_000L
    private const val NEGATIVE_CACHE_TTL_NOT_FOUND_MS = 60_000L

    private fun isTerminalDeniedDiag(diagCode: String): Boolean {
        if (diagCode.isBlank()) return false
        return diagCode.contains("STORAGE_403_DENIED") ||
            diagCode.contains("STORAGE_401_UNAUTH") ||
            diagCode.contains("FUNC_PERMISSION_DENIED") ||
            diagCode.contains("FUNC_UNAUTHENTICATED")
    }

    private fun isTerminalNotFoundDiag(diagCode: String): Boolean {
        if (diagCode.isBlank()) return false
        return diagCode.contains("STORAGE_404_NOT_FOUND") ||
            diagCode.contains("STORAGE_BUCKET_404") ||
            diagCode.contains("FUNC_NOT_FOUND")
    }

    private fun cacheFailedStorageResolution(
        key: String,
        diagCode: String,
        expectedEpoch: Long = storageUrlCacheEpoch.get(),
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (key.isBlank() || diagCode.isBlank()) return
        val ttlMs = when {
            isTerminalDeniedDiag(diagCode) -> NEGATIVE_CACHE_TTL_DENIED_MS
            isTerminalNotFoundDiag(diagCode) -> NEGATIVE_CACHE_TTL_NOT_FOUND_MS
            else -> return // Never negative-cache transient errors or timeouts
        }
        synchronized(storageUrlCacheLock) {
            if (storageUrlCacheEpoch.get() != expectedEpoch) return
            if (!failedStorageResolutionCache.containsKey(key) &&
                failedStorageResolutionCache.size >= MAX_FAILED_STORAGE_CACHE_ENTRIES
            ) {
                val iterator = failedStorageResolutionCache.keys.iterator()
                var remaining = (failedStorageResolutionCache.size - MAX_FAILED_STORAGE_CACHE_ENTRIES + 1)
                    .coerceAtLeast(1)
                while (iterator.hasNext() && remaining > 0) {
                    failedStorageResolutionCache.remove(iterator.next())
                    remaining--
                }
            }
            failedStorageResolutionCache[key] = FailedStorageResolution(diagCode, nowMs + ttlMs)
        }
    }

    private fun getActiveNegativeCacheDiag(
        key: String,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val entry = failedStorageResolutionCache[key] ?: return null
        if (nowMs >= entry.expiresAtMs) {
            failedStorageResolutionCache.remove(key, entry)
            return null
        }
        return entry.diagCode
    }

    /**
     * Cache by the full caller scope. Order-scoped signed URLs must never be stored
     * under a path-only key because another order/merchant may not be authorized for it.
     * Keep the in-memory cache bounded for long-lived app sessions.
     */
    private fun cacheResolvedStorageUrl(
        key: String,
        url: String,
        expectedEpoch: Long = storageUrlCacheEpoch.get()
    ) {
        if (key.isBlank() || url.isBlank()) return
        synchronized(storageUrlCacheLock) {
            // A resolution started before logout/account switch must not repopulate a cleared cache.
            if (storageUrlCacheEpoch.get() != expectedEpoch) return
            if (!resolvedStorageUrlCache.containsKey(key) &&
                resolvedStorageUrlCache.size >= MAX_RESOLVED_STORAGE_URL_CACHE_ENTRIES
            ) {
                val iterator = resolvedStorageUrlCache.keys.iterator()
                var remaining = (resolvedStorageUrlCache.size - MAX_RESOLVED_STORAGE_URL_CACHE_ENTRIES + 1)
                    .coerceAtLeast(1)
                while (iterator.hasNext() && remaining > 0) {
                    resolvedStorageUrlCache.remove(iterator.next())
                    remaining--
                }
            }
            resolvedStorageUrlCache[key] = url
        }
    }

    fun getMigrationRecordsForMerchant(merchantUid: String): List<ImageMigrationRecord> {
        return migrationAuditLog.values
            .filter { it.merchantUid == merchantUid }
            .sortedByDescending { it.timestampMs }
    }

    fun getFailedMigrationRecords(merchantUid: String): List<ImageMigrationRecord> {
        return getMigrationRecordsForMerchant(merchantUid)
            .filter { it.status == MigrationStepStatus.FAILED }
    }

    fun clearMigrationAuditLogForTest() {
        migrationAuditLog.clear()
    }

    data class ExtractedOrderMedia(
        val displayableUrl: String = "",
        val storagePath: String = ""
    )

    internal interface StorageUrlResolverDelegate {
        suspend fun getSdkDownloadUrl(storagePath: String): String
        suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String
    }

    private val lastResolutionDiagnostics = ConcurrentHashMap<String, String>()

    fun getLastResolutionDiagnostic(rawPathOrUrl: String?): String {
        val path = extractStoragePathFromUrl(rawPathOrUrl)
        if (path.isNotEmpty()) {
            lastResolutionDiagnostics[path]?.let { return it }
        }
        val trimmed = rawPathOrUrl?.trim().orEmpty()
        return lastResolutionDiagnostics[trimmed].orEmpty()
    }

    private fun classifyStorageException(error: Throwable): String {
        val storageEx = error as? com.google.firebase.storage.StorageException
        if (storageEx != null) {
            return when (storageEx.errorCode) {
                com.google.firebase.storage.StorageException.ERROR_NOT_AUTHORIZED -> "STORAGE_403_DENIED"
                com.google.firebase.storage.StorageException.ERROR_NOT_AUTHENTICATED -> "STORAGE_401_UNAUTH"
                com.google.firebase.storage.StorageException.ERROR_OBJECT_NOT_FOUND -> "STORAGE_404_NOT_FOUND"
                com.google.firebase.storage.StorageException.ERROR_BUCKET_NOT_FOUND -> "STORAGE_BUCKET_404"
                com.google.firebase.storage.StorageException.ERROR_QUOTA_EXCEEDED -> "STORAGE_QUOTA"
                com.google.firebase.storage.StorageException.ERROR_RETRY_LIMIT_EXCEEDED -> "STORAGE_TIMEOUT"
                else -> "STORAGE_ERR_${storageEx.errorCode}"
            }
        }
        val fnEx = error as? com.google.firebase.functions.FirebaseFunctionsException
        if (fnEx != null) {
            return "FUNC_${fnEx.code.name}"
        }
        return error.javaClass.simpleName.ifBlank { "UNKNOWN_ERR" }
    }

    private fun candidateStorageBuckets(): List<com.google.firebase.storage.FirebaseStorage> {
        val list = mutableListOf<com.google.firebase.storage.FirebaseStorage>()
        val defaultStorage = Firebase.storage
        list.add(defaultStorage)
        val defaultBucket = runCatching { defaultStorage.reference.bucket.trim() }.getOrDefault("")
        val projectId = runCatching { defaultStorage.app.options.projectId?.trim().orEmpty() }.getOrDefault("")
        val altBuckets = linkedSetOf<String>()
        if (projectId.isNotEmpty()) {
            altBuckets.add("$projectId.firebasestorage.app")
            altBuckets.add("$projectId.appspot.com")
        }
        if (defaultBucket.endsWith(".firebasestorage.app")) {
            altBuckets.add(defaultBucket.removeSuffix(".firebasestorage.app") + ".appspot.com")
        } else if (defaultBucket.endsWith(".appspot.com")) {
            altBuckets.add(defaultBucket.removeSuffix(".appspot.com") + ".firebasestorage.app")
        }
        altBuckets.remove(defaultBucket)
        for (bucketName in altBuckets) {
            runCatching { Firebase.storage("gs://$bucketName") }.getOrNull()?.let { list.add(it) }
        }
        return list
    }

    private suspend fun tryResolveFromStorageRef(
        storageRef: com.google.firebase.storage.StorageReference
    ): String {
        val urlAttempt = runCatching {
            kotlinx.coroutines.withTimeout(10_000L) {
                storageRef.downloadUrl.await().toString()
            }
        }
        val directUrl = urlAttempt.getOrNull()?.trim().orEmpty()
        if (directUrl.isNotEmpty()) return directUrl

        val urlError = urlAttempt.exceptionOrNull()
        val storageErrCode = (urlError as? com.google.firebase.storage.StorageException)?.errorCode
        // If object is definitely absent or access is denied by rules, skip getBytes on this same ref.
        if (storageErrCode == com.google.firebase.storage.StorageException.ERROR_OBJECT_NOT_FOUND ||
            storageErrCode == com.google.firebase.storage.StorageException.ERROR_BUCKET_NOT_FOUND ||
            storageErrCode == com.google.firebase.storage.StorageException.ERROR_NOT_AUTHORIZED ||
            storageErrCode == com.google.firebase.storage.StorageException.ERROR_NOT_AUTHENTICATED
        ) {
            throw urlError
        }

        // Fallback: download authenticated bytes directly (succeeds even when object lacks a Firebase download token)
        val bytes = kotlinx.coroutines.withTimeout(12_000L) {
            storageRef.getBytes(5L * 1024L * 1024L).await()
        }
        if (bytes.isNotEmpty()) {
            val encoded = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            return "data:image/jpeg;base64,$encoded"
        }
        throw (urlError ?: IllegalStateException("EMPTY_STORAGE_BYTES"))
    }

    private val defaultStorageUrlResolverDelegate = object : StorageUrlResolverDelegate {
        override suspend fun getSdkDownloadUrl(storagePath: String): String {
            if (storagePath.startsWith("gs://", ignoreCase = true)) {
                return tryResolveFromStorageRef(Firebase.storage.getReferenceFromUrl(storagePath))
            }
            val cleanPath = storagePath.removePrefix("/")
            var lastError: Throwable? = null
            for (storageInstance in candidateStorageBuckets()) {
                try {
                    val resolved = tryResolveFromStorageRef(storageInstance.reference.child(cleanPath))
                    if (resolved.isNotEmpty()) return resolved
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    lastError = e
                    val code = (e as? com.google.firebase.storage.StorageException)?.errorCode
                    // Stop immediately on auth or permission failure; probing an alternate bucket
                    // (e.g., legacy .appspot.com) triggers a spurious 404 Object does not exist.
                    if (code == com.google.firebase.storage.StorageException.ERROR_NOT_AUTHENTICATED ||
                        code == com.google.firebase.storage.StorageException.ERROR_NOT_AUTHORIZED
                    ) {
                        throw e
                    }
                }
            }
            throw (lastError ?: IllegalStateException("STORAGE_RESOLVE_FAILED"))
        }

        override suspend fun getAuthorizedCallableUrl(storagePath: String, orderId: String?): String {
            val payload = hashMapOf<String, Any>(
                "storagePath" to storagePath
            )
            val cleanOrderId = orderId?.trim().orEmpty()
            if (cleanOrderId.isNotEmpty()) {
                payload["orderId"] = cleanOrderId
            }
            val response = kotlinx.coroutines.withTimeout(12_000L) {
                Firebase.functions("us-central1")
                    .getHttpsCallable("getMerchantOrderImageUrl")
                    .call(payload)
                    .await()
            }
            val result = response.data as? Map<*, *>
            return (result?.get("url") as? String)?.trim().orEmpty()
        }
    }

    @Volatile
    internal var storageUrlResolverDelegateForTest: StorageUrlResolverDelegate? = null

    private val inFlightStorageResolutions = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<String>>()

    /** Clears account-scoped image URLs when the merchant session ends or changes. */
    fun clearResolvedStorageUrlCache() {
        synchronized(storageUrlCacheLock) {
            storageUrlCacheEpoch.incrementAndGet()
            resolvedStorageUrlCache.clear()
            failedStorageResolutionCache.clear()
        }
        inFlightStorageResolutions.clear()
        lastResolutionDiagnostics.clear()
    }

    internal fun clearResolvedStorageUrlCacheForTest() {
        clearResolvedStorageUrlCache()
    }

    /**
     * Strips query parameters (tokens/signatures) before logging so secrets or signed URLs
     * are never written to Logcat.
     */
    fun sanitizePathForLog(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return "<empty>"
        val extracted = extractStoragePathFromUrl(trimmed)
        if (extracted.isNotEmpty()) return extracted
        val withoutQuery = trimmed.substringBefore("?").substringBefore("#")
        return when {
            withoutQuery.startsWith("data:image/", ignoreCase = true) -> "<data-uri>"
            withoutQuery.startsWith("http://", ignoreCase = true) ||
                withoutQuery.startsWith("https://", ignoreCase = true) -> {
                try {
                    val u = URL(withoutQuery)
                    "${u.host}${u.path.take(80)}"
                } catch (_: Exception) {
                    "<remote-url>"
                }
            }
            else -> withoutQuery.take(100)
        }
    }

    /**
     * Returns true if the URL is blank or a stock placeholder avatar (e.g., Unsplash default)
     * rather than a real captain/merchant image stored in Firebase Storage.
     */
    fun isPlaceholderAvatarUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return true
        val lower = url.trim().lowercase()
        return lower.contains("images.unsplash.com") ||
            lower.contains("via.placeholder")
    }

    /**
     * Checks whether a captain name is a real registered name rather than a generic status/placeholder label.
     */
    fun isValidCaptainName(name: String?): Boolean {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return trimmed !in listOf(
            "في انتظار كابتن",
            "في انتظار قبول كابتن",
            "الكابتن",
            "كابتن التوصيل",
            "الكابتن أحمد محمود"
        )
    }

    /**
     * Checks whether a URL is hosted on Firebase Storage / Google Cloud Storage
     * (`firebasestorage.googleapis.com`, `*.firebasestorage.app`, `storage.googleapis.com`, or `gs://...`).
     */
    fun isFirebaseStorageUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim().lowercase()
        return trimmed.contains("firebasestorage.googleapis.com") ||
            trimmed.contains(".firebasestorage.app") ||
            trimmed.contains("storage.googleapis.com") ||
            trimmed.startsWith("gs://")
    }

    /**
     * Checks whether a URL is a valid remote HTTP/HTTPS image URL (or cloud-persisted data URI).
     */
    fun isRemoteHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim().lowercase()
        return trimmed.startsWith("https://") ||
            trimmed.startsWith("http://") ||
            trimmed.startsWith("data:image/")
    }

    /**
     * Checks whether a string is a displayable remote image URL (not blank, not placeholder,
     * not local device URI, and not an expired Google Signed URL).
     */
    fun isValidDisplayableCaptainPhoto(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val trimmed = url.trim()
        return !isPlaceholderAvatarUrl(trimmed) &&
            !isLocalDeviceUri(trimmed) &&
            !isExpiredGoogleSignedUrl(trimmed) &&
            isRemoteHttpUrl(trimmed)
    }

    /**
     * Checks whether a receipt image string is ready for immediate UI display
     * (valid non-expired HTTPS/HTTP URL, data URI, or inline Base64; never local device URI or raw Storage path).
     */
    fun isValidDisplayableOrderReceipt(url: String?): Boolean {
        return resolveOrderImageForDisplay(url, null).isNotEmpty()
    }

    internal fun isExpiredGoogleSignedUrl(url: String): Boolean {
        if (!url.contains("X-Goog-Expires=", ignoreCase = true)) return false
        return try {
            val params = url.substringAfter("?", "").split("&").associate {
                it.substringBefore("=") to it.substringAfter("=", "")
            }
            val expiresSeconds = params.entries.firstOrNull {
                it.key.equals("X-Goog-Expires", ignoreCase = true)
            }?.value?.toLongOrNull() ?: return true
            val date = params.entries.firstOrNull {
                it.key.equals("X-Goog-Date", ignoreCase = true)
            }?.value ?: return true
            val formatter = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", java.util.Locale.US)
            formatter.timeZone = java.util.TimeZone.getTimeZone("UTC")
            val start = formatter.parse(date)?.time ?: return true
            System.currentTimeMillis() >= start + expiresSeconds * 1000L - 30_000L
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Extracts a normalized Firebase Storage object path (e.g. `orders/{id}/receipts/{file}` or
     * `captains/{uid}/profile/profile.jpg`) from a raw relative path, `gs://` URI, Firebase Storage
     * download URL, or GCS signed URL. Returns empty string for non-Storage/invalid inputs.
     */
    fun extractStoragePathFromUrl(rawPathOrUrl: String?): String {
        val trimmed = rawPathOrUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || isPlaceholderAvatarUrl(trimmed) || isLocalDeviceUri(trimmed)) {
            return ""
        }
        if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            return ""
        }
        val candidate = when {
            trimmed.startsWith("gs://", ignoreCase = true) -> {
                val withoutScheme = trimmed.substring(5)
                val slashIdx = withoutScheme.indexOf('/')
                if (slashIdx <= 0 || slashIdx >= withoutScheme.length - 1) ""
                else withoutScheme.substring(slashIdx + 1)
            }
            trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true) -> {
                try {
                    val parsed = URL(trimmed)
                    val host = parsed.host.lowercase()
                    val rawPath = parsed.path.orEmpty()
                    when {
                        host.contains("firebasestorage.googleapis.com") && rawPath.contains("/o/") -> {
                            val encodedObj = rawPath.substringAfter("/o/").substringBefore("/")
                            java.net.URLDecoder.decode(encodedObj, "UTF-8")
                        }
                        host == "storage.googleapis.com" -> {
                            val segments = rawPath.removePrefix("/").split("/", limit = 2)
                            if (segments.size == 2) java.net.URLDecoder.decode(segments[1], "UTF-8") else ""
                        }
                        host.endsWith(".storage.googleapis.com") || host.endsWith(".firebasestorage.app") -> {
                            java.net.URLDecoder.decode(rawPath.removePrefix("/"), "UTF-8")
                        }
                        else -> ""
                    }
                } catch (_: Exception) {
                    ""
                }
            }
            else -> trimmed
        }.trim().removePrefix("/")

        if (candidate.isEmpty() || candidate.contains("..") || candidate.contains("://")) {
            return ""
        }
        return candidate
    }

    /**
     * Separates and selects the best displayable remote URL and canonical Firebase Storage object path
     * from a list of URL/path fields. Prevents placeholder URLs, local `content://` URIs, or expired
     * signed URLs from shadowing valid Storage paths on the same Firestore document.
     */
    fun extractBestMediaReference(
        urlCandidates: List<String?>,
        pathCandidates: List<String?> = emptyList()
    ): ExtractedOrderMedia {
        val cleanedUrls = urlCandidates.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val cleanedPaths = pathCandidates.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() } }
        val allCandidates = cleanedUrls + cleanedPaths

        val validRemoteUrls = allCandidates.filter { isValidDisplayableCaptainPhoto(it) }
        val bestUrl = validRemoteUrls.firstOrNull { isFirebaseStorageUrl(it) }
            ?: validRemoteUrls.firstOrNull()
            ?: ""

        // Prefer explicit Storage path fields first, then recover path from any Storage/GCS URL
        // (including expired signed URLs so they can be refreshed seamlessly).
        val bestPath = cleanedPaths.firstNotNullOfOrNull { extractStoragePathFromUrl(it).takeIf { p -> p.isNotEmpty() } }
            ?: cleanedUrls.firstNotNullOfOrNull { extractStoragePathFromUrl(it).takeIf { p -> p.isNotEmpty() } }
            ?: ""

        return ExtractedOrderMedia(
            displayableUrl = bestUrl,
            storagePath = bestPath
        )
    }

    /**
     * Returns only a renderable remote URL for an order image. Order receipt fields may
     * contain Firebase Storage object paths; callers must resolve those paths first.
     * Never pass a raw Storage path or a local device URI to Coil.
     */
    fun resolveOrderImageForDisplay(
        rawPathOrUrl: String?,
        resolvedStorageUrl: String?
    ): String {
        val raw = rawPathOrUrl?.trim().orEmpty()
        val resolved = resolvedStorageUrl?.trim().orEmpty()
        if (isValidDisplayableCaptainPhoto(resolved)) return resolved
        if (isValidDisplayableCaptainPhoto(raw)) return raw
        return ""
    }

    /**
     * Selects the best captain photo URL, strictly preferring authentic Firebase Storage URLs
     * over generic remote URLs, and always preferring authoritative captain DB/Storage records
     * over potentially stale or placeholder values on the order document.
     */
    fun selectBestCaptainPhotoUrl(
        captainDocPhotoUrl: String?,
        resolvedOrderStorageUrl: String?,
        orderDocPhotoUrl: String?
    ): String {
        val candidates = listOf(captainDocPhotoUrl, resolvedOrderStorageUrl, orderDocPhotoUrl)
            .map { it?.trim().orEmpty() }
            .filter { isValidDisplayableCaptainPhoto(it) }

        return candidates.firstOrNull { isFirebaseStorageUrl(it) }
            ?: candidates.firstOrNull()
            ?: ""
    }

    /**
     * Selects the authoritative captain name and phone, preferring non-placeholder data from
     * the real `captains/{captainId}` Firestore profile over stale/generic values on the order doc.
     */
    fun selectAuthoritativeCaptainName(
        captainDocName: String?,
        orderDocName: String?,
        captainId: String?
    ): String {
        val docName = captainDocName?.trim().orEmpty()
        val orderName = orderDocName?.trim().orEmpty()
        return when {
            isValidCaptainName(docName) -> docName
            isValidCaptainName(orderName) -> orderName
            docName.isNotEmpty() -> docName
            orderName.isNotEmpty() -> orderName
            !captainId.isNullOrBlank() -> "الكابتن"
            else -> "في انتظار كابتن"
        }
    }

    fun selectAuthoritativeCaptainPhone(
        captainDocPhone: String?,
        orderDocPhone: String?
    ): String {
        val docPhone = captainDocPhone?.trim().orEmpty()
            .takeIf { it != "01098765432" }
            .orEmpty()
        val ordPhone = orderDocPhone?.trim().orEmpty()
            .takeIf { it != "01098765432" }
            .orEmpty()
        return docPhone.ifBlank { ordPhone }
    }

    /**
     * Resolves a stored image string into a model supported by Coil AsyncImage
     * (converts `data:image/...;base64,...` into a decoded ByteArray, and passes URLs/URIs as-is).
     */
    fun resolveDisplayableImageModel(model: String?): Any? {
        if (model.isNullOrBlank()) return null
        val trimmed = model.trim()
        if (trimmed.startsWith("data:image/", ignoreCase = true) && trimmed.contains("base64,")) {
            return try {
                val base64Part = trimmed.substringAfter("base64,")
                android.util.Base64.decode(base64Part, android.util.Base64.DEFAULT)
            } catch (_: Exception) {
                trimmed
            }
        }
        return trimmed
    }

    /**
     * Resolves a Firebase Storage path (e.g. `captains/{uid}/profile/profile.jpg` or
     * `orders/{orderId}/receipts/{file}`), `gs://...` reference, expired signed URL,
     * or direct HTTPS URL into a displayable download URL.
     *
     * Deduplicates concurrent requests for the same path, caches valid results (including
     * authorized signed URLs until expiry), and passes `orderId` to the server callable fallback
     * so authorization can be verified strictly against `orders/{orderId}`.
     */
    suspend fun resolveFirebaseStorageDownloadUrl(
        rawPathOrUrl: String?,
        orderId: String? = null,
        bypassCache: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val resolutionEpoch = storageUrlCacheEpoch.get()
        val trimmed = rawPathOrUrl?.trim().orEmpty()
        if (trimmed.isEmpty() || isPlaceholderAvatarUrl(trimmed) || isLocalDeviceUri(trimmed)) {
            return@withContext ""
        }

        val isRemote = isRemoteHttpUrl(trimmed)
        val isExpiredSigned = isRemote && isExpiredGoogleSignedUrl(trimmed)

        if (isRemote && !isExpiredSigned && !bypassCache) {
            return@withContext trimmed
        }

        val normalizedPath = extractStoragePathFromUrl(trimmed)
        if (normalizedPath.isEmpty()) {
            return@withContext if (isRemote && !isExpiredSigned) trimmed else ""
        }

        val cleanOrderId = orderId?.trim().orEmpty()
        val cacheKey = if (cleanOrderId.isNotEmpty()) "$normalizedPath|$cleanOrderId" else normalizedPath

        if (!bypassCache) {
            val cached = resolvedStorageUrlCache[cacheKey]
            if (cached != null) {
                if (isValidDisplayableCaptainPhoto(cached)) return@withContext cached
                resolvedStorageUrlCache.remove(cacheKey)
            }
            val negativeDiag = getActiveNegativeCacheDiag(cacheKey)
            if (negativeDiag != null) {
                lastResolutionDiagnostics[cacheKey] = negativeDiag
                lastResolutionDiagnostics[normalizedPath] = negativeDiag
                return@withContext ""
            }
        } else {
            resolvedStorageUrlCache.remove(cacheKey)
            failedStorageResolutionCache.remove(cacheKey)
        }

        val existingInFlight = if (!bypassCache) inFlightStorageResolutions[cacheKey] else null
        if (existingInFlight != null && existingInFlight.isActive) {
            return@withContext try {
                existingInFlight.await()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Exception) {
                ""
            }
        }

        val deferred = kotlinx.coroutines.CompletableDeferred<String>()
        inFlightStorageResolutions[cacheKey] = deferred

        val delegate = storageUrlResolverDelegateForTest ?: defaultStorageUrlResolverDelegate
        val logPath = sanitizePathForLog(normalizedPath)

        val resolvedUrl = try {
            var sdkDiagCode = ""
            val sdkUrl = try {
                val candidate = delegate.getSdkDownloadUrl(normalizedPath)
                if (isValidDisplayableCaptainPhoto(candidate)) candidate else ""
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (storageError: Exception) {
                sdkDiagCode = classifyStorageException(storageError)
                safeLogW("Storage SDK read failed [$sdkDiagCode] for '$logPath'; trying merchant-authorized callable")
                ""
            }

            if (sdkUrl.isNotEmpty()) {
                failedStorageResolutionCache.remove(cacheKey)
                cacheResolvedStorageUrl(cacheKey, sdkUrl, resolutionEpoch)
                lastResolutionDiagnostics.remove(cacheKey)
                lastResolutionDiagnostics.remove(normalizedPath)
                sdkUrl
            } else {
                try {
                    val signedUrl = delegate.getAuthorizedCallableUrl(
                        storagePath = normalizedPath,
                        orderId = cleanOrderId.ifBlank { null }
                    )
                    if (isValidDisplayableCaptainPhoto(signedUrl)) {
                        failedStorageResolutionCache.remove(cacheKey)
                        cacheResolvedStorageUrl(cacheKey, signedUrl, resolutionEpoch)
                        lastResolutionDiagnostics.remove(cacheKey)
                        lastResolutionDiagnostics.remove(normalizedPath)
                        signedUrl
                    } else {
                        val diag = listOf(sdkDiagCode, "CALLABLE_EMPTY").filter { it.isNotEmpty() }.joinToString("+")
                        lastResolutionDiagnostics[cacheKey] = diag
                        lastResolutionDiagnostics[normalizedPath] = diag
                        cacheFailedStorageResolution(cacheKey, diag, resolutionEpoch)
                        safeLogW("Authorized callable returned empty/invalid URL [$diag] for '$logPath'")
                        ""
                    }
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (callableError: Exception) {
                    val callDiagCode = classifyStorageException(callableError)
                    val combined = listOf(sdkDiagCode, callDiagCode).filter { it.isNotEmpty() }.joinToString("+")
                    lastResolutionDiagnostics[cacheKey] = combined
                    lastResolutionDiagnostics[normalizedPath] = combined
                    cacheFailedStorageResolution(cacheKey, combined, resolutionEpoch)
                    safeLogE("Authorized image resolution failed [$combined] for '$logPath'")
                    ""
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Release concurrent callers only on cancellation; successful callers
            // must receive the actual URL below.
            deferred.complete("")
            throw ce
        } catch (resolutionError: Exception) {
            safeLogE("Unexpected Storage URL resolution failure for '$logPath': ${classifyStorageException(resolutionError)}")
            deferred.complete("")
            ""
        } finally {
            inFlightStorageResolutions.remove(cacheKey, deferred)
        }

        deferred.complete(resolvedUrl)
        resolvedUrl
    }

    /**
     * Resolves a captain's canonical profile photo (`captains/{captainId}/profile/profile.jpg`),
     * with production-only fallback to alternative extensions if the canonical JPEG is absent.
     */
    suspend fun findCaptainPhotoInStorage(
        captainId: String,
        orderId: String? = null,
        bypassCache: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val cleanId = captainId.trim()
        if (cleanId.isEmpty()) return@withContext ""
        val canonicalProfilePath = "captains/$cleanId/profile/profile.jpg"
        val primary = resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = canonicalProfilePath,
            orderId = orderId,
            bypassCache = bypassCache
        )
        if (primary.isNotEmpty() || storageUrlResolverDelegateForTest != null) {
            return@withContext primary
        }
        val cleanOrderId = orderId?.trim().orEmpty()
        val primaryKey = if (cleanOrderId.isNotEmpty()) "$canonicalProfilePath|$cleanOrderId" else canonicalProfilePath
        val primaryDiag = lastResolutionDiagnostics[primaryKey] ?: lastResolutionDiagnostics[canonicalProfilePath].orEmpty()
        // Never probe alternative extensions when the canonical path was denied by security rules.
        if (isTerminalDeniedDiag(primaryDiag)) {
            return@withContext ""
        }
        val fallbackPaths = listOf(
            "captains/$cleanId/profile/profile.jpeg",
            "captains/$cleanId/profile/profile.png",
            "captains/$cleanId/profile/profile.webp",
            "captains/$cleanId/profile.jpg"
        )
        for (path in fallbackPaths) {
            val resolved = resolveFirebaseStorageDownloadUrl(
                rawPathOrUrl = path,
                orderId = orderId,
                bypassCache = bypassCache
            )
            if (resolved.isNotEmpty()) return@withContext resolved
        }
        ""
    }

    /**
     * Discovers an order receipt image directly under `orders/{orderId}/receipts/` when Firestore
     * marks customer details submitted but does not expose a recognized receipt URL/path field.
     * Returns `Pair(displayableUrl, storagePath)` or empty strings if none found/authorized.
     */
    suspend fun discoverOrderReceiptInStorage(
        orderId: String
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val cleanOrderId = orderId.trim()
        if (cleanOrderId.isEmpty() || storageUrlResolverDelegateForTest != null) {
            return@withContext Pair("", "")
        }
        val folderPath = "orders/$cleanOrderId/receipts"
        val folderCacheKey = "$folderPath|$cleanOrderId"
        if (getActiveNegativeCacheDiag(folderCacheKey) != null) {
            return@withContext Pair("", "")
        }
        val resolutionEpoch = storageUrlCacheEpoch.get()
        for (storageInstance in candidateStorageBuckets()) {
            try {
                val listResult = kotlinx.coroutines.withTimeout(10_000L) {
                    storageInstance.reference.child(folderPath).list(5).await()
                }
                val item = listResult.items.lastOrNull() ?: continue
                val itemPath = item.path.removePrefix("/")
                val resolvedUrl = tryResolveFromStorageRef(item)
                if (isValidDisplayableCaptainPhoto(resolvedUrl)) {
                    failedStorageResolutionCache.remove(folderCacheKey)
                    cacheResolvedStorageUrl("$itemPath|$cleanOrderId", resolvedUrl, resolutionEpoch)
                    return@withContext Pair(resolvedUrl, itemPath)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Throwable) {
                val code = classifyStorageException(e)
                lastResolutionDiagnostics[folderCacheKey] = code
                lastResolutionDiagnostics[folderPath] = code
                cacheFailedStorageResolution(folderCacheKey, code, resolutionEpoch)
                safeLogW("Receipt folder discovery failed [$code] for '$folderPath'")
                val errCode = (e as? com.google.firebase.storage.StorageException)?.errorCode
                if (errCode == com.google.firebase.storage.StorageException.ERROR_NOT_AUTHENTICATED ||
                    errCode == com.google.firebase.storage.StorageException.ERROR_NOT_AUTHORIZED
                ) {
                    break
                }
            }
        }
        Pair("", "")
    }


    /**
     * Checks whether a URL is a legacy external image URL (such as old third-party hosted links)
     * that is still displayed for backward compatibility and eligible for manual migration.
     */
    fun isLegacyExternalUrl(url: String?): Boolean {
        if (!isRemoteHttpUrl(url)) return false
        if (isFirebaseStorageUrl(url)) return false
        val trimmed = url!!.trim().lowercase()
        // Ignore default placeholder unsplash avatars
        if (trimmed.contains("images.unsplash.com")) return false
        return true
    }

    /**
     * Checks whether a URI string points to a newly selected local device file (`content://` or `file://`).
     */
    fun isLocalDeviceUri(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val trimmed = uriString.trim().lowercase()
        return trimmed.startsWith("content://") || trimmed.startsWith("file://")
    }

    /**
     * Pure fail-safe resolution logic for merchant logo updates:
     * - If a new local image upload succeeds, returns the new Firebase Storage downloadUrl & storagePath.
     * - If a new local image upload fails, strictly preserves `existingRemoteUrl` and `existingStoragePath`
     *   so the merchant NEVER loses their previous logo or saves a broken local `content://` URI to Firestore.
     * - If no new local image was selected, preserves the current remote URL.
     */
    fun resolveSafeLogoUpdate(
        existingRemoteUrl: String?,
        existingStoragePath: String?,
        candidateUri: String?,
        uploadResult: Result<StorageUploadResult>?
    ): Pair<String, String> {
        val safeExistingUrl = existingRemoteUrl?.trim().orEmpty()
        val safeExistingPath = existingStoragePath?.trim().orEmpty()
        val candidate = candidateUri?.trim().orEmpty()

        if (candidate.isEmpty()) {
            return Pair(safeExistingUrl, safeExistingPath)
        }

        if (isLocalDeviceUri(candidate)) {
            return if (uploadResult != null && uploadResult.isSuccess) {
                val uploaded = uploadResult.getOrNull()
                if (uploaded != null && isFirebaseStorageUrl(uploaded.downloadUrl)) {
                    Pair(uploaded.downloadUrl, uploaded.storagePath)
                } else {
                    Pair(safeExistingUrl, safeExistingPath)
                }
            } else {
                // Upload failed: preserve the existing remote URL without losing it
                Pair(safeExistingUrl, safeExistingPath)
            }
        }

        // Candidate is already a remote HTTP/HTTPS URL (either Firebase Storage or preserved legacy URL)
        if (isRemoteHttpUrl(candidate)) {
            return Pair(candidate, safeExistingPath)
        }

        return Pair(safeExistingUrl, safeExistingPath)
    }

    /**
     * Reads and compresses a local image URI into a compact JPEG ByteArray using memory-safe
     * `inJustDecodeBounds` + `inSampleSize` decoding so high-resolution receipts never OOM.
     */
    private fun readAndCompressLocalImage(
        context: Context,
        parsedUri: Uri,
        maxDim: Int = 720,
        jpegQuality: Int = 85
    ): ByteArray {
        val rawBytes = context.contentResolver.openInputStream(parsedUri)?.use { it.readBytes() }
            ?: throw IllegalStateException("تعذر فتح ملف الصورة المختارة من الجهاز")
        if (rawBytes.isEmpty()) {
            throw IllegalStateException("ملف الصورة المختار فارغ")
        }

        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val srcW = bounds.outWidth
            val srcH = bounds.outHeight
            var sampleSize = 1
            if (srcW > maxDim || srcH > maxDim) {
                while ((srcW / (sampleSize * 2)) >= maxDim || (srcH / (sampleSize * 2)) >= maxDim) {
                    sampleSize *= 2
                }
            }

            val decodeOptions = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sampleSize
            }
            val originalBitmap = android.graphics.BitmapFactory.decodeByteArray(
                rawBytes,
                0,
                rawBytes.size,
                decodeOptions
            )
            if (originalBitmap != null) {
                val width = originalBitmap.width.coerceAtLeast(1)
                val height = originalBitmap.height.coerceAtLeast(1)
                val scale = minOf(maxDim.toFloat() / width, maxDim.toFloat() / height, 1f)
                val targetW = (width * scale).toInt().coerceAtLeast(1)
                val targetH = (height * scale).toInt().coerceAtLeast(1)
                val scaledBitmap = if (targetW != width || targetH != height) {
                    android.graphics.Bitmap.createScaledBitmap(originalBitmap, targetW, targetH, true)
                } else {
                    originalBitmap
                }
                val out = java.io.ByteArrayOutputStream()
                scaledBitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, jpegQuality, out)
                if (scaledBitmap !== originalBitmap) {
                    scaledBitmap.recycle()
                }
                originalBitmap.recycle()
                out.toByteArray().takeIf { it.isNotEmpty() } ?: rawBytes
            } else {
                rawBytes
            }
        } catch (_: Throwable) {
            rawBytes
        }
    }

    /**
     * Builds a unique immutable receipt object path. The subscription request ID stays the same
     * across resubmissions, while each uploaded image receives a new storage object name.
     */
    fun buildSubscriptionReceiptStoragePath(
        uid: String,
        requestId: String,
        receiptUploadId: String = requestId
    ): String {
        val safeUid = uid.trim()
        val safeReq = requestId.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        val safeUploadId = receiptUploadId.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        require(safeUid.isNotEmpty()) { "معرف التاجر غير صالح" }
        require(safeReq.length >= 6) { "معرف طلب الاشتراك غير صالح" }
        require(safeUploadId.length in 6..110) { "معرف رفع الإيصال غير صالح" }
        require(safeUploadId.startsWith(safeReq)) { "معرف رفع الإيصال لا يرتبط بطلب الاشتراك" }
        return "merchants/$safeUid/subscription_receipts/$safeUploadId.jpg"
    }

    /**
     * Uploads a Vodafone Cash transfer receipt image EXCLUSIVELY to Firebase Storage
     * under a unique `merchants/{uid}/subscription_receipts/{uploadId}.jpg` path.
     * Never uses external third-party image hosts.
     */
    suspend fun uploadSubscriptionReceiptImage(
        context: Context,
        uid: String,
        requestId: String,
        localUriString: String
    ): Result<StorageUploadResult> = withContext(Dispatchers.IO) {
        if (uid.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("معرف التاجر (UID) غير صالح"))
        }
        if (requestId.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("معرف طلب الاشتراك غير صالح"))
        }
        if (!isLocalDeviceUri(localUriString)) {
            return@withContext Result.failure(IllegalArgumentException("يرجى اختيار صورة إيصال صالحة من الجهاز"))
        }

        val receiptUploadId = "${requestId}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().replace("-", "").take(8)}"
        val storagePath = try {
            buildSubscriptionReceiptStoragePath(uid, requestId, receiptUploadId)
        } catch (e: IllegalArgumentException) {
            return@withContext Result.failure(e)
        }
        val parsedUri = Uri.parse(localUriString)

        val compressedBytes = try {
            // Preserve crisp legibility of Vodafone Cash receipt text/reference numbers up to 1280px
            readAndCompressLocalImage(context, parsedUri, maxDim = 1280, jpegQuality = 88)
        } catch (readEx: Exception) {
            safeLogE("Failed to read local receipt image $localUriString: ${readEx.message}", readEx)
            return@withContext Result.failure(readEx)
        }

        if (compressedBytes.size > 10 * 1024 * 1024) {
            return@withContext Result.failure(IllegalStateException("حجم صورة الإيصال يتجاوز الحد المسموح به (10 ميجابايت)"))
        }

        val storage = Firebase.storage
        try {
            storage.maxUploadRetryTimeMillis = 20_000L
            storage.maxOperationRetryTimeMillis = 15_000L
        } catch (_: Throwable) {}

        val storageRef = storage.reference.child(storagePath)
        val metadata = StorageMetadata.Builder()
            .setContentType("image/jpeg")
            .setCustomMetadata("merchantUid", uid)
            .setCustomMetadata("requestId", requestId)
            .setCustomMetadata("paymentMethod", "vodafone_cash_manual")
            .setCustomMetadata("source", "firebase_storage_official")
            .build()

        return@withContext try {
            val taskSnapshot = kotlinx.coroutines.withTimeout(30_000L) {
                storageRef.putBytes(compressedBytes, metadata).await()
            }
            val downloadUrl = kotlinx.coroutines.withTimeout(10_000L) {
                storageRef.downloadUrl.await().toString()
            }
            if (!isFirebaseStorageUrl(downloadUrl)) {
                throw IllegalStateException("تعذر التحقق من رابط الإيصال على Firebase Storage")
            }
            cacheResolvedStorageUrl(storagePath, downloadUrl)
            safeLogD("Uploaded subscription receipt to Firebase Storage ($storagePath)")
            Result.success(
                StorageUploadResult(
                    downloadUrl = downloadUrl,
                    storagePath = storagePath,
                    sizeBytes = taskSnapshot.totalByteCount.coerceAtLeast(compressedBytes.size.toLong())
                )
            )
        } catch (storageEx: Exception) {
            safeLogE("Firebase Storage receipt upload failed for $storagePath: ${storageEx.message}", storageEx)
            Result.failure(storageEx)
        }
    }

    /**
     * Uploads a newly selected local image exclusively to Firebase Storage under `merchants/{uid}/profile.jpg`.
     * Returns failure if the upload or download URL retrieval fails so callers can surface the error
     * instead of silently losing the logo or saving a non-Storage placeholder.
     */
    suspend fun uploadMerchantProfileImage(
        context: Context,
        uid: String,
        localUriString: String
    ): Result<StorageUploadResult> = withContext(Dispatchers.IO) {
        if (uid.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("معرف التاجر (UID) غير صالح"))
        }
        if (!isLocalDeviceUri(localUriString)) {
            return@withContext Result.failure(IllegalArgumentException("الرابط المحدد ليس ملفاً محلياً للرفع"))
        }

        val storagePath = "merchants/$uid/profile.jpg"
        val parsedUri = Uri.parse(localUriString)

        val compressedBytes = try {
            readAndCompressLocalImage(context, parsedUri)
        } catch (readEx: Exception) {
            safeLogE("Failed to read local image $localUriString: ${readEx.message}", readEx)
            return@withContext Result.failure(readEx)
        }

        val storage = Firebase.storage
        try {
            storage.maxUploadRetryTimeMillis = 15_000L
            storage.maxOperationRetryTimeMillis = 10_000L
        } catch (_: Throwable) {}

        val storageRef = storage.reference.child(storagePath)
        val metadata = StorageMetadata.Builder()
            .setContentType("image/jpeg")
            .setCustomMetadata("merchantUid", uid)
            .setCustomMetadata("source", "firebase_storage_official")
            .build()

        return@withContext try {
            val taskSnapshot = kotlinx.coroutines.withTimeout(25_000L) {
                storageRef.putBytes(compressedBytes, metadata).await()
            }
            val downloadUrl = kotlinx.coroutines.withTimeout(10_000L) {
                storageRef.downloadUrl.await().toString()
            }
            if (!isFirebaseStorageUrl(downloadUrl)) {
                throw IllegalStateException("تعذر استخراج رابط تحميل صالح من Firebase Storage")
            }
            cacheResolvedStorageUrl(storagePath, downloadUrl)
            safeLogD("Uploaded merchant logo to Firebase Storage ($storagePath)")
            Result.success(
                StorageUploadResult(
                    downloadUrl = downloadUrl,
                    storagePath = storagePath,
                    sizeBytes = taskSnapshot.totalByteCount.coerceAtLeast(compressedBytes.size.toLong())
                )
            )
        } catch (storageEx: Exception) {
            safeLogE("Firebase Storage upload failed for $storagePath: ${storageEx.message}", storageEx)
            Result.failure(storageEx)
        }
    }

    /**
     * Explicit, safe 6-step migration of a single legacy external image to Firebase Storage.
     * NEVER called automatically without explicit user/caller invocation.
     *
     * Steps enforced:
     * 1. Fetch old image bytes from legacy URL.
     * 2. Upload image bytes to Firebase Storage (`merchants/{uid}/profile.jpg`).
     * 3. Verify upload succeeded (`totalByteCount > 0`).
     * 4. Verify new image download URL is readable.
     * 5. Update image URL and `storagePath` only in `merchants/{uid}`.
     * 6. Retain `legacyImageBackupUrl` until all steps succeed; log result and support retry on failure.
     */
    suspend fun migrateLegacyImageSafely(
        merchantUid: String,
        legacyImageUrl: String,
        fetcher: suspend (String) -> ByteArray = ::downloadImageBytesFromUrl,
        uploader: suspend (String, ByteArray) -> StorageUploadResult = ::uploadBytesToFirebaseStorage,
        urlVerifier: suspend (String) -> Boolean = ::verifyUrlIsReadable,
        firestoreUpdater: suspend (String, String, String, String) -> Unit = ::updateFirestoreWithMigratedImage
    ): ImageMigrationRecord = withContext(Dispatchers.IO) {
        val recordId = "${merchantUid}_${legacyImageUrl.hashCode()}"
        val previousRecord = migrationAuditLog[recordId]
        val attempt = (previousRecord?.attemptCount ?: 0) + 1

        var currentStep = MigrationStepStatus.PENDING
        fun updateRecord(
            step: MigrationStepStatus,
            newUrl: String? = null,
            path: String? = null,
            err: String? = null
        ): ImageMigrationRecord {
            currentStep = step
            val rec = ImageMigrationRecord(
                id = recordId,
                merchantUid = merchantUid,
                legacyUrl = legacyImageUrl,
                newFirebaseUrl = newUrl,
                storagePath = path,
                status = step,
                errorMessage = err,
                attemptCount = attempt,
                timestampMs = System.currentTimeMillis()
            )
            migrationAuditLog[recordId] = rec
            return rec
        }

        if (merchantUid.isBlank() || !isRemoteHttpUrl(legacyImageUrl)) {
            return@withContext updateRecord(
                step = MigrationStepStatus.FAILED,
                err = "رابط الصورة القديمة أو معرف التاجر غير صالح للترحيل"
            )
        }

        if (isFirebaseStorageUrl(legacyImageUrl)) {
            return@withContext updateRecord(
                step = MigrationStepStatus.SUCCESS,
                newUrl = legacyImageUrl,
                path = "merchants/$merchantUid/profile.jpg"
            )
        }

        try {
            // 1. جلب الصورة القديمة
            val imageBytes = fetcher(legacyImageUrl)
            if (imageBytes.isEmpty()) {
                throw IllegalStateException("فشل جلب بيانات الصورة القديمة (الملف فارغ)")
            }
            updateRecord(MigrationStepStatus.FETCHED_OLD_IMAGE)

            // 2. رفعها إلى Firebase Storage
            val uploadResult = uploader(merchantUid, imageBytes)
            updateRecord(
                step = MigrationStepStatus.UPLOADED_TO_STORAGE,
                newUrl = uploadResult.downloadUrl,
                path = uploadResult.storagePath
            )

            // 3. التأكد من نجاح الرفع
            if (uploadResult.sizeBytes <= 0L || !isFirebaseStorageUrl(uploadResult.downloadUrl)) {
                throw IllegalStateException("فشل التحقق من سلامة الرفع إلى Firebase Storage")
            }
            updateRecord(
                step = MigrationStepStatus.VERIFIED_UPLOAD,
                newUrl = uploadResult.downloadUrl,
                path = uploadResult.storagePath
            )

            // 4. التأكد من إمكانية قراءة الصورة الجديدة
            val isReadable = urlVerifier(uploadResult.downloadUrl)
            if (!isReadable) {
                throw IllegalStateException("تعذر التحقق من إمكانية قراءة رابط Firebase Storage الجديد")
            }
            updateRecord(
                step = MigrationStepStatus.VERIFIED_READABLE_URL,
                newUrl = uploadResult.downloadUrl,
                path = uploadResult.storagePath
            )

            // 5 & 6. تحديث رابط الصورة في Firestore بعد نجاح جميع الخطوات مع الاحتفاظ بالرابط القديم كنسخة احتياطية
            firestoreUpdater(
                merchantUid,
                uploadResult.downloadUrl,
                uploadResult.storagePath,
                legacyImageUrl
            )
            updateRecord(
                step = MigrationStepStatus.UPDATED_FIRESTORE,
                newUrl = uploadResult.downloadUrl,
                path = uploadResult.storagePath
            )

            safeLogD("Migration succeeded for $merchantUid -> ${uploadResult.storagePath}")
            return@withContext updateRecord(
                step = MigrationStepStatus.SUCCESS,
                newUrl = uploadResult.downloadUrl,
                path = uploadResult.storagePath
            )
        } catch (e: Exception) {
            safeLogE("Migration failed at step $currentStep for $merchantUid: ${e.message}", e)
            return@withContext updateRecord(
                step = MigrationStepStatus.FAILED,
                err = e.localizedMessage ?: e.message ?: "فشل ترحيل الصورة"
            )
        }
    }

    private fun downloadImageBytesFromUrl(urlString: String): ByteArray {
        val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            requestMethod = "GET"
            doInput = true
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code عند جلب الصورة القديمة")
            }
            connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun uploadBytesToFirebaseStorage(
        merchantUid: String,
        bytes: ByteArray
    ): StorageUploadResult {
        val storagePath = "merchants/$merchantUid/profile.jpg"
        val storageRef = Firebase.storage.reference.child(storagePath)
        val metadata = StorageMetadata.Builder()
            .setContentType("image/jpeg")
            .setCustomMetadata("merchantUid", merchantUid)
            .setCustomMetadata("migrated", "true")
            .build()
        val snapshot = storageRef.putBytes(bytes, metadata).await()
        val downloadUrl = storageRef.downloadUrl.await().toString()
        return StorageUploadResult(
            downloadUrl = downloadUrl,
            storagePath = storagePath,
            sizeBytes = snapshot.totalByteCount
        )
    }

    private fun verifyUrlIsReadable(urlString: String): Boolean {
        if (!isFirebaseStorageUrl(urlString)) return false
        return try {
            val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
            }
            try {
                connection.responseCode in 200..299
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun updateFirestoreWithMigratedImage(
        merchantUid: String,
        newDownloadUrl: String,
        storagePath: String,
        legacyBackupUrl: String
    ) {
        val firestore = Firebase.firestore
        firestore.collection("merchants").document(merchantUid)
            .set(
                hashMapOf(
                    "logo" to newDownloadUrl,
                    "logoUrl" to newDownloadUrl,
                    "photoUrl" to newDownloadUrl,
                    "storagePath" to storagePath,
                    "legacyImageBackupUrl" to legacyBackupUrl,
                    "imageMigratedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ),
                SetOptions.merge()
            )
            .await()
    }
}
