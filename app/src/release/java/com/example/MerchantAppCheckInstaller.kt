package com.example

import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseException
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory

/**
 * Release builds use Play Integrity. Distribution through Google Play and the
 * correct Play signing certificate configuration are required for production.
 */
internal object MerchantAppCheckInstaller {
    private const val TAG = "MerchantAppCheck"

    @Volatile
    var isInstalled: Boolean = false
        private set

    @Volatile
    var lastInstallFailure: String? = null
        private set

    fun install(firebaseApp: FirebaseApp): Boolean {
        return try {
            FirebaseAppCheck.getInstance(firebaseApp)
                .installAppCheckProviderFactory(PlayIntegrityAppCheckProviderFactory.getInstance())
            isInstalled = true
            lastInstallFailure = null
            Log.i(TAG, "Play Integrity App Check provider installed.")
            true
        } catch (e: IllegalStateException) {
            recordFailure(e)
        } catch (e: IllegalArgumentException) {
            recordFailure(e)
        } catch (e: SecurityException) {
            recordFailure(e)
        } catch (e: FirebaseException) {
            recordFailure(e)
        }
    }

    private fun recordFailure(error: Exception): Boolean {
        isInstalled = false
        lastInstallFailure = error::class.java.simpleName
        Log.e(
            TAG,
            "Failed to install Play Integrity App Check provider; server-side enforcement remains active.",
            error
        )
        return false
    }
}

