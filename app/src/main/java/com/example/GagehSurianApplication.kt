package com.example

import android.app.Application

class GagehSurianApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching { GagehNotificationEngine.init(this) }
        runCatching { FcmTokenManager.ensureFirebaseInitialized(this) }
        runCatching { FcmTokenManager.prefetchToken(this) }
    }
}
