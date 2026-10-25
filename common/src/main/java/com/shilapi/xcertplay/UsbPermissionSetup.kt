package com.shilapi.xcertplay

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import com.shilapi.xcertplay.adb.AdbKeys
import com.shilapi.xcertplay.adb.LocalAdb
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit settings action; connection startup never grants these permissions. */
internal object UsbPermissionSetup {
    // Keep wheel-service rebinding and explicit USB setup from overwriting each other's service list.
    internal val accessibilityLock = Any()
    enum class Permission {
        ACCESSIBILITY, USAGE, OVERLAY;

        fun granted(context: Context): Boolean = runCatching {
            when (this) {
                ACCESSIBILITY -> UsbAutoConfirmService.isEnabled(context) &&
                    Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
                USAGE -> HomeScreenMonitor.hasAccess(context)
                OVERLAY -> Settings.canDrawOverlays(context)
            }
        }.getOrDefault(false)
    }

    fun snapshot(context: Context): Map<Permission, Boolean> = Permission.entries.associateWith { it.granted(context) }

    internal interface Client : Closeable {
        fun connect(): LocalAdb.Access
        fun shell(command: String): String?
        fun cancel()
    }

    private class AdbClient(context: Context) : Client {
        private val adb = LocalAdb(AdbKeys.load(context))
        override fun connect() = adb.connect(mayAsk = true)
        override fun shell(command: String) = synchronized(accessibilityLock) { adb.shell(command) }
        override fun cancel() = adb.cancelPendingOperations()
        override fun close() = adb.close()
    }

    data class Result(
        val access: LocalAdb.Access,
        val verified: Map<Permission, Boolean>,
        val commandsFailed: Set<Permission> = emptySet(),
    ) {
        val complete: Boolean get() = access == LocalAdb.Access.READY && commandsFailed.isEmpty() &&
            verified.size == Permission.entries.size && verified.values.all { it }
    }

    /** 仅由用户主动授权流程调用；普通安装缺少管理权限时仍使用 ADB。 */
    internal fun grantDirect(context: Context, permission: Permission) {
        when (permission) {
            Permission.ACCESSIBILITY -> {
                if (context.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") !=
                    PackageManager.PERMISSION_GRANTED) return
                synchronized(accessibilityLock) {
                    val resolver = context.contentResolver
                    val current = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    val services = current?.takeUnless { it.isBlank() || it == "null" }?.split(':').orEmpty()
                    check(services.all { ComponentName.unflattenFromString(it) != null }) {
                        "无法读取有效的无障碍服务列表"
                    }
                    val target = ComponentName(context, UsbAutoConfirmService::class.java)
                    val updated = if (services.any { ComponentName.unflattenFromString(it) == target }) services
                        else services + target.flattenToString()
                    check(Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        updated.joinToString(":"))) { "无法保存无障碍服务列表" }
                    check(Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)) {
                        "无法开启无障碍服务"
                    }
                }
            }
            Permission.USAGE, Permission.OVERLAY -> {
                if (context.checkSelfPermission("android.permission.MANAGE_APP_OPS_MODES") !=
                    PackageManager.PERMISSION_GRANTED) return
                val appOps = context.getSystemService(AppOpsManager::class.java)
                val op = if (permission == Permission.USAGE) AppOpsManager.OPSTR_GET_USAGE_STATS
                    else AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW
                // 平台签名安装可调用系统 AppOps 接口；拒绝或不可用时由 Operation 回退到 ADB。
                AppOpsManager::class.java.getMethod("setMode", String::class.java, Int::class.javaPrimitiveType,
                    String::class.java, Int::class.javaPrimitiveType)
                    .invoke(appOps, op, Process.myUid(), context.packageName, AppOpsManager.MODE_ALLOWED)
            }
        }
    }

    class Operation(
        private val context: Context,
        private val factory: () -> Client = { AdbClient(context) },
        private val directGrant: (Permission) -> Unit = { grantDirect(context, it) },
        private val granted: (Permission) -> Boolean = { it.granted(context) },
    ) {
        private val cancelled = AtomicBoolean(false)
        private val lock = Any()
        private var client: Client? = null
        val isCancelled: Boolean get() = cancelled.get()

        fun cancel() {
            cancelled.set(true)
            // Cancellation closes the socket without waiting for a synchronized ADB read.
            synchronized(lock) { client }?.cancel()
        }

        fun run(): Result {
            var access = LocalAdb.Access.UNREACHABLE
            val failed = mutableSetOf<Permission>()
            if (isCancelled) return Result(access, emptyMap())
            for (permission in Permission.entries) {
                if (isCancelled) return Result(access, emptyMap())
                if (!granted(permission)) {
                    runCatching { directGrant(permission) }.onFailure {
                        Log.w("LynkPlay-Permissions", "直接授权失败：$permission，将尝试 ADB", it)
                    }
                }
            }
            if (isCancelled) return Result(access, emptyMap())
            val directVerified = Permission.entries.associateWith { granted(it) }
            if (directVerified.values.all { it }) return Result(LocalAdb.Access.READY, directVerified)
            runCatching {
                factory().use { adb ->
                    synchronized(lock) {
                        client = adb
                        if (isCancelled) adb.cancel()
                    }
                    if (isCancelled) return@use
                    access = adb.connect()
                    if (access != LocalAdb.Access.READY || isCancelled) return@use
                    for (permission in Permission.entries) {
                        if (isCancelled) break
                        if (granted(permission)) continue
                        val command = command(permission, context.packageName)
                        if (isCancelled) break
                        val output = adb.shell(withExitStatus(command))
                        if (isCancelled) break
                        if (output?.lineSequence()?.lastOrNull() != "$EXIT_MARKER:0") failed += permission
                    }
                }
            }.onFailure { failed += Permission.entries }
            synchronized(lock) { client = null }
            val verified = if (isCancelled) emptyMap() else Permission.entries.associateWith {
                runCatching { granted(it) }.getOrDefault(false)
            }
            return Result(access, verified, failed)
        }
    }

    private const val EXIT_MARKER = "DIPLAY_PERMISSION_EXIT"

    private fun withExitStatus(command: String): String =
        "( $command ); result=\$?; printf '\\n$EXIT_MARKER:%s\\n' \"\$result\""

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Read and append in the device shell; neither path replaces the other enabled services. */
    internal fun command(permission: Permission, packageName: String): String {
        require(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+").matches(packageName))
        val pkg = quote(packageName)
        return when (permission) {
            Permission.USAGE -> "appops set $pkg GET_USAGE_STATS allow"
            Permission.OVERLAY -> "appops set $pkg SYSTEM_ALERT_WINDOW allow"
            Permission.ACCESSIBILITY -> {
                val service = quote("$packageName/com.shilapi.xcertplay.UsbAutoConfirmService")
                """current=${'$'}(settings get secure enabled_accessibility_services) || exit 1;
                    case "${'$'}current" in null|"") current="";; esac;
                    case "${'$'}current" in *[!a-zA-Z0-9_./:${'$'}]*) exit 1;; esac;
                    service=$service;
                    case ":${'$'}current:" in *":${'$'}service:"*) ;; *)
                        if [ -n "${'$'}current" ]; then current="${'$'}current:${'$'}service"; else current="${'$'}service"; fi;;
                    esac;
                    settings put secure enabled_accessibility_services "${'$'}current" &&
                    settings put secure accessibility_enabled 1""".trimIndent().replace("\n", " ")
            }
        }
    }

    fun manualCommand(packageName: String): String = Permission.entries.joinToString(" && ") {
        "adb shell ${quote(command(it, packageName))}"
    }
}
