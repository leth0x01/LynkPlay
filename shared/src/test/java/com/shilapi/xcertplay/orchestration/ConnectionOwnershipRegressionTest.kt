package com.shilapi.xcertplay.orchestration

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.transport.*
import java.io.Closeable
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Exercises the controller's actual handoff and teardown, not a separate model of its lifecycle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [EvidenceUsbConnectionShadow::class])
class ConnectionOwnershipRegressionTest {
    @Before fun resetUsbReplay() { UsbEvidenceReplay.reset() }
    @Test fun connectedAfterCloseNeverOpensNcmAndReleasesUsb() {
        val controller = controller()
        val pipe = pipe()
        val ncmOpens = AtomicInteger()
        controller.ncmOpen = { ncmOpens.incrementAndGet(); error("must not open NCM") }
        controller.close()
        assertTrue(controller.awaitClosed(2000))
        // No CarPlay configuration: opening NCM would fail. A late result must just release USB.
        call(controller, "onUsbConnected", pipe, ReflectionHelpers.newInstance(UsbDevice::class.java), 0)
        assertTrue(ReflectionHelpers.getField(pipe, "closed"))
        assertNull(ReflectionHelpers.getField<Any?>(controller, "mux"))
        assertEquals(1, UsbEvidenceReplay.connectionCloses)
        assertEquals(0, ncmOpens.get())
    }

    @Test fun connectedFromAnOlderAttemptDoesNotOpenNcm() {
        val controller = controller()
        val pipe = pipe()
        val opens = AtomicInteger()
        controller.ncmOpen = { opens.incrementAndGet(); error("stale NCM open") }
        ReflectionHelpers.setField(controller, "wiredGeneration", 1)
        try {
            call(controller, "onUsbConnected", pipe, ReflectionHelpers.newInstance(UsbDevice::class.java), 0)
            assertEquals(0, opens.get())
            assertTrue(ReflectionHelpers.getField(pipe, "closed"))
            assertEquals(1, UsbEvidenceReplay.connectionCloses)
        } finally { controller.close() }
    }

    @Test fun ncmOpenFailureReleasesTheStillLocalUsbPipe() {
        val controller = controller()
        val pipe = pipe()
        try {
            call(controller, "onUsbConnected", pipe, ReflectionHelpers.newInstance(UsbDevice::class.java), 0)
            assertTrue(ReflectionHelpers.getField(pipe, "closed"))
            assertEquals(1, UsbEvidenceReplay.connectionCloses)
        } finally { controller.close(); assertTrue(controller.awaitClosed(2000)) }
    }

    @Test fun closeBetweenNcmOpenAndRunStackReleasesBothInputs() {
        val controller = controller()
        val pipe = pipe()
        val ncm = ncm()
        controller.ncmOpen = { controller.close(); ncm }
        try {
            call(controller, "onUsbConnected", pipe, ReflectionHelpers.newInstance(UsbDevice::class.java), 0)
            assertTrue(controller.awaitClosed(2000))
            assertTrue(ReflectionHelpers.getField(pipe, "closed"))
            assertTrue(ReflectionHelpers.getField(ncm, "closed"))
            assertEquals(2, UsbEvidenceReplay.connectionCloses)
        } finally { controller.close(); pipe.close(); ncm.close() }
    }

    @Test fun realRunStackRejectsMuxReturningAfterClose() {
        val controller = controller()
        val pipe = pipe()
        val ncm = ncm()
        controller.ncmOpen = { ncm }
        controller.muxOpen = { mux(it).also { controller.close() } }
        try {
            call(controller, "onUsbConnected", pipe, ReflectionHelpers.newInstance(UsbDevice::class.java), 0)
            assertTrue(controller.awaitClosed(2000))
            assertNull(ReflectionHelpers.getField<Any?>(controller, "mux"))
            assertTrue(ReflectionHelpers.getField(pipe, "closed"))
            assertEquals(2, UsbEvidenceReplay.connectionCloses)
        } finally { controller.close(); pipe.close(); ncm.close() }
    }

    @Test fun realLinuxScanReturningAfterCloseClosesItsHandle() {
        val controller = controller()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val closes = AtomicInteger()
        controller.linuxI2cOpen = { path -> LinuxI2cTransport.open(path, object : LinuxI2cBridge {
            override fun open(devicePath: String) = 7
            override fun transaction(handle: Int, address7Bit: Int, writeData: ByteArray, readLength: Int): ByteArray {
                if (readLength == 0) return byteArrayOf()
                entered.countDown()
                var done = false
                while (!done) try { release.await(); done = true } catch (_: InterruptedException) { }
                return byteArrayOf(1)
            }
            override fun close(handle: Int) { closes.incrementAndGet(); disposed.countDown() }
        }) }
        try {
            setMfiPhase(controller)
            call(controller, "openLinuxMfi", ReflectionHelpers.getField<Int>(controller, "mfiGeneration"))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            controller.close()
            release.countDown()
            assertTrue(disposed.await(2, TimeUnit.SECONDS))
            assertTrue(controller.awaitClosed(2000))
            assertNull(ReflectionHelpers.getField<Any?>(controller, "mfiSession"))
            assertEquals(1, closes.get())
        } finally { release.countDown(); controller.close() }
    }

