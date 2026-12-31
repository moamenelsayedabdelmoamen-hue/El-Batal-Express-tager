package com.example

import android.app.Application

/**
 * Installs the build-appropriate Firebase App Check provider before app components
 * start making Firebase requests.
 */
class MerchantApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        MerchantAppCheckInstaller.install()
    }
}
