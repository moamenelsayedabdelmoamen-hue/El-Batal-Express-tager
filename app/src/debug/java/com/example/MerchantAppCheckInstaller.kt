package com.example

import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseException
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory

/**
 * Debug builds use the debug provider. Register the generated debug token in
 * Firebase Console > App Check > Apps before testing protected services.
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
                .installAppCheckProviderFactory(DebugAppCheckProviderFactory.getInstance())
            isInstalled = true
            lastInstallFailure = null
            Log.i(TAG, "Debug App Check provider installed.")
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
            "Failed to install Debug App Check provider; server-side enforcement remains active.",
            error
        )
        return false
    }
}

