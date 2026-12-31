package com.example.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.graphics.BitmapFactory
import android.app.PendingIntent
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.R

object NotificationHelper {
    private const val CHANNEL_ID = "order_status_channel"
    private const val CHANNEL_NAME = "Order Status Updates"

    fun showOutForDeliveryNotification(context: Context, destination: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w("NotificationHelper", "POST_NOTIFICATIONS permission not granted, skipping system tray notification")
                    return
                }
            }

            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifications when order status changes to Out for Delivery"
                }
                notificationManager.createNotificationChannel(channel)
            }

            val title = context.getString(R.string.notification_out_for_delivery_title)
            val body = context.getString(R.string.notification_out_for_delivery_body, destination)

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(System.currentTimeMillis().toInt(), notification)
        } catch (e: Exception) {
            Log.e("NotificationHelper", "Failed to show notification: ${e.message}", e)
        }
    }

    fun showNewOrderNotification(
        context: Context,
        orderId: String,
        restaurantName: String,
        distanceKm: Double,
        fee: String
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w("NotificationHelper", "POST_NOTIFICATIONS permission not granted, skipping notification")
                    return
                }
            }

            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifications for Auto Dispatch and Order Updates"
                    enableVibration(true)
                }
                notificationManager.createNotificationChannel(channel)
            }

            val title = "طلب توصيل جديد 🛵"
            val distFormatted = if (distanceKm > 0) " (${String.format(java.util.Locale.US, "%.1f", distanceKm)} كم)" else ""
            val body = "تم إسناد طلب جديد من $restaurantName$distFormatted بقيمة $fee. انقر لعرض التفاصيل والبدء بالتوصيل!"

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(orderId.hashCode(), notification)
        } catch (e: Exception) {
            Log.e("NotificationHelper", "Failed to show new order notification: ${e.message}", e)
        }
    }

    fun showNoInternetNotification(context: Context, action: String = "المتابعة") {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w("NotificationHelper", "POST_NOTIFICATIONS permission not granted for network alert")
                    return
                }
            }

            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val networkChannelId = "network_alert_channel"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    networkChannelId,
                    "تنبيهات الاتصال بالإنترنت",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "تنبيهات عند انقطاع الاتصال بالإنترنت"
                    enableVibration(true)
                }
                notificationManager.createNotificationChannel(channel)
            }

            val title = "⚠️ لا يوجد اتصال بالإنترنت"
            val body = "أنت غير متصل بالإنترنت حالياً! يرجى التحقق من اتصال الشبكة (Wi-Fi أو بيانات الهاتف) لـ $action."

            val notification = NotificationCompat.Builder(context, networkChannelId)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(8888, notification)
        } catch (e: Exception) {
            Log.e("NotificationHelper", "Failed to show no internet notification: ${e.message}", e)
        }
    }

    fun showSubscriptionSyncNotification(
        context: Context,
        title: String,
        body: String,
        notificationId: Int = System.currentTimeMillis().toInt()
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.w("NotificationHelper", "POST_NOTIFICATIONS permission not granted for subscription alert")
                    return
                }
            }

            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val subChannelId = "subscription_sync_channel"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    subChannelId,
                    "تحديثات اشتراك الباقة",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "تنبيهات تفعيل وإيقاف وتجديد اشتراك التاجر"
                    enableVibration(true)
                }
                notificationManager.createNotificationChannel(channel)
            }

            val notification = NotificationCompat.Builder(context, subChannelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(notificationId, notification)
        } catch (e: Exception) {
            Log.e("NotificationHelper", "Failed to show subscription notification: ${e.message}", e)
        }
    }

    /**
     * Displays a server-originated merchant event in the Android notification shade.
     * Notification channels are user-controlled after creation; the app never overrides
     * a user's sound, vibration, or importance preferences.
     */
    fun ensurePushChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channels = listOf(
            NotificationChannel("merchant_orders_channel", "الطلبات والتوصيل", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "الطلبات الجديدة وتحديثات الكابتن وحالة التوصيل"
                enableVibration(true)
            },
            NotificationChannel("subscription_sync_channel", "تحديثات اشتراك الباقة", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "تفعيل ورفض وتجديد وتنبيهات انتهاء الاشتراك"
                enableVibration(true)
            },
            NotificationChannel("merchant_account_channel", "تنبيهات الحساب والإدارة", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "الإيصالات وتأكيد البيانات والتنبيهات الإدارية المهمة"
                enableVibration(true)
            }
        )
        manager.createNotificationChannels(channels)
    }

    fun showRemoteEventNotification(
        context: Context,
        type: String,
        title: String,
        body: String,
        notificationId: Int,
        orderId: String? = null,
        inboxNotificationId: String? = null,
        imageUrl: String? = null
    ) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                Log.w("NotificationHelper", "Notification permission not granted; cannot show remote event")
                return
            }
            ensurePushChannels(context)
            val normalizedType = type.trim().uppercase(java.util.Locale.ROOT)
            val channelId = when {
                normalizedType.startsWith("SUBSCRIPTION_") -> "subscription_sync_channel"
                normalizedType.contains("ORDER") || normalizedType.contains("CAPTAIN") ||
                    normalizedType.contains("DELIVERY") || normalizedType.contains("COURIER") -> "merchant_orders_channel"
                else -> "merchant_account_channel"
            }
            val openAppIntent = Intent(context, com.example.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra(
                    com.example.MainActivity.EXTRA_START_DESTINATION,
                    if (normalizedType == "ADMIN_NOTIFICATION") com.example.MainActivity.START_DESTINATION_INBOX
                    else com.example.MainActivity.START_DESTINATION_DASHBOARD
                )
                if (!orderId.isNullOrBlank()) putExtra("notification_order_id", orderId)
                if (!inboxNotificationId.isNullOrBlank()) putExtra("merchant_notification_id", inboxNotificationId)
                putExtra("notification_type", type)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                notificationId,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // FCM delivers the same image in the background notification payload.
            // When the app is foregrounded, load the optional image for a BigPicture notification.
            val imageBitmap = imageUrl?.takeIf { it.startsWith("https://") }?.let { url ->
                runCatching {
                    val connection = java.net.URL(url).openConnection().apply {
                        connectTimeout = 4_000
                        readTimeout = 4_000
                    }
                    connection.getInputStream().use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
            }
            val builder = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title.ifBlank { "البطل إكسبريس" })
                .setContentText(body)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
            if (imageBitmap != null) {
                builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(imageBitmap).setSummaryText(body))
            } else {
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
            }
            val notification = builder.build()
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(notificationId, notification)
        } catch (e: Exception) {
            Log.e("NotificationHelper", "Failed to show remote event notification: ${e.message}", e)
        }
    }

}
