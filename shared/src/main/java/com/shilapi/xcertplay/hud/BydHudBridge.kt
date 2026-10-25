package com.shilapi.xcertplay.hud

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Publishes CarPlay route arrows, distance and street to BYD's native windshield HUD. */
internal object BydHudBridge {
    private const val TAG = "DiPlay-BYD-HUD"
    private const val SOMEIP_PACKAGE = "com.ts.car.someip.service"
    private const val SOMEIP_CLASS = "com.ts.car.someip.service.manager.SomeIpServerService"
    private const val SOMEIP_ACTION = "com.ts.car.someip.SomeIpServerService"
    private const val SOMEIP_TOKEN = "ts.car.someip.sdk.ISomeIpServerInterface"
    private const val CALLBACK_TOKEN = "ts.car.someip.sdk.ISomeIpCallback"
    private const val SERVICE_ID = BydHudProtocol.SERVICE_TOPIC
    private const val HUD_TOPIC = BydHudProtocol.NAVIGATION_TOPIC
    private const val TX_REGISTER_CALLBACK = 1
    private const val TX_START_SERVICE = 4
    private const val TX_FIRE_EVENT = 6
    private const val ICON_ASSET_DIR = "byd-hud-icons"

    private val callbacks = Executors.newSingleThreadExecutor { task ->
        Thread(task, "diplay-hud-callback").apply { isDaemon = true }
    }
    private val lock = Any()
    private var elapsedRealtime: () -> Long = SystemClock::elapsedRealtime
    private var routeNanoTime: () -> Long = System::nanoTime
    private val route = BydHudRouteState(nanoTime = { routeNanoTime() })
    private var context: Context? = null
    private var binder: IBinder? = null
    private var binding = false
    private var started = false
    private var registered = false
    private var connectionGeneration = 0L
    private var startFailures = 0
    private var nextStartAtMillis = 0L
    private var senderStarted = false
    private var guidanceSentLogged = false
    private var showing = false
    private var lastSendResult: Int? = null
    private var icons: Map<Int, ByteArray>? = null
    private var refusedBinds = 0
    private var nextBindAtMillis = 0L

