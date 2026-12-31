package com.example

import android.app.Application
import android.util.Log
import com.google.firebase.FirebaseApp

/**
 * Installs App Check before app components make Firebase requests.
 * Robolectric/unit-test environments may not initialize Firebase; skip only
 * in that case so tests that do not configure Firebase can still run.
 */
class MerchantApplication : Application() {
    companion object {
        private const val TAG = "MerchantApplication"

        @Volatile
        var isAppCheckInstalled: Boolean = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        val firebaseApp = FirebaseApp.getApps(this).firstOrNull()
            ?: try {
                FirebaseApp.initializeApp(this)
            } catch (e: IllegalStateException) {
                Log.e(TAG, "FirebaseApp initialization failed (IllegalStateException)", e)
                null
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "FirebaseApp initialization failed (IllegalArgumentException)", e)
                null
            }

        if (firebaseApp == null) {
            isAppCheckInstalled = false
            Log.w(TAG, "FirebaseApp is not initialized; skipping App Check installation.")
            return
        }

        isAppCheckInstalled = MerchantAppCheckInstaller.install(firebaseApp)
        com.example.notification.MerchantMessagingService.initializeCooldownStore(this)
    }
}

