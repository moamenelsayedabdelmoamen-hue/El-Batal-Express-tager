package com.example.ui.components

import android.content.Context
import android.util.Log
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.example.storage.FirebaseStorageManager
import com.example.ui.theme.Primary

private const val TAG = "OrderMediaUI"

/**
 * Memoizes the Coil ImageRequest (or decoded Base64 payload) so frequent recompositions
 * such as 1-second ETA countdown timers never re-decode images or restart network fetches.
 * When [retryNonce] > 0, Coil memory/disk caches are bypassed to recover from expired URLs.
 */
@Composable
fun rememberOrderImageModel(
    context: Context,
    imageSource: String,
    retryNonce: Int = 0
): Any? {
    return remember(context, imageSource, retryNonce) {
        val trimmed = imageSource.trim()
        if (trimmed.isEmpty()) {
            ""
        } else {
            val decodedOrUrl = FirebaseStorageManager.resolveDisplayableImageModel(trimmed)
            if (decodedOrUrl is String && FirebaseStorageManager.isRemoteHttpUrl(decodedOrUrl)) {
                ImageRequest.Builder(context)
                    .data(decodedOrUrl)
                    .crossfade(true)
                    .apply {
                        if (retryNonce > 0) {
                            memoryCachePolicy(CachePolicy.DISABLED)
                            diskCachePolicy(CachePolicy.DISABLED)
                        }
                    }
                    .build()
            } else {
                decodedOrUrl
            }
        }
    }
}

/**
 * Displays an order receipt image uploaded by the captain with:
 * - Direct support for HTTPS/Firebase Storage download URLs and raw Storage paths
 * - Automatic resolution when only [receiptStoragePath] is persisted on the order
 * - Loading indicator while resolving Storage URL or fetching via Coil
 * - One automatic silent refresh (bypassing cache) on HTTP/Storage error (e.g. expired signed URL)
 * - Graceful Arabic error state with an accessible 48dp Retry button
 */
