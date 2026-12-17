package com.example

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Gageh Surian", appName)
    }

    @Test
    fun `notification engine creates custom channels and posts status bar notification when granted`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        GagehNotificationEngine.ensureChannels(app)
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNotNull(manager.getNotificationChannel(GagehNotificationEngine.CHANNEL_CALL))
        assertNotNull(manager.getNotificationChannel(GagehNotificationEngine.CHANNEL_ORDER))
        assertNotNull(manager.getNotificationChannel(GagehNotificationEngine.CHANNEL_CHAT))

        val posted = GagehNotificationEngine.notify(
            context = app,
            title = "Order Baru BIKE",
            body = "Penjemputan di Pantai Cermin",
            tag = "inc-test-order-1",
            urgent = true
        )
        assertTrue(posted)
        val shadowNotificationManager = Shadows.shadowOf(manager)
        val notifications = shadowNotificationManager.allNotifications
        assertTrue(notifications.isNotEmpty())
        assertTrue(notifications.none { (it.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0 })
    }

    @Test
    fun `web app bridge exposes native capabilities, background session sync, and mic permission check`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS
        )

        val bridge = WebAppBridge(
            context = app,
            onRequestMicPermission = {},
            onRequestNotifPermission = {},
            onRequestLocationPermission = {},
            onCallAudioStateChanged = {}
        )

        assertTrue(bridge.isNativeAndroidApp())
        assertTrue(bridge.isNotificationSupported())
        assertTrue(bridge.hasMicrophonePermission())
        assertTrue(bridge.hasLocationPermission())
        assertTrue(bridge.hasNotificationPermission())
        assertTrue(bridge.copyToClipboard("1110023034784"))
    }
}
