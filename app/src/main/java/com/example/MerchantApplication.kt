package com.example

import android.app.Application
import com.google.firebase.FirebaseApp

/**
 * Installs App Check before app components make Firebase requests.
 * Robolectric/unit-test environments may not initialize Firebase; skip only
 * in that case so tests that do not configure Firebase can still run.
 */
class MerchantApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (FirebaseApp.getApps(this).isNotEmpty()) {
            MerchantAppCheckInstaller.install()
        }
    }
}
