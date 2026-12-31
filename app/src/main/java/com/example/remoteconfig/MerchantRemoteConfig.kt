package com.example.remoteconfig

import android.content.Context
import android.util.Log
import com.google.firebase.remoteconfig.ConfigUpdate
import com.google.firebase.remoteconfig.ConfigUpdateListener
import com.google.firebase.remoteconfig.ConfigUpdateListenerRegistration
import com.google.firebase.remoteconfig.FirebaseRemoteConfig
import com.google.firebase.remoteconfig.FirebaseRemoteConfigException
import com.google.firebase.remoteconfig.FirebaseRemoteConfigSettings

/**
 * Centralized client-side access to the merchant app's Firebase Remote Config controls.
 *
 * Safe defaults intentionally keep the merchant app available if Remote Config cannot be
 * reached. Operational switches are convenience controls; order authorization and all
 * business-critical validation must remain enforced by trusted backend logic.
 */
data class MerchantRemoteConfigSnapshot(
    val merchantAppEnabled: Boolean = true,
    val ordersEnabled: Boolean = true,
    val maintenanceMode: Boolean = false,
    val maintenanceMessage: String = "التطبيق متوقف مؤقتًا لإجراء بعض التحسينات. نعتذر عن الإزعاج وسنعود للعمل قريبًا.",
    val forceUpdate: Boolean = false,
    val minimumAppVersion: String = "0",
    val appUpdateUrl: String = "",
    val updateRequired: Boolean = false
)

object MerchantRemoteConfig {
    private const val TAG = "MerchantRemoteConfig"
    private const val FETCH_INTERVAL_SECONDS = 60L * 60L

    private val defaults: Map<String, Any> = mapOf(
        "merchant_app_enabled" to true,
        "orders_enabled" to true,
        "maintenance_mode" to false,
        "maintenance_message" to "التطبيق متوقف مؤقتًا لإجراء بعض التحسينات. نعتذر عن الإزعاج وسنعود للعمل قريبًا.",
        "force_update" to false,
        "minimum_app_version" to "0",
        "app_update_url" to ""
    )

    fun start(
        context: Context,
        onUpdated: (MerchantRemoteConfigSnapshot) -> Unit
    ): ConfigUpdateListenerRegistration {
        val remoteConfig = FirebaseRemoteConfig.getInstance()
        val settings = FirebaseRemoteConfigSettings.Builder()
            .setMinimumFetchIntervalInSeconds(FETCH_INTERVAL_SECONDS)
            .build()

        val registration = remoteConfig.addOnConfigUpdateListener(object : ConfigUpdateListener {
            override fun onUpdate(configUpdate: ConfigUpdate) {
                remoteConfig.activate().addOnCompleteListener { task ->
                    if (!task.isSuccessful) {
                        Log.w(TAG, "Could not activate real-time Remote Config update", task.exception)
                    }
                    onUpdated(readSnapshot(context, remoteConfig))
                }
            }

            override fun onError(error: FirebaseRemoteConfigException) {
                Log.w(TAG, "Real-time Remote Config listener error: ${error.message}", error)
            }
        })

        remoteConfig.setDefaultsAsync(defaults)
            .addOnCompleteListener {
                remoteConfig.setConfigSettingsAsync(settings)
                    .addOnCompleteListener {
                        remoteConfig.fetchAndActivate()
                            .addOnCompleteListener { task ->
                                if (!task.isSuccessful) {
                                    Log.w(TAG, "Remote Config fetch failed; using cached/default values", task.exception)
                                }
                                onUpdated(readSnapshot(context, remoteConfig))
                            }
                    }
            }
        return registration
    }

    private fun readSnapshot(
        context: Context,
        remoteConfig: FirebaseRemoteConfig
    ): MerchantRemoteConfigSnapshot {
        val minimumVersion = remoteConfig.getString("minimum_app_version").ifBlank { "0" }
        val currentVersion = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
        }.getOrDefault("0")
        val forceUpdate = remoteConfig.getBoolean("force_update")

        return MerchantRemoteConfigSnapshot(
            merchantAppEnabled = remoteConfig.getBoolean("merchant_app_enabled"),
            ordersEnabled = remoteConfig.getBoolean("orders_enabled"),
            maintenanceMode = remoteConfig.getBoolean("maintenance_mode"),
            maintenanceMessage = remoteConfig.getString("maintenance_message").ifBlank {
                defaults.getValue("maintenance_message") as String
            },
            forceUpdate = forceUpdate,
            minimumAppVersion = minimumVersion,
            appUpdateUrl = remoteConfig.getString("app_update_url").trim(),
            updateRequired = forceUpdate || isVersionLowerThan(currentVersion, minimumVersion)
        )
    }

    internal fun isVersionLowerThan(current: String, minimum: String): Boolean {
        val currentParts = Regex("\\d+").findAll(current).map { it.value.toIntOrNull() ?: 0 }.toList()
        val minimumParts = Regex("\\d+").findAll(minimum).map { it.value.toIntOrNull() ?: 0 }.toList()
        if (minimumParts.isEmpty()) return false

        val count = maxOf(currentParts.size, minimumParts.size)
        for (index in 0 until count) {
            val currentPart = currentParts.getOrElse(index) { 0 }
            val minimumPart = minimumParts.getOrElse(index) { 0 }
            if (currentPart != minimumPart) return currentPart < minimumPart
        }
        return false
    }
}