@Composable
fun OrderReceiptImageCard(
    orderId: String,
    receiptImageUrl: String,
    receiptStoragePath: String,
    modifier: Modifier = Modifier,
    height: Dp = 180.dp,
    borderColor: Color = Primary.copy(alpha = 0.6f),
    zoomLabel: String = "🔍 اضغط للتكبير",
    onRetryResolve: ((orderId: String, storagePath: String) -> Unit)? = null,
    onClickFullScreen: (resolvedUrl: String) -> Unit
) {
    val context = LocalContext.current
    val cleanOrderId = orderId.trim()
    val effectiveStoragePath = remember(receiptStoragePath, receiptImageUrl) {
        receiptStoragePath.trim()
            .ifBlank { FirebaseStorageManager.extractStoragePathFromUrl(receiptImageUrl) }
    }

    var resolvedUrl by remember(cleanOrderId, receiptImageUrl, effectiveStoragePath) {
        mutableStateOf(
            receiptImageUrl.trim()
                .takeIf { FirebaseStorageManager.isValidDisplayableOrderReceipt(it) }
                .orEmpty()
        )
    }
    var isResolvingUrl by remember(cleanOrderId, receiptImageUrl, effectiveStoragePath) {
        mutableStateOf(resolvedUrl.isBlank() && effectiveStoragePath.isNotBlank())
    }
    var isCoilLoading by remember(resolvedUrl) { mutableStateOf(false) }
    var hasLoadError by remember(cleanOrderId, receiptImageUrl, effectiveStoragePath) {
        mutableStateOf(false)
    }
    var autoRefreshAttempted by remember(cleanOrderId, effectiveStoragePath) {
        mutableStateOf(false)
    }
    var resolveTriggerNonce by remember(cleanOrderId, effectiveStoragePath) { mutableIntStateOf(0) }
    var lastErrorDiagCode by remember(cleanOrderId, receiptImageUrl, effectiveStoragePath) {
        mutableStateOf("")
    }

    // Single guarded resolver: runs on initial mount (when only storagePath is present),
    // once automatically on Coil error (e.g. expired signed URL), or on explicit Retry click.
    LaunchedEffect(cleanOrderId, effectiveStoragePath, resolveTriggerNonce, receiptImageUrl) {
        if (resolveTriggerNonce == 0) {
            val currentDirect = receiptImageUrl.trim()
                .takeIf { FirebaseStorageManager.isValidDisplayableOrderReceipt(it) }
                .orEmpty()
            if (currentDirect.isNotBlank()) {
                resolvedUrl = currentDirect
                isResolvingUrl = false
                hasLoadError = false
                lastErrorDiagCode = ""
                return@LaunchedEffect
            }
        }
        if (effectiveStoragePath.isBlank()) {
            isResolvingUrl = false
            hasLoadError = resolvedUrl.isBlank()
            if (hasLoadError && lastErrorDiagCode.isBlank()) {
                lastErrorDiagCode = "NO_STORAGE_PATH"
            }
            return@LaunchedEffect
        }

        isResolvingUrl = true
        hasLoadError = false
        val fetched = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
            rawPathOrUrl = effectiveStoragePath,
            orderId = cleanOrderId.ifBlank { null },
            bypassCache = resolveTriggerNonce > 0
        )
        isResolvingUrl = false
        if (fetched.isNotBlank() && FirebaseStorageManager.isValidDisplayableOrderReceipt(fetched)) {
            resolvedUrl = fetched
            hasLoadError = false
            lastErrorDiagCode = ""
        } else {
            hasLoadError = true
            lastErrorDiagCode = FirebaseStorageManager.getLastResolutionDiagnostic(effectiveStoragePath)
                .ifBlank { "RESOLVE_EMPTY" }
            Log.w(
                TAG,
                "Receipt URL resolution returned empty [$lastErrorDiagCode] for order=${cleanOrderId.take(24)} path=${FirebaseStorageManager.sanitizePathForLog(effectiveStoragePath)}"
            )
        }
    }

    val imageModel = rememberOrderImageModel(
        context = context,
        imageSource = resolvedUrl,
        retryNonce = resolveTriggerNonce
    )
    val canOpenFullScreen = resolvedUrl.isNotBlank() && !hasLoadError && !isResolvingUrl

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .border(1.5.dp, borderColor, RoundedCornerShape(12.dp))
            .testTag("order_receipt_image_${cleanOrderId.ifBlank { "current" }}")
            .let { mod ->
                if (canOpenFullScreen) mod.clickable { onClickFullScreen(resolvedUrl) } else mod
            },
        contentAlignment = Alignment.Center
    ) {
        if (resolvedUrl.isNotBlank() && !hasLoadError && !isResolvingUrl) {
            AsyncImage(
                model = imageModel,
                contentDescription = "صورة إيصال الطلب",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                onLoading = { isCoilLoading = true },
                onSuccess = {
                    isCoilLoading = false
                    hasLoadError = false
                },
                onError = { errorState ->
                    isCoilLoading = false
                    val throwable = errorState.result.throwable
                    val httpCode = (throwable as? coil.network.HttpException)?.response?.code
                    val coilCode = if (httpCode != null) "COIL_HTTP_$httpCode" else "COIL_${throwable.javaClass.simpleName}"
                    Log.w(
                        TAG,
                        "Receipt image load failed [$coilCode] for order=${cleanOrderId.take(24)} path=${FirebaseStorageManager.sanitizePathForLog(effectiveStoragePath)}"
                    )
                    if (!autoRefreshAttempted && effectiveStoragePath.isNotBlank()) {
                        autoRefreshAttempted = true
                        isResolvingUrl = true
                        hasLoadError = false
                        resolveTriggerNonce += 1
                    } else {
                        lastErrorDiagCode = coilCode
                        hasLoadError = true
                    }
                }
            )
        }

        if (isResolvingUrl || (isCoilLoading && !hasLoadError)) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.78f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp),
                    strokeWidth = 2.5.dp,
                    color = Primary
                )
                Text(
                    text = "جاري تحميل صورة الإيصال...",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        } else if (hasLoadError) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "تعذر تحميل صورة الإيصال",
                    tint = Color(0xFFE65100),
                    modifier = Modifier.size(24.dp)
                )
                Text(
                    text = "تعذر تحميل صورة الإيصال. تحقق من الاتصال بالإنترنت وحاول مرة أخرى.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                if (lastErrorDiagCode.isNotBlank()) {
                    Text(
                        text = "رمز التشخيص: $lastErrorDiagCode",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                        textAlign = TextAlign.Center
                    )
                }
                OutlinedButton(
                    onClick = {
                        autoRefreshAttempted = false
                        hasLoadError = false
                        isResolvingUrl = true
                        resolveTriggerNonce += 1
                        if (effectiveStoragePath.isNotBlank()) {
                            onRetryResolve?.invoke(cleanOrderId, effectiveStoragePath)
                        }
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("retry_receipt_image_${cleanOrderId.ifBlank { "current" }}"),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, Primary)
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "إعادة تحميل صورة الإيصال",
                        tint = Primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "إعادة المحاولة",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = Primary
                    )
                }
            }
        } else if (canOpenFullScreen) {
            Surface(
                color = Color.Black.copy(alpha = 0.65f),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
            ) {
                Text(
                    text = zoomLabel,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

/**
 * Full-screen preview dialog for captain photos or order receipts with loading, error,
 * and cache-bypassing retry support.
 */
@Composable
fun FullScreenOrderImageDialog(
    title: String? = null,
    imageUrl: String,
    storagePath: String = "",
    orderId: String = "",
    contentDescription: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val effectivePath = remember(storagePath, imageUrl) {
        storagePath.trim().ifBlank { FirebaseStorageManager.extractStoragePathFromUrl(imageUrl) }
    }
    var currentUrl by remember(imageUrl) { mutableStateOf(imageUrl.trim()) }
    var isLoading by remember(currentUrl) { mutableStateOf(true) }
    var hasError by remember(currentUrl) { mutableStateOf(false) }
    var retryNonce by remember(imageUrl, effectivePath) { mutableIntStateOf(0) }

    LaunchedEffect(retryNonce) {
        if (retryNonce > 0 && effectivePath.isNotBlank()) {
            isLoading = true
            hasError = false
            val refreshed = FirebaseStorageManager.resolveFirebaseStorageDownloadUrl(
                rawPathOrUrl = effectivePath,
                orderId = orderId.trim().ifBlank { null },
                bypassCache = true
            )
            if (refreshed.isNotBlank()) {
                currentUrl = refreshed
            } else {
                isLoading = false
                hasError = true
            }
        }
    }

    val model = rememberOrderImageModel(
        context = context,
        imageSource = currentUrl,
        retryNonce = retryNonce
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            Button(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text("إغلاق")
            }
        },
        title = title?.let {
            {
                Text(
                    text = it,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(360.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)),
                contentAlignment = Alignment.Center
            ) {
                if (currentUrl.isNotBlank() && !hasError) {
                    AsyncImage(
                        model = model,
                        contentDescription = contentDescription,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                        onLoading = { isLoading = true },
                        onSuccess = {
                            isLoading = false
                            hasError = false
                        },
                        onError = { err ->
                            isLoading = false
                            hasError = true
                            Log.w(
                                TAG,
                                "Full-screen image failed path=${FirebaseStorageManager.sanitizePathForLog(effectivePath)} err=${err.result.throwable.javaClass.simpleName}"
                            )
                        }
                    )
                }

                if (isLoading && !hasError) {
                    CircularProgressIndicator(color = Primary)
                } else if (hasError) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "تعذر عرض الصورة",
                            tint = Color(0xFFE65100),
                            modifier = Modifier.size(30.dp)
                        )
                        Text(
                            text = "تعذر تحميل الصورة بالحجم الكامل.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        OutlinedButton(
                            onClick = {
                                hasError = false
                                retryNonce += 1
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "إعادة المحاولة",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("إعادة المحاولة", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        },
        shape = RoundedCornerShape(16.dp)
    )
}