    @Test fun realLinuxScanInstallsBeforeCloseAndTeardownClosesItsHandleOnce() {
        val controller = controller()
        val closes = AtomicInteger()
        controller.linuxI2cOpen = { path -> LinuxI2cTransport.open(path, object : LinuxI2cBridge {
            override fun open(devicePath: String) = 7
            override fun transaction(handle: Int, address7Bit: Int, writeData: ByteArray, readLength: Int) =
                ByteArray(readLength) { 1 }
            override fun close(handle: Int) { closes.incrementAndGet() }
        }) }
        try {
            setMfiPhase(controller)
            call(controller, "openLinuxMfi", ReflectionHelpers.getField<Int>(controller, "mfiGeneration"))
            ReflectionHelpers.getField<ExecutorService>(controller, "executor").submit {}.get(2, TimeUnit.SECONDS)
            assertNotNull(ReflectionHelpers.getField<Any?>(controller, "mfiSession"))
            assertEquals(0, closes.get())
            controller.close()
            assertTrue(controller.awaitClosed(2000))
            assertEquals(1, closes.get())
        } finally { controller.close() }
    }

    @Test fun muxInstalledBeforeCloseIsTakenAndLateMuxIsRejected() {
        for (closeFirst in listOf(false, true)) {
            val controller = controller()
            val pipe = pipe()
            val mux = mux(pipe)
            try {
                if (closeFirst) controller.close()
                val installed = call(controller, "installWiredMux", mux, 0) as Boolean
                assertEquals(!closeFirst, installed)
                if (!installed) mux.close() // Rejected candidates remain owned by the opening worker.
                controller.close()
                assertTrue(controller.awaitClosed(2000))
                assertNull(ReflectionHelpers.getField<Any?>(controller, "mux"))
                assertTrue(ReflectionHelpers.getField(pipe, "closed"))
            } finally { controller.close(); mux.close() }
        }
    }

    @Test fun mfiInstallCloseAndOldGenerationHaveOneOwner() {
        val controller = controller()
        val closed = AtomicInteger()
        try {
            setMfiPhase(controller)
            val old = ReflectionHelpers.getField<Int>(controller, "mfiGeneration")
            val installed = candidate(closed)
            assertEquals(true, call(controller, "installMfiSession", installed, old))
            call(controller, "closeMfiSession")
            val stale = candidate(closed)
            assertEquals(false, call(controller, "installMfiSession", stale, old))
            stale.close()
            val current = ReflectionHelpers.getField<Int>(controller, "mfiGeneration")
            val replacement = candidate(closed)
            assertEquals(true, call(controller, "installMfiSession", replacement, current))
            controller.close()
            assertTrue(controller.awaitClosed(2000))
            val late = candidate(closed)
            assertEquals(false, call(controller, "installMfiSession", late, current))
            late.close()
            assertNull(ReflectionHelpers.getField<Any?>(controller, "mfiSession"))
            assertEquals(4, closed.get())
        } finally { controller.close() }
    }

