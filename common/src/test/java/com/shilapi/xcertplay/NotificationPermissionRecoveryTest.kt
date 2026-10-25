package com.shilapi.xcertplay

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import androidx.activity.result.ActivityResultLauncher
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36], manifest = Config.NONE, qualifiers = "en")
@LooperMode(LooperMode.Mode.PAUSED)
class NotificationPermissionRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @Before fun prepare() {
        app.getSharedPreferences("diplay", 0).edit().clear().commit()
        app.getSharedPreferences("xcertplay_airplay", 0).edit().clear().commit()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        CarPlayBackgroundSession.clear()
        DiPlayPreferences.saveAutoConnect(app, false)
        DiPlayPreferences.savePhone(app, "00:11:22:33:44:55", "Test")
        AirPlayPersistence.saveWirelessHotspotMode(app, WirelessHotspotMode.WIFI_P2P)
    }
    @After fun cleanup() { CarPlayBackgroundSession.clear() }

    @Test fun usbAllowedAfterRecreation() = recover(false, PackageManager.PERMISSION_GRANTED, false)
    @Test fun usbDeniedAfterRecreationStillUsesUsb() = recover(false, PackageManager.PERMISSION_DENIED, false)
    @Test fun cachedUsbResultIsConsumedOnceBeforeResume() = recover(false, PackageManager.PERMISSION_DENIED, true)
    @Test fun wirelessRecoveryKeepsWireless() = recover(true, PackageManager.PERMISSION_GRANTED, false)

    @Test fun permissionResultWithoutPendingOperationDoesNotConnect() {
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "home")).create()
        val activity = controller.get()
        ReflectionHelpers.setField(activity, "setupError", null)
        controller.start().resume()
        try {
            val launcher = ReflectionHelpers.getField<ActivityResultLauncher<String>>(activity, "notificationPermission")
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            val request = shadowOf(activity).lastRequestedPermission
            consumeSingleNotificationPermissionLaunch(activity)
            app.getSharedPreferences("diplay", 0).edit().putBoolean("notification_asked", true).commit()
            activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun alreadyGrantedPermissionKeepsImmediateUsbPath() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "home")).create()
        val activity = controller.get()
        ReflectionHelpers.setField(activity, "setupError", null)
        controller.start().resume()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(activity, "connect", ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
            assertFalse(AirPlayPersistence.loadWirelessEnabled(app))
            assertEquals(CarPlayHostActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
            assertNull(shadowOf(activity).nextStartedActivity)
        } finally { controller.pause().stop().destroy() }
    }

    /** Permission UI is a legitimate activity launch, but must occur exactly once and request only notifications. */
    private fun consumeSingleNotificationPermissionLaunch(activity: DiPlayActivity) {
        val permissionIntent = shadowOf(activity).nextStartedActivity
        assertNotNull("the permission request must launch its UI", permissionIntent)
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", permissionIntent!!.action)
        // Robolectric's permission-controller package is fixed; the framework getter is hidden
        // from the public compile SDK. Keep the exact target check rather than filtering launches.
        assertEquals("org.robolectric.permissioncontroller", permissionIntent.`package`)
        assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            permissionIntent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES"))
        // Do not filter the queue: any additional permission UI or projection here is a failure.
        assertNull("no duplicate permission request or premature projection", shadowOf(activity).nextStartedActivity)
    }

    private fun recover(wireless: Boolean, answer: Int, cached: Boolean) {
        val old = Robolectric.buildActivity(DiPlayActivity::class.java, Intent().putExtra("page", "home")).create()
        ReflectionHelpers.setField(old.get(), "setupError", null)
        old.start().resume()
        ReflectionHelpers.callInstanceMethod<Void>(old.get(), "connect", ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, wireless))
        val request = shadowOf(old.get()).lastRequestedPermission
        assertNotNull(request)
        assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions)
        consumeSingleNotificationPermissionLaunch(old.get())
        // A second click must neither replace the intent nor bypass the pending permission.
        ReflectionHelpers.callInstanceMethod<Void>(old.get(), "connect", ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, !wireless))
        assertNull(shadowOf(old.get()).nextStartedActivity)
        old.pause().stop()
        if (cached) old.get().onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(answer))
        val state = Bundle()
        old.saveInstanceState(state).destroy()
        // Default auto-connect must not compete with the restored operation.
        DiPlayPreferences.saveAutoConnect(app, true)
        DiPlayPreferences.saveDefaultConnectionMode(app, DefaultConnectionMode.WIRELESS)
        val next = Robolectric.buildActivity(DiPlayActivity::class.java, Intent(Intent.ACTION_MAIN)).create(state)
        ReflectionHelpers.setField(next.get(), "setupError", null)
        try {
            next.start()
            if (!cached) next.get().onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(answer))
            next.resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(wireless, AirPlayPersistence.loadWirelessEnabled(app))
            assertEquals(CarPlayHostActivity::class.java.name, shadowOf(next.get()).nextStartedActivity?.component?.className)
            next.get().onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(answer))
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowOf(next.get()).nextStartedActivity)
            // A result to the destroyed host must also be inert.
            old.get().onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(answer))
            assertNull(shadowOf(old.get()).nextStartedActivity)
        } finally { next.pause().stop().destroy() }
    }
}
