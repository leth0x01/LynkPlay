package com.shilapi.xcertplay.hud

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class BydHudStartRecoveryTest {
    private val bridge = BydHudBridge
    private val name = ComponentName("com.ts.car.someip.service", "com.ts.car.someip.service.manager.SomeIpServerService")
    private var now = 0L
    private lateinit var context: GatewayContext
    private lateinit var connection: ServiceConnection
    private lateinit var originalClock: Any
    private lateinit var originalRouteClock: Any

    private fun field(name: String) = bridge.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun drain() {
        val done = CountDownLatch(1)
        (field("callbacks").get(bridge) as ExecutorService).execute { done.countDown() }
        assertTrue("gateway queue barrier", done.await(5, TimeUnit.SECONDS))
    }
    private fun tick() { bridge.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(bridge) }

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.packageManager).addOrUpdateService(ServiceInfo().apply {
            packageName = this@BydHudStartRecoveryTest.name.packageName
            this.name = this@BydHudStartRecoveryTest.name.className
        })
        context = GatewayContext(app)
        originalClock = field("elapsedRealtime").get(bridge)
        originalRouteClock = field("routeNanoTime").get(bridge)
        field("elapsedRealtime").set(bridge, { now })
        field("routeNanoTime").set(bridge, { now * 1_000_000L })
        // Another SDK-28 test may have initialized this singleton with the plain application.
        // Isolate only the context/connection fixture; initialize must still perform the real bind.
        field("context").set(bridge, null)
        field("binding").setBoolean(bridge, false)
        // Exercise real initialize/bind without creating a wall-clock periodic executor.
        field("senderStarted").setBoolean(bridge, true)
        bridge.initialize(context)
        assertEquals("initialize must bind through the supplied application context", 1, context.binds)
        connection = requireNotNull(context.connection) { "initialize did not bind the gateway" }
    }

    @After fun tearDown() {
        try {
            // Clean up even if setUp failed before the wrapper captured its connection.
            (field("connection").get(bridge) as ServiceConnection).onServiceDisconnected(name)
            drain()
            bridge.clear()
        } finally {
            field("context").set(bridge, null)
            field("binding").setBoolean(bridge, false)
            field("senderStarted").setBoolean(bridge, false)
            if (::originalClock.isInitialized) field("elapsedRealtime").set(bridge, originalClock)
            if (::originalRouteClock.isInitialized) field("routeNanoTime").set(bridge, originalRouteClock)
        }
    }

    private fun connect(gateway: Gateway) { connection.onServiceConnected(name, gateway); drain() }
    private fun ready(gateway: Gateway, count: Int = 1) {
        repeat(count) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("ts.car.someip.sdk.ISomeIpCallback")
                data.writeInt(1)
                assertTrue(gateway.callback!!.transact(IBinder.FIRST_CALL_TRANSACTION + 1, data, reply, 0))
                reply.readException()
            } finally { data.recycle(); reply.recycle() }
        }
        drain()
    }

    @Test fun `registered connection retries start only with exponential capped backoff`() {
        val gateway = Gateway()
        connect(gateway)
        assertEquals(listOf(0L), gateway.starts)
        var expected = 0L
        for (delay in listOf(1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L)) {
            repeat(5) { bridge.initialize(context); tick() }
            ready(gateway, 10)
            assertEquals(expected, gateway.starts.last())
            now = expected + delay - 1
            tick()
            assertEquals(expected, gateway.starts.last())
            now++
            tick()
            expected = now
            assertEquals(expected, gateway.starts.last())
        }
        assertEquals(9, gateway.starts.size)
        assertEquals(1, gateway.registrations)
        assertEquals(1, context.binds)
        assertEquals(0, context.unbinds)
    }

    @Test fun `failed start recovers on live binder and sends only current guidance`() {
        val gateway = Gateway()
        connect(gateway)
        populateRoute()
        assertEquals(0, gateway.events)
        gateway.startResult = 13
        now = 999
        ready(gateway, 8)
        assertEquals(1, gateway.starts.size)
        now = 1000
        ready(gateway)
        assertEquals(listOf(0L, 1000L), gateway.starts)
        assertEquals(1, gateway.registrations)
        assertEquals(1, gateway.events)
        assertTrue(field("showing").getBoolean(bridge))
        ready(gateway, 8)
        assertEquals(2, gateway.starts.size)
        assertEquals(1, gateway.events)
        assertEquals(0, context.unbinds)
    }

    @Test fun `ready only schedules retry and never calls gateway inline or bypasses deadline`() {
        val gateway = Gateway()
        connect(gateway)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        (field("callbacks").get(bridge) as ExecutorService).execute {
            entered.countDown(); release.await(5, TimeUnit.SECONDS)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        now = 1000
        try {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("ts.car.someip.sdk.ISomeIpCallback"); data.writeInt(1)
                gateway.callback!!.transact(2, data, reply, 0)
                reply.readException()
            } finally { data.recycle(); reply.recycle() }
            assertEquals(1, gateway.starts.size)
        } finally { release.countDown() }
        drain()
        assertEquals(listOf(0L, 1000L), gateway.starts)
        ready(gateway, 10)
        assertEquals(2, gateway.starts.size)
    }

    @Test fun `unknown registration result never retries registration start or forces unbind`() {
        val gateway = Gateway(registrationFails = true)
        connect(gateway)
        repeat(4) { now += 60000; ready(gateway); bridge.initialize(context); tick() }
        connection.onServiceConnected(name, gateway)
        drain()
        assertEquals(1, gateway.registrations)
        assertTrue(gateway.starts.isEmpty())
        assertEquals(0, context.unbinds)
        connection.onServiceDisconnected(name); drain()
        val replacement = Gateway(startResult = 13)
        connect(replacement)
        assertEquals(1, replacement.registrations)
        assertEquals(1, replacement.starts.size)
        assertEquals(1, context.binds) // Android auto-reconnect, no forced rebind
    }

    @Test fun `start codes zero and thirteen succeed but fireEvent thirteen does not`() {
        for (success in listOf(0, 13)) {
            connection.onServiceDisconnected(name); drain()
            val gateway = Gateway(startResult = success, eventResult = 13)
            connect(gateway)
            populateRoute()
            assertTrue(gateway.events > 0)
            assertFalse(field("showing").getBoolean(bridge))
            gateway.eventResult = 0
            tick()
            assertTrue(field("showing").getBoolean(bridge))
            ready(gateway, 5)
            assertEquals(1, gateway.starts.size)
            bridge.clear()
        }
    }

    @Test fun `expired or ended route is not replayed after start recovery`() {
        for (end in listOf(false, true)) {
            connection.onServiceDisconnected(name); drain()
            val gateway = Gateway()
            connect(gateway)
            populateRoute()
            assertEquals(0, gateway.events)
            if (end) bridge.onFrame(Iap2Frame(0x5201, tlv(1, 2))) else now += 30000
            gateway.startResult = 0
            now += 1000
            tick()
            assertEquals(2, gateway.starts.size)
            assertEquals(0, gateway.events)
        }
    }

    @Test fun `old ready queued after disconnect cannot initialize replacement early`() {
        val old = Gateway()
        connect(old)
        connection.onServiceDisconnected(name)
        val replacement = Gateway()
        connection.onServiceConnected(name, replacement)
        drain()
        now = 1000
        // Old callback is now due, but must not advance the replacement generation.
        ready(old)
        assertEquals(1, replacement.starts.size)
        ready(replacement)
        assertEquals(2, replacement.starts.size)
        connection.onServiceConnected(name, replacement); drain()
        assertEquals(1, replacement.registrations)
        assertEquals(2, replacement.starts.size)
    }

    @Test fun `late old start success cannot carry started state into replacement connection`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val old = Gateway(startResult = 13, startEntered = entered, startRelease = release)
        val replacement = Gateway()
        connection.onServiceConnected(name, old)
        try {
            assertTrue("old start entered", entered.await(5, TimeUnit.SECONDS))
            connection.onServiceDisconnected(name)
            connection.onServiceConnected(name, replacement)
        } finally {
            release.countDown()
        }
        drain()
        assertEquals(1, old.starts.size)
        assertEquals(1, replacement.registrations)
        assertEquals(1, replacement.starts.size)
        assertFalse(field("started").getBoolean(bridge))
        now = 1000
        ready(old)
        assertEquals(1, replacement.starts.size)
        ready(replacement)
        assertEquals(2, replacement.starts.size)
    }

    @Test fun `binding death retains existing unbind and rebind recovery and rejects old ready`() {
        val old = Gateway()
        connect(old)
        connection.onBindingDied(name)
        drain()
        assertEquals(1, context.unbinds)
        tick()
        assertEquals(2, context.binds)
        val replacement = Gateway()
        connect(replacement)
        now = 1000
        ready(old, 4)
        assertEquals(1, replacement.starts.size)
        ready(replacement)
        assertEquals(2, replacement.starts.size)
        assertEquals(1, replacement.registrations)
    }

    private fun populateRoute() {
        bridge.onFrame(Iap2Frame(0x5202, tlv(1, 0, 7) + tlv(3, 1)))
        bridge.onFrame(Iap2Frame(0x5201, tlv(1, 1) + tlv(10, 0, 0, 0, 100) + tlv(13, 0, 7)))
    }
    private fun tlv(type: Int, vararg bytes: Int): ByteArray =
        byteArrayOf(0, (bytes.size + 4).toByte(), 0, type.toByte()) + bytes.map { it.toByte() }.toByteArray()

    private inner class GatewayContext(base: Context) : ContextWrapper(base) {
        var binds = 0
        var unbinds = 0
        var connection: ServiceConnection? = null
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertEquals(packageName, service.type)
            binds++; connection = conn; return true
        }
        override fun unbindService(conn: ServiceConnection) { unbinds++ }
    }

    /** Actual Binder/Parcel parsing, not a stubbed transaction helper. */
    private inner class Gateway(var startResult: Int = 7, val registrationFails: Boolean = false,
                                var eventResult: Int = 0,
                                val startEntered: CountDownLatch? = null,
                                val startRelease: CountDownLatch? = null) : Binder() {
        var callback: IBinder? = null
        var registrations = 0
        val starts = mutableListOf<Long>()
        var events = 0
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("ts.car.someip.sdk.ISomeIpServerInterface")
            when (code) {
                1 -> {
                    registrations++; callback = data.readStrongBinder()
                    assertEquals(0, data.dataAvail())
                    if (registrationFails) return false // execution result unknown
                    reply!!.writeNoException()
                }
                4 -> {
                    assertEquals(BydHudProtocol.SERVICE_TOPIC, data.readLong())
                    assertEquals(0, data.dataAvail())
                    starts.add(now)
                    startEntered?.countDown()
                    startRelease?.let { check(it.await(5, TimeUnit.SECONDS)) { "start release timeout" } }
                    reply!!.writeNoException(); reply.writeInt(startResult)
                }
                6 -> {
                    assertEquals(1, data.readInt())
                    assertEquals(BydHudProtocol.NAVIGATION_TOPIC, data.readLong())
                    assertTrue(data.readLong() > 0)
                    val size = data.readInt()
                    assertEquals(size, data.createByteArray()!!.size)
                    assertEquals(0, data.dataAvail())
                    events++
                    reply!!.writeNoException(); reply.writeInt(eventResult)
                }
                else -> return false
            }
            return true
        }
    }
}