    @Test fun queuedMfiCleanupIsNotLostWhenExecutorIsShutDown() {
        val controller = controller()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = ReflectionHelpers.getField<ExecutorService>(controller, "executor")
        val closed = AtomicInteger()
        try {
            executor.execute {
                entered.countDown()
                var done = false
                while (!done) try { release.await(); done = true } catch (_: InterruptedException) { }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            setMfiPhase(controller)
            val generation = ReflectionHelpers.getField<Int>(controller, "mfiGeneration")
            assertEquals(true, call(controller, "installMfiSession", candidate(closed), generation))
            call(controller, "closeMfiSession")
            // Reproduce shutdownNow discarding the queued close task.
            executor.shutdownNow()
            controller.close()
            release.countDown()
            assertTrue(controller.awaitClosed(2000))
            assertEquals(1, closed.get())
        } finally { release.countDown(); controller.close() }
    }

    @Test fun teardownBlockingCloseDoesNotHoldTheLifecycleResourceLock() {
        val controller = controller()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val decision = CountDownLatch(1)
        try {
            setMfiPhase(controller)
            val generation = ReflectionHelpers.getField<Int>(controller, "mfiGeneration")
            val candidate = MfiSession(authenticator, Closeable { entered.countDown(); release.await() })
            assertEquals(true, call(controller, "installMfiSession", candidate, generation))
            controller.close()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            Thread {
                call(controller, "installMfiSession", candidate, generation)
                decision.countDown()
            }.start()
            assertTrue("a blocked resource close must not block lifecycle decisions",
                decision.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            controller.close()
            assertTrue(controller.awaitClosed(2000))
        }
    }

    @Test fun publicWiredRetryRetiresOldMuxAndCsmAndAcceptsNewGeneration() {
        val controller = controller(loadPairRecord = { error("pairing failed after mux installation") })
        val oldPipe = pipe()
        val oldMux = mux(oldPipe)
        val csmCloses = AtomicInteger()
        val oldCsm = com.shilapi.xcertplay.iap2.session.Iap2Session.openTunnel(object : BlockingDuplexByteStream {
            override fun send(data: ByteArray) = Unit
            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? { Thread.sleep(1); return null }
            override fun close() { csmCloses.incrementAndGet() }
        })
        try {
            controller.ncmOpen = { ncm() }
            controller.muxOpen = { oldMux }
            call(controller, "onUsbConnected", oldPipe, ReflectionHelpers.newInstance(UsbDevice::class.java), 0)
            assertSame(oldMux, ReflectionHelpers.getField<Any>(controller, "mux"))
            assertEquals(true, call(controller, "installWiredCsm", oldCsm, 0))
            ReflectionHelpers.setField(controller, "mfiSession", candidate(AtomicInteger()))
            controller.reconnectIphone()
            assertTrue(ReflectionHelpers.getField(oldPipe, "closed"))
            assertEquals(1, csmCloses.get())
            val generation = ReflectionHelpers.getField<Int>(controller, "wiredGeneration")
            val replacement = mux(pipe())
            assertEquals(true, call(controller, "installWiredMux", replacement, generation))
            assertEquals(false, call(controller, "installWiredMux", oldMux, 0))
            assertSame(replacement, ReflectionHelpers.getField<Any>(controller, "mux"))
            val replacementCsm = com.shilapi.xcertplay.iap2.session.Iap2Session.openTunnel(object : BlockingDuplexByteStream {
                override fun send(data: ByteArray) = Unit
                override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? { Thread.sleep(1); return null }
                override fun close() = Unit
            })
            assertEquals(true, call(controller, "installWiredCsm", replacementCsm, generation))
            assertEquals(false, call(controller, "installWiredCsm", oldCsm, 0))
            assertSame(replacementCsm, ReflectionHelpers.getField<Any>(controller, "csm"))
        } finally { controller.close(); assertTrue(controller.awaitClosed(2000)) }
        assertEquals(1, csmCloses.get())
    }

    @Test fun publicRetryBlockingCsmCloseDoesNotHoldLifecycleLockOrResumeAfterClose() {
        val controller = controller()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val inspected = CountDownLatch(1)
        val csm = com.shilapi.xcertplay.iap2.session.Iap2Session.openTunnel(object : BlockingDuplexByteStream {
            override fun send(data: ByteArray) = Unit
            override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? { Thread.sleep(1); return null }
            override fun close() { entered.countDown(); release.await() }
        })
        val retry = Thread { controller.reconnectIphone() }
        val inspector = Thread { controller.hasActiveAirPlayAttachment(); inspected.countDown() }
        try {
            assertEquals(true, call(controller, "installWiredCsm", csm, 0))
            ReflectionHelpers.setField(controller, "mfiSession", candidate(AtomicInteger()))
            retry.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            inspector.start()
            assertTrue("public attachment inspection must acquire lifecycleLock while old CSM close blocks",
                inspected.await(2, TimeUnit.SECONDS))
            controller.close()
            release.countDown()
            retry.join(2000)
            assertFalse(retry.isAlive)
            assertEquals(0, ReflectionHelpers.getField<AtomicInteger>(controller, "diagnosticRun").get())
        } finally {
            release.countDown()
            retry.join(2000)
            if (inspector.state != Thread.State.NEW) inspector.join(2000)
            controller.close()
            assertTrue(controller.awaitClosed(2000))
        }
    }

    @Test fun oldMfiStartupCannotCommitPhonePhaseAfterReconnect() {
        for (transport in CarPlayTransport.values()) mfiStartupRace(transport)
    }

    private fun mfiStartupRace(transport: CarPlayTransport) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val provider = object : Iap2LocationProvider {
            override fun start(): Boolean { entered.countDown(); release.await(); return true }
            override fun stop() = Unit
            override fun latestNmea(): String? = null
        }
        val controller = controller(provider, transport)
        val candidate = candidate(AtomicInteger())
        val worker = Thread { call(controller, "finishMfiStartup", candidate, 0) }
        try {
            setMfiPhase(controller)
            assertEquals(true, call(controller, "installMfiSession", candidate, 0))
            worker.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            controller.reconnectMfi()
            release.countDown()
            worker.join(2000)
            assertFalse(worker.isAlive)
            assertEquals("MFI", ReflectionHelpers.getField<Enum<*>>(controller, "phase").name)
            assertEquals(0, ReflectionHelpers.getField<Int>(controller, "wiredGeneration"))
        } finally { release.countDown(); worker.join(2000); controller.close() }
    }

    @Test fun allRealOpenersUseTheCheckedHandoffs() {
        val source = sequenceOf(File("src/main/java/com/shilapi/xcertplay/orchestration/CarPlayController.kt"),
            File("shared/src/main/java/com/shilapi/xcertplay/orchestration/CarPlayController.kt"))
            .first { it.isFile }.readText()
        assertTrue(source.contains("onUsbConnected(result.session, device, generation)"))
        assertTrue(source.contains("installWiredMux(mux, generation)"))
        assertTrue(source.contains("installWiredCsm(csm, generation)"))
        for (opener in listOf("openLocalMfi", "openRemoteMfi", "openLinuxMfi", "openCh341")) {
            val body = source.substringAfter("private fun $opener(").substringBefore("\n    private fun ")
            assertTrue("$opener must use the common handoff", body.contains("installMfiSession("))
        }
    }

    private fun controller(provider: Iap2LocationProvider? = null,
        transport: CarPlayTransport = CarPlayTransport.WIRED,
        loadPairRecord: () -> LockdownPairRecord? = { null }) = CarPlayController(RuntimeEnvironment.getApplication(),
        CarPlayRuntimeConfig(mfiTarget = MfiTarget.LOCAL, transport = transport,
            linuxI2cPath = "/dev/i2c-1", locationReportingEnabled = provider != null,
            identification = Iap2IdentificationConfig(name = "test", modelIdentifier = "test",
                manufacturer = "test", serialNumber = "test", firmwareVersion = "1", hardwareVersion = "1",
                carPlayUsbInterfaceNumber = 3)),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity(ByteArray(32), ByteArray(32), "test"), PairingStore(),
        object : AirPlaySessionListener {}, object : AirPlayMediaHandler {}, {},
        loadPairRecord = loadPairRecord, locationProvider = provider)

    private fun candidate(closed: AtomicInteger) = MfiSession(authenticator, Closeable { closed.incrementAndGet() })
    private val authenticator = object : MfiAuthenticator {
        override fun protocolMajor() = 3
        override fun readCertificate(maximumOutputLength: Int) = byteArrayOf(1)
        override fun signChallenge(challenge: ByteArray) = byteArrayOf(1)
    }
    private fun setMfiPhase(controller: CarPlayController) {
        ReflectionHelpers.setField(controller, "phase",
            Class.forName("com.shilapi.xcertplay.orchestration.CarPlayController\$Phase").enumConstants
                .single { (it as Enum<*>).name == "MFI" })
    }
    private fun call(target: Any, name: String, vararg args: Any): Any? =
        target.javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(target, *args)

    private fun pipe(): Iap2UsbSession {
        val connection = ReflectionHelpers.callConstructor(UsbDeviceConnection::class.java,
            ClassParameter.from(UsbDevice::class.java, null))
        fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, 2),
            ClassParameter.from(Int::class.javaPrimitiveType, 512),
            ClassParameter.from(Int::class.javaPrimitiveType, 0))
        return Iap2UsbSession(connection, endpoint(4), endpoint(0x85))
    }
    private fun ncm(): NcmUsbBridge {
        val connection = ReflectionHelpers.callConstructor(UsbDeviceConnection::class.java,
            ClassParameter.from(UsbDevice::class.java, null))
        fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address),
            ClassParameter.from(Int::class.javaPrimitiveType, 2),
            ClassParameter.from(Int::class.javaPrimitiveType, 512),
            ClassParameter.from(Int::class.javaPrimitiveType, 0))
        return NcmUsbBridge(connection, endpoint(4), endpoint(0x85), null, emptyList(), null)
    }
    private fun mux(pipe: Iap2UsbSession): Iap2UsbMuxHost = Iap2UsbMuxHost::class.java.getDeclaredConstructor(
        Iap2UsbSession::class.java, Long::class.javaPrimitiveType, kotlin.jvm.functions.Function1::class.java)
        .apply { isAccessible = true }.newInstance(pipe, 1000L, { _: String -> })
}