    // The gateway pings registered callbacks and drops registrations that do not answer like an AIDL stub.
    private fun callback(generation: Long): Binder = object : Binder() {
        private val readyQueued = AtomicBoolean(false)
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
            INTERFACE_TRANSACTION -> { reply?.writeString(CALLBACK_TOKEN); true }
            FIRST_CALL_TRANSACTION -> {
                data.enforceInterface(CALLBACK_TOKEN)
                reply?.writeNoException()
                reply?.writeInt(0)
                true
            }
            FIRST_CALL_TRANSACTION + 1 -> {
                data.enforceInterface(CALLBACK_TOKEN)
                val ready = data.readInt() != 0
                // Never call back into the gateway (or acquire lock) on its Binder thread.
                // A callback may arrive synchronously during registration/start.
                if (ready && readyQueued.compareAndSet(false, true)) {
                    onGatewayCallback {
                        try {
                            if (generation == connectionGeneration && registered && !started) {
                                ensureStartedLocked()
                                sendCurrentLocked()
                            }
                        } finally {
                            readyQueued.set(false)
                        }
                    }
                }
                reply?.writeNoException()
                true
            }
            FIRST_CALL_TRANSACTION + 2 -> {
                data.enforceInterface(CALLBACK_TOKEN)
                reply?.writeNoException()
                reply?.writeInt(0) // No response to an unsupported request.
                reply?.writeInt(0) // No modified input parcel.
                true
            }
            else -> super.onTransact(code, data, reply, flags)
        }
    }

    fun initialize(appContext: Context) = synchronized(lock) {
        if (context == null) context = appContext.applicationContext
        // This is optional BYD-only integration. Do not start a 300ms retry
        // loop on generic Android tablets that lack the SOME/IP gateway.
        if (!someIpServiceAvailable(appContext)) return@synchronized
        bindLocked()
        if (!senderStarted) {
            senderStarted = true
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "diplay-byd-hud").apply { isDaemon = true }
            }.scheduleWithFixedDelay(::tick, BydHudProtocol.REPEAT_MILLIS, BydHudProtocol.REPEAT_MILLIS, TimeUnit.MILLISECONDS)
        }
    }

    fun onFrame(frame: Iap2Frame) = synchronized(lock) {
        val change = route.accept(frame.messageId, frame.payload)
        if (frame.messageId == BydHudRouteState.ROUTE_GUIDANCE_UPDATE ||
            frame.messageId == BydHudRouteState.ROUTE_GUIDANCE_MANEUVER_UPDATE
        ) {
            Log.d(TAG, "route frame=0x${frame.messageId.toString(16)} change=$change guidance=${route.current()}")
        }
        when (change) {
            BydHudRouteChange.GUIDANCE -> sendCurrentLocked()
            BydHudRouteChange.CLEAR -> clearHudLocked()
            BydHudRouteChange.NONE -> Unit
        }
    }

    /** Clears the HUD immediately; called when DiPlay is about to be killed. */
    fun clearNow() = clear()

    fun clear() = synchronized(lock) {
        route.clear()
        clearHudLocked()
    }

    private fun tick() = synchronized(lock) {
        if (binder == null && !binding && elapsedRealtime() >= nextBindAtMillis) bindLocked()
        ensureStartedLocked()
        sendCurrentLocked()
    }

    private fun enabled(): Boolean = context?.let(BydOutputSettings::enabled) ?: false

    private fun sendCurrentLocked() {
        if (binder == null || !started) return
        if (!enabled()) {
            clearHudLocked()
            return
        }
        val guidance = route.current()
        if (guidance == null) {
            clearHudLocked()
            return
        }
        val payload = BydHudPayload.guidance(
            distanceMeters = guidance.distanceMeters,
            maneuver = guidance.maneuver,
            icon = iconFor(guidance.gaode),
            road = guidance.road,
        )
        val accepted = sendLocked(payload)
        if (accepted && !guidanceSentLogged) {
            guidanceSentLogged = true
            Log.i(TAG, "HUD profile (300ms repeat, fixed field2=2): gateway accepted guidance; rendering unconfirmed")
        }
        if (accepted) showing = true
    }

    private fun clearHudLocked() {
        if (!showing) return
        if (!sendLocked(BydHudPayload.clear())) return
        showing = false
        guidanceSentLogged = false
    }

    // Arrow-less maneuvers (roundabouts, destination) are only visible through the field-8 icon.
    private fun iconFor(gaode: Int): ByteArray? {
        if (gaode <= 0) return null
        val loaded = icons ?: loadIcons().also { icons = it }
        return loaded[gaode]
    }

    private fun loadIcons(): Map<Int, ByteArray> {
        val assets = context?.assets ?: return emptyMap()
        return runCatching {
            assets.list(ICON_ASSET_DIR).orEmpty().mapNotNull { name ->
                val code = name.removePrefix("0x").removeSuffix(".png").toIntOrNull(16) ?: return@mapNotNull null
                code to assets.open("$ICON_ASSET_DIR/$name").use { it.readBytes() }
            }.toMap()
        }.onFailure { Log.w(TAG, "HUD icons unavailable", it) }.getOrDefault(emptyMap())
    }

    private fun someIpServiceAvailable(appContext: Context): Boolean = try {
        appContext.packageManager.getServiceInfo(
            ComponentName(SOMEIP_PACKAGE, SOMEIP_CLASS),
            0,
        )
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun bindLocked() {
        val appContext = context ?: return
        if (binder != null || binding) return
        try {
            // The gateway's onUnbind requires a MIME type; a typeless bind crashes the whole SOME/IP process.
            val intent = Intent(SOMEIP_ACTION).apply {
                setClassName(SOMEIP_PACKAGE, SOMEIP_CLASS)
                type = appContext.packageName
            }
            binding = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (binding) {
                Log.i(TAG, "bindService=true")
                refusedBinds = 0
            } else {
                refused()
            }
        } catch (error: Throwable) {
            binding = false
            if (refusedBinds == 0) Log.w(TAG, "cannot bind SOME/IP service", error)
            refused()
        }
    }

    // Logged once per run of refusals; the retries back off instead of repeating every tick.
    private fun refused() {
        refusedBinds++
        nextBindAtMillis = elapsedRealtime() + BydHudProtocol.bindRetryMillis(refusedBinds)
        if (refusedBinds == 1) Log.i(TAG, "bindService=false; retrying with backoff up to ${BydHudProtocol.MAX_BIND_RETRY_MILLIS / 1000}s")
    }

    private fun onGatewayCallback(action: () -> Unit) {
        callbacks.execute {
            synchronized(lock) {
                runCatching(action).onFailure { Log.w(TAG, "gateway callback failed", it) }
            }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) = onGatewayCallback {
            if (binder === service) return@onGatewayCallback
            connectionGeneration++
            binder = service
            binding = true
            registered = false
            started = false
            startFailures = 0
            nextStartAtMillis = 0L
            showing = false
            val callbackResult = transactLocked(TX_REGISTER_CALLBACK, returnsValue = false) {
                it.writeStrongBinder(callback(connectionGeneration))
            }
            registered = callbackResult == 0
            // An unknown registration result may have remote side effects. Do not register again
            // or force an unbind: only the existing disconnect/death path establishes a new connection.
            Log.i(TAG, "SOME/IP connected, registered=$registered; physical rendering unconfirmed")
            ensureStartedLocked()
            sendCurrentLocked()
        }

        // BIND_AUTO_CREATE reconnects after a gateway restart without a second binding.
        override fun onServiceDisconnected(name: ComponentName) = onGatewayCallback {
            connectionGeneration++
            binder = null
            registered = false
            started = false
            startFailures = 0
            nextStartAtMillis = 0L
        }

        override fun onBindingDied(name: ComponentName) = onGatewayCallback { resetBindingLocked() }
        override fun onNullBinding(name: ComponentName) = onGatewayCallback { resetBindingLocked() }
    }

    /** Only confirmed registration permits same-Binder start retries; ready cannot bypass the deadline. */
    private fun ensureStartedLocked() {
        val target = binder ?: return
        if (started || !registered) return
        if (!target.isBinderAlive) {
            resetBindingLocked()
            return
        }
        val now = elapsedRealtime()
        if (now < nextStartAtMillis) return
        val result = transactLocked(TX_START_SERVICE) { it.writeLong(SERVICE_ID) }
        // Firmware explicitly treats 13 as already started, not as an event-send success.
        started = BydHudProtocol.serviceStarted(result)
        if (started) {
            startFailures = 0
            nextStartAtMillis = 0L
            Log.i(TAG, "SOME/IP startResult=$result started=true; physical rendering unconfirmed")
        } else {
            startFailures = (startFailures + 1).coerceAtMost(7)
            val delay = (1_000L shl (startFailures - 1)).coerceAtMost(60_000L)
            nextStartAtMillis = elapsedRealtime() + delay
            if (startFailures == 1) Log.i(TAG, "SOME/IP startResult=$result; registered start retry backs off 1s..60s")
            if (!target.isBinderAlive) resetBindingLocked()
        }
    }

    private inline fun transactLocked(code: Int, returnsValue: Boolean = true, write: (Parcel) -> Unit): Int {
        val target = binder ?: return -1
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SOMEIP_TOKEN)
            write(data)
            check(target.transact(code, data, reply, 0)) { "Unsupported transaction $code" }
            reply.readException()
            if (returnsValue) reply.readInt() else 0
        } catch (error: Throwable) {
            Log.w(TAG, "SOME/IP transaction $code failed", error)
            -1
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun sendLocked(payload: ByteArray): Boolean {
        if (binder == null) return false
        val result = transactLocked(TX_FIRE_EVENT) {
            it.writeInt(1)
            it.writeLong(HUD_TOPIC)
            it.writeLong(System.currentTimeMillis())
            it.writeInt(payload.size)
            it.writeByteArray(payload)
        }
        if (lastSendResult != result) {
            Log.i(TAG, "HUD fireEvent result=$result bytes=${payload.size}")
            lastSendResult = result
        }
        if (result != 0) {
            if (binder?.isBinderAlive != true) resetBindingLocked()
        }
        return BydHudProtocol.eventAccepted(result)
    }

    private fun resetBindingLocked() {
        val appContext = context
        if (appContext != null && binding) {
            runCatching { appContext.unbindService(connection) }
        }
        connectionGeneration++
        binder = null
        binding = false
        registered = false
        started = false
        startFailures = 0
        nextStartAtMillis = 0L
        showing = false
        guidanceSentLogged = false
    }
}
