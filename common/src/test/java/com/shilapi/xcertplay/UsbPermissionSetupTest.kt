package com.shilapi.xcertplay

import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.ComponentName
import android.os.Looper
import android.os.Process
import android.provider.Settings
import com.shilapi.xcertplay.adb.LocalAdb
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, qualifiers = "en")
class UsbPermissionSetupTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val permissions get() = UsbPermissionSetup.Permission.entries

    @Before fun reset() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, null)
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        ShadowSettings.setCanDrawOverlays(false)
        shadowOf(context).denyPermissions("android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.MANAGE_APP_OPS_MODES")
    }

    @Test fun listedServiceWithoutGlobalAccessibilityIsNotVerified() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "${context.packageName}/com.shilapi.xcertplay.UsbAutoConfirmService")
        assertFalse(UsbPermissionSetup.Permission.ACCESSIBILITY.granted(context))
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        assertTrue(UsbPermissionSetup.Permission.ACCESSIBILITY.granted(context))
    }

    @Test fun existingPermissionsDoNotRequireAnAdbConnection() {
        var created = false
        val operation = UsbPermissionSetup.Operation(context, { created = true; FakeClient() }) { true }
        assertTrue(operation.run().complete)
        assertFalse(created)
    }

    @Test fun directGrantsFinishWithoutCreatingAnAdbClient() {
        val allowed = mutableSetOf<UsbPermissionSetup.Permission>()
        var created = false
        val operation = UsbPermissionSetup.Operation(context,
            factory = { created = true; FakeClient() },
            directGrant = { allowed += it }, granted = { it in allowed })
        val result = operation.run()
        assertTrue(result.complete)
        assertEquals(permissions.toSet(), allowed)
        assertFalse(created)
    }

    @Test fun onlyMissingPermissionsUseAdbAfterPartialDirectGrants() {
        val allowed = mutableSetOf<UsbPermissionSetup.Permission>()
        val client = FakeClient().apply { onCommand = { allowed += UsbPermissionSetup.Permission.OVERLAY } }
        val operation = UsbPermissionSetup.Operation(context, { client },
            directGrant = { if (it != UsbPermissionSetup.Permission.OVERLAY) allowed += it },
            granted = { it in allowed })
        assertTrue(operation.run().complete)
        assertEquals(1, client.commands.size)
        assertTrue(client.commands.single().contains("SYSTEM_ALERT_WINDOW"))
    }

    @Test fun directGrantExceptionFallsBackToVerifiedAdbGrants() {
        val allowed = mutableSetOf<UsbPermissionSetup.Permission>()
        val client = FakeClient().apply { onCommand = { allowed += permissions[commands.size - 1] } }
        val operation = UsbPermissionSetup.Operation(context, { client },
            directGrant = { throw SecurityException("系统拒绝直接授权") }, granted = { it in allowed })
        assertTrue(operation.run().complete)
        assertEquals(3, client.commands.size)
    }

    @Test fun unverifiedDirectGrantsStillRequireAdbAndNeverClaimSuccess() {
        val client = FakeClient().apply { access = LocalAdb.Access.UNREACHABLE }
        val operation = UsbPermissionSetup.Operation(context, { client }, directGrant = {}, granted = { false })
        val result = operation.run()
        assertFalse(result.complete)
        assertEquals(LocalAdb.Access.UNREACHABLE, result.access)
        assertTrue(client.closed)
    }

    @Test fun cancellingDirectGrantsStopsBeforeAdbAndFurtherGrants() {
        var created = false
        val attempted = mutableListOf<UsbPermissionSetup.Permission>()
        lateinit var operation: UsbPermissionSetup.Operation
        operation = UsbPermissionSetup.Operation(context,
            factory = { created = true; FakeClient() },
            directGrant = { attempted += it; operation.cancel() }, granted = { false })
        val result = operation.run()
        assertFalse(result.complete)
        assertTrue(result.verified.isEmpty())
        assertEquals(listOf(UsbPermissionSetup.Permission.ACCESSIBILITY), attempted)
        assertFalse(created)
    }

    @Test @Config(sdk = [28, 29])
    fun directAccessibilityGrantPreservesOtherServicesAndEnablesGlobalSwitch() {
        shadowOf(context).grantPermissions("android.permission.WRITE_SECURE_SETTINGS")
        val other = "car.package/.Service"
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, other)
        UsbPermissionSetup.grantDirect(context, UsbPermissionSetup.Permission.ACCESSIBILITY)
        val target = ComponentName(context, UsbAutoConfirmService::class.java).flattenToString()
        assertEquals("$other:$target", Settings.Secure.getString(context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
        assertTrue(UsbPermissionSetup.Permission.ACCESSIBILITY.granted(context))
        UsbPermissionSetup.grantDirect(context, UsbPermissionSetup.Permission.ACCESSIBILITY)
        assertEquals("$other:$target", Settings.Secure.getString(context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
    }

    @Test fun directAccessibilityGrantDoesNotDuplicateShortComponentNames() {
        shadowOf(context).grantPermissions("android.permission.WRITE_SECURE_SETTINGS")
        val serviceContext = object : android.content.ContextWrapper(context) {
            override fun getPackageName() = "com.shilapi.xcertplay"
        }
        val short = ComponentName(serviceContext, UsbAutoConfirmService::class.java).flattenToShortString()
        assertTrue(short.contains("/."))
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, short)
        UsbPermissionSetup.grantDirect(serviceContext, UsbPermissionSetup.Permission.ACCESSIBILITY)
        assertEquals(short, Settings.Secure.getString(context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
    }

    @Test fun directAccessibilityGrantRejectsMalformedListsWithoutWriting() {
        shadowOf(context).grantPermissions("android.permission.WRITE_SECURE_SETTINGS")
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "Permission denied")
        assertThrows(IllegalStateException::class.java) {
            UsbPermissionSetup.grantDirect(context, UsbPermissionSetup.Permission.ACCESSIBILITY)
        }
        assertEquals("Permission denied", Settings.Secure.getString(context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
        assertEquals(0, Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0))
    }

    @Test @Config(sdk = [28, 29])
    fun directAppOpsGrantOnlyChangesThisAppsRequestedOps() {
        shadowOf(context).grantPermissions("android.permission.MANAGE_APP_OPS_MODES")
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val otherUid = Process.myUid() + 1
        val otherPackage = "other.package"
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, otherUid, otherPackage, AppOpsManager.MODE_IGNORED)
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName,
            AppOpsManager.MODE_IGNORED)
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, Process.myUid(), context.packageName,
            AppOpsManager.MODE_IGNORED)
        UsbPermissionSetup.grantDirect(context, UsbPermissionSetup.Permission.USAGE)
        assertTrue(UsbPermissionSetup.Permission.USAGE.granted(context))
        assertEquals(AppOpsManager.MODE_IGNORED, appOps.checkOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
            Process.myUid(), context.packageName))
        UsbPermissionSetup.grantDirect(context, UsbPermissionSetup.Permission.OVERLAY)
        assertEquals(AppOpsManager.MODE_ALLOWED, appOps.checkOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
            Process.myUid(), context.packageName))
        assertEquals(AppOpsManager.MODE_IGNORED, appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
            otherUid, otherPackage))
    }

    @Test fun systemPermissionEnablesAccessibilityWithoutAdbWhenMapPermissionsAreReady() {
        shadowOf(context).grantPermissions("android.permission.WRITE_SECURE_SETTINGS")
        ShadowSettings.setCanDrawOverlays(true)
        val appOps = context.getSystemService(AppOpsManager::class.java)
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName,
            AppOpsManager.MODE_ALLOWED)
        var created = false
        val operation = UsbPermissionSetup.Operation(context, factory = { created = true; FakeClient() })
        assertTrue(operation.run().complete)
        assertTrue(UsbPermissionSetup.Permission.ACCESSIBILITY.granted(context))
        assertFalse(created)
    }

    @Test fun ordinaryInstallDoesNotWriteSecureSettingsOrAppOpsDirectly() {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName,
            AppOpsManager.MODE_IGNORED)
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, Process.myUid(), context.packageName,
            AppOpsManager.MODE_IGNORED)
        permissions.forEach { UsbPermissionSetup.grantDirect(context, it) }
        assertNull(Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES))
        assertFalse(UsbPermissionSetup.Permission.ACCESSIBILITY.granted(context))
        for (op in listOf(AppOpsManager.OPSTR_GET_USAGE_STATS, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW)) {
            assertEquals(AppOpsManager.MODE_IGNORED, appOps.checkOpNoThrow(op, Process.myUid(), context.packageName))
        }
    }

    @Test fun unapprovedConnectionDoesNotRunAnyGrant() {
        val client = FakeClient().apply { access = LocalAdb.Access.NOT_APPROVED }
        val result = operation(client).run()
        assertEquals(LocalAdb.Access.NOT_APPROVED, result.access)
        assertTrue(client.commands.isEmpty())
        assertFalse(result.complete)
        assertTrue(client.closed)
    }

    @Test fun transportFailureAndEmptyOutputNeverClaimSuccess() {
        for (reply in listOf(null, "", "DIPLAY_PERMISSION_EXIT:1")) {
            val client = FakeClient().apply { output = reply }
            val result = operation(client).run()
            assertEquals(permissions.toSet(), result.commandsFailed)
            assertFalse(result.complete)
        }
    }

    @Test fun successfulShellWithoutRuntimePermissionDoesNotClaimSuccess() {
        val result = operation(FakeClient()).run()
        assertTrue(result.commandsFailed.isEmpty())
        assertTrue(result.verified.values.none { it })
        assertFalse(result.complete)
    }

    @Test fun preexistingUsagePermissionDoesNotHideOtherFailures() {
        val client = FakeClient().apply { output = null }
        val result = operation(client) { it == UsbPermissionSetup.Permission.USAGE }.run()
        assertTrue(result.verified.getValue(UsbPermissionSetup.Permission.USAGE))
        assertFalse(result.verified.getValue(UsbPermissionSetup.Permission.ACCESSIBILITY))
        assertFalse(result.verified.getValue(UsbPermissionSetup.Permission.OVERLAY))
        assertEquals(2, client.commands.size)
        assertFalse(result.complete)
    }

    @Test fun successRequiresEachRuntimeGrantAndSuccessfulCommand() {
        val allowed = mutableSetOf<UsbPermissionSetup.Permission>()
        val client = FakeClient().apply {
            onCommand = { allowed += permissions[commands.size - 1] }
        }
        val result = operation(client) { it in allowed }.run()
        assertTrue(result.complete)
        assertEquals(3, client.commands.size)
    }

    @Test fun cancelBeforeClientCreationDoesNoWork() {
        var created = false
        val operation = UsbPermissionSetup.Operation(context, { created = true; FakeClient() }) { false }
        operation.cancel()
        assertFalse(operation.run().complete)
        assertFalse(created)
    }

    @Test fun cancelDuringHandshakeStopsAllGrants() {
        val client = FakeClient()
        val operation = operation(client)
        client.onConnect = operation::cancel
        assertFalse(operation.run().complete)
        assertTrue(client.cancelled)
        assertTrue(client.commands.isEmpty())
    }

    @Test fun cancelDuringFirstGrantPreventsUsageAndOverlayRequests() {
        val client = FakeClient()
        val operation = operation(client)
        client.onCommand = { operation.cancel() }
        val result = operation.run()
        assertEquals(1, client.commands.size)
        assertTrue(client.cancelled)
        assertTrue(result.verified.isEmpty())
        assertFalse(result.complete)
    }

    @Test fun accessibilityCommandPreservesExistingServicesAndAvoidsDuplicates() {
        val target = "${context.packageName}/com.shilapi.xcertplay.UsbAutoConfirmService"
        for (initial in listOf("other.package/.Service", "other.package/.Service:$target", "null", "")) {
            val actual = runAccessibilityCommand(initial)
            val expected = if (initial.isBlank() || initial == "null") target
                else if (initial.contains(target)) initial else "$initial:$target"
            assertEquals(expected, actual.trim())
        }
    }

    @Test fun failedOrMalformedServiceReadNeverReplacesExistingList() {
        assertEquals("UNCHANGED", runAccessibilityCommand("other.package/.Service", readFails = true).trim())
        assertEquals("UNCHANGED", runAccessibilityCommand("Permission denied").trim())
    }

    @Test fun manualCommandUsesTheSamePreservingGrantAndIncludesOverlay() {
        val command = UsbPermissionSetup.manualCommand(context.packageName)
        assertTrue(command.contains("settings get secure enabled_accessibility_services"))
        assertTrue(command.contains("GET_USAGE_STATS allow"))
        assertTrue(command.contains("SYSTEM_ALERT_WINDOW allow"))
        // Execute the exact copied command using an adb shell fixture, including its outer quoting.
        val target = "${context.packageName}/com.shilapi.xcertplay.UsbAutoConfirmService"
        val script = shellFixture("other.package/.Service") +
            "\nadb() { shift; eval \"\$1\"; }; $command; printf '%s' \"\$saved\""
        assertEquals("other.package/.Service:$target", runShell(script).trim())
    }

    @Test fun progressCancelUnblocksWorkerAndSuppressesLateDialogs() = cancelledUiAttempt {
        it.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test fun activityStopCancelsWorkerAndSuppressesLateDialogs() = cancelledUiAttempt { _, activity ->
        DiPlayActivity::class.java.getDeclaredMethod("onStop").apply { isAccessible = true }.invoke(activity)
    }

    @Test fun activityDestroyCancelsWorkerAndSuppressesLateDialogs() = cancelledUiAttempt { _, activity ->
        DiPlayActivity::class.java.getDeclaredMethod("onDestroy").apply { isAccessible = true }.invoke(activity)
    }

    private fun cancelledUiAttempt(cancel: (AlertDialog) -> Unit) = cancelledUiAttempt { dialog, _ -> cancel(dialog) }

    private fun cancelledUiAttempt(cancel: (AlertDialog, DiPlayActivity) -> Unit) {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        activity.setTheme(android.R.style.Theme_Material_NoActionBar)
        val client = FakeClient().apply { block = true }
        activity.usbPermissionOperationFactory = { operation(client) }
        DiPlayActivity::class.java.getDeclaredMethod("autoApplyPermissions").apply { isAccessible = true }.invoke(activity)
        val progress = ShadowAlertDialog.getLatestAlertDialog()
        try {
            assertTrue(client.entered.await(3, TimeUnit.SECONDS))
            cancel(progress, activity)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(client.cancelled)
            assertFalse(progress.isShowing)
            assertTrue(client.finished.await(3, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(progress, ShadowAlertDialog.getLatestAlertDialog())
            assertEquals(1, client.commands.size)
        } finally {
            client.cancel()
        }
    }

    private fun operation(client: FakeClient, granted: (UsbPermissionSetup.Permission) -> Boolean = { false }) =
        UsbPermissionSetup.Operation(context, { client }, directGrant = {}, granted = granted)

    private fun shellFixture(initial: String, readFails: Boolean = false): String =
        """current='$initial'; saved=UNCHANGED;
            settings() {
                if [ "${'$'}1" = get ]; then ${if (readFails) "return 1" else "printf '%s' \"${'$'}current\""};
                elif [ "${'$'}3" = enabled_accessibility_services ]; then saved="${'$'}4"; fi;
            };
            appops() { return 0; };""".trimIndent()

    private fun runAccessibilityCommand(initial: String, readFails: Boolean = false): String = runShell(
        shellFixture(initial, readFails) + "\n( " + UsbPermissionSetup.command(
            UsbPermissionSetup.Permission.ACCESSIBILITY, context.packageName) +
            "; printf '%s' \"\$saved\" ); result=\$?; if [ \"\$result\" != 0 ]; then printf UNCHANGED; fi;"
    )

    @Test fun shellHarnessPreservesQuotedArgumentsAndLiteralMetacharacters() {
        assertEquals("two words\n\"quoted\"\n\$literal", runShell(
            "printf '%s\\n' 'two words' '\"quoted\"'; printf '%s' '\$literal'",
        ))
    }

    private fun runShell(script: String): String {
        val gitShell = File(System.getenv("ProgramFiles") ?: "C:/Program Files", "Git/bin/sh.exe")
        val shell = System.getenv("DIPLAY_TEST_SHELL")
            ?: if (File.separatorChar == '\\' && gitShell.isFile) gitShell.absolutePath else "sh"
        // Windows reconstructs the -c argument and can strip its embedded quotes.
        // Stdin delivers the exact Android shell command, without a host command-line parser.
        val process = ProcessBuilder(shell).redirectErrorStream(true).start()
        try {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(script + "\n") }
            assertTrue(process.waitFor(3, TimeUnit.SECONDS))
            return process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            process.destroy()
        }
    }

    private class FakeClient : UsbPermissionSetup.Client {
        var access = LocalAdb.Access.READY
        var output: String? = "DIPLAY_PERMISSION_EXIT:0"
        var onConnect: () -> Unit = {}
        var onCommand: (String) -> Unit = {}
        var block = false
        @Volatile var cancelled = false
        @Volatile var closed = false
        val commands = CopyOnWriteArrayList<String>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        override fun connect(): LocalAdb.Access { onConnect(); return access }
        override fun shell(command: String): String? {
            commands += command
            entered.countDown()
            onCommand(command)
            if (block) assertTrue(release.await(3, TimeUnit.SECONDS))
            return if (cancelled) null else output
        }
        override fun cancel() { cancelled = true; release.countDown() }
        override fun close() { closed = true; finished.countDown() }
    }
}
