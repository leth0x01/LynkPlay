package com.shilapi.xcertplay.orchestration

import android.hardware.usb.*
import com.shilapi.xcertplay.airplay.*
import com.shilapi.xcertplay.transport.*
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Real host openAsync -> Connected -> CH341 stream encoder/USB I/O -> controller handoff. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE,
    shadows = [OwnershipCh341ManagerShadow::class, OwnershipCh341ConnectionShadow::class])
class Ch341ControllerOwnershipTest {
    @Before fun reset() { Ch341OwnershipUsb.reset() }

    @Test fun closeDuringScanRejectsConnectedCandidateAndReleasesUsbOnce() = scanRace(false)
    @Test fun reconnectDuringScanRejectsOldGenerationAndKeepsNewMfiPhase() = scanRace(true)

    private fun scanRace(reconnect: Boolean) {
        val controller = controller()
        Ch341OwnershipUsb.blockRead = true
        try {
            prepare(controller)
            invoke(controller, "openCh341", device())
            assertTrue(Ch341OwnershipUsb.entered.await(2, TimeUnit.SECONDS))
            if (reconnect) controller.reconnectMfi() else controller.close()
            Ch341OwnershipUsb.release.countDown()
            assertTrue(Ch341OwnershipUsb.disposed.await(3, TimeUnit.SECONDS))
            if (reconnect) {
                drain(controller)
                assertEquals("MFI", ReflectionHelpers.getField<Enum<*>>(controller, "phase").name)
            }
            assertNull(ReflectionHelpers.getField<Any?>(controller, "mfiSession"))
            assertEquals(if (reconnect) 0 else 1, ReflectionHelpers.getField<Int>(controller, "wiredGeneration"))
            assertEquals(1, Ch341OwnershipUsb.claims.get())
            assertEquals(1, Ch341OwnershipUsb.releases.get())
            assertEquals(1, Ch341OwnershipUsb.closes.get())
        } finally {
            Ch341OwnershipUsb.release.countDown()
            controller.close()
            assertTrue(controller.awaitClosed(3000))
        }
    }

    @Test fun installationBeforeCloseTransfersTheRealCh341SessionToTeardown() {
        val controller = controller()
        try {
            prepare(controller)
            invoke(controller, "openCh341", device())
            drain(controller)
            assertNotNull(ReflectionHelpers.getField<Any?>(controller, "mfiSession"))
            assertEquals("IPHONE", ReflectionHelpers.getField<Enum<*>>(controller, "phase").name)
            assertEquals(0, Ch341OwnershipUsb.closes.get())
            controller.close()
            assertTrue(controller.awaitClosed(3000))
            assertEquals(1, Ch341OwnershipUsb.claims.get())
            assertEquals(1, Ch341OwnershipUsb.releases.get())
            assertEquals(1, Ch341OwnershipUsb.closes.get())
        } finally { Ch341OwnershipUsb.release.countDown(); controller.close() }
    }

    private fun prepare(controller: CarPlayController) {
        val context = RuntimeEnvironment.getApplication()
        ReflectionHelpers.setField(controller, "phase",
            Class.forName("com.shilapi.xcertplay.orchestration.CarPlayController\$Phase").enumConstants
                .single { (it as Enum<*>).name == "MFI" })
        ReflectionHelpers.setField(controller, "ch341Host", Ch341UsbHost(context,
            context.getSystemService(UsbManager::class.java), Ch341DeviceMatcher(listOf(UsbDeviceId(0x1a86, 0x7523)))))
    }

    private fun controller() = CarPlayController(RuntimeEnvironment.getApplication(),
        CarPlayRuntimeConfig(mfiTarget = MfiTarget.USB_CH341, ch341Devices = listOf(UsbDeviceId(0x1a86, 0x7523)),
            transport = CarPlayTransport.WIRED,
            identification = Iap2IdentificationConfig(name = "test", modelIdentifier = "test", manufacturer = "test",
                serialNumber = "test", firmwareVersion = "1", hardwareVersion = "1", carPlayUsbInterfaceNumber = 3)),
        AirPlayConfig("test", "test", "", "1", AirPlayDisplayConfig(800, 480)),
        AirPlayIdentity(ByteArray(32), ByteArray(32), "test"), PairingStore(),
        object : AirPlaySessionListener {}, object : AirPlayMediaHandler {}, {})

    private fun device(): UsbDevice {
        fun endpoint(address: Int): UsbEndpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, address), ClassParameter.from(Int::class.javaPrimitiveType, 2),
            ClassParameter.from(Int::class.javaPrimitiveType, 32), ClassParameter.from(Int::class.javaPrimitiveType, 0))
        val usbInterface = ReflectionHelpers.callConstructor(UsbInterface::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 0), ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(String::class.java, "CH341"), ClassParameter.from(Int::class.javaPrimitiveType, 255),
            ClassParameter.from(Int::class.javaPrimitiveType, 0), ClassParameter.from(Int::class.javaPrimitiveType, 0))
        ReflectionHelpers.setField(usbInterface, "mEndpoints", arrayOf(endpoint(0x82), endpoint(2)))
        val configuration = ReflectionHelpers.callConstructor(UsbConfiguration::class.java,
            ClassParameter.from(Int::class.javaPrimitiveType, 1), ClassParameter.from(String::class.java, "test"),
            ClassParameter.from(Int::class.javaPrimitiveType, 0), ClassParameter.from(Int::class.javaPrimitiveType, 0))
        ReflectionHelpers.setField(configuration, "mInterfaces", arrayOf(usbInterface))
        return ReflectionHelpers.newInstance(UsbDevice::class.java).apply {
            ReflectionHelpers.setField(this, "mName", "/dev/bus/usb/001/099")
            ReflectionHelpers.setField(this, "mVendorId", 0x1a86)
            ReflectionHelpers.setField(this, "mProductId", 0x7523)
            ReflectionHelpers.setField(this, "mConfigurations", arrayOf(configuration))
        }
    }

    private fun invoke(target: Any, name: String, vararg args: Any): Any? = target.javaClass.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(target, *args)
    private fun drain(controller: CarPlayController) {
        ReflectionHelpers.getField<ExecutorService>(controller, "executor").submit {}.get(3, TimeUnit.SECONDS)
    }
}

object Ch341OwnershipUsb {
    val claims = AtomicInteger()
    val releases = AtomicInteger()
    val closes = AtomicInteger()
    var entered = CountDownLatch(1)
    var release = CountDownLatch(1)
    var disposed = CountDownLatch(1)
    @Volatile var blockRead = false
    fun reset() {
        claims.set(0); releases.set(0); closes.set(0)
        entered = CountDownLatch(1); release = CountDownLatch(1); disposed = CountDownLatch(1); blockRead = false
    }
}

@Implements(UsbManager::class)
class OwnershipCh341ManagerShadow {
    @Implementation fun hasPermission(device: UsbDevice) = true
    @Implementation fun getDeviceList(): HashMap<String, UsbDevice> = hashMapOf()
    @Implementation fun openDevice(device: UsbDevice): UsbDeviceConnection =
        ReflectionHelpers.callConstructor(UsbDeviceConnection::class.java, ClassParameter.from(UsbDevice::class.java, device))
}

@Implements(UsbDeviceConnection::class)
class OwnershipCh341ConnectionShadow {
    private var dataBytes = 0
    @Implementation fun claimInterface(usbInterface: UsbInterface, force: Boolean): Boolean {
        Ch341OwnershipUsb.claims.incrementAndGet(); return true
    }
    @Implementation fun releaseInterface(usbInterface: UsbInterface): Boolean {
        Ch341OwnershipUsb.releases.incrementAndGet(); return true
    }
    @Implementation fun close() {
        Ch341OwnershipUsb.closes.incrementAndGet(); Ch341OwnershipUsb.disposed.countDown()
    }
    @Implementation fun bulkTransfer(endpoint: UsbEndpoint, bytes: ByteArray, length: Int, timeout: Int): Int {
        if (endpoint.direction == UsbConstants.USB_DIR_OUT) {
            dataBytes = 0
            var index = 1
            while (index < length) {
                val command = bytes[index++].toInt() and 255
                when {
                    command == 0 -> break
                    command in 0x80..0xbf -> index += (command and 0x3f).coerceAtLeast(1)
                    command in 0xc0..0xff -> dataBytes += (command and 0x3f).coerceAtLeast(1)
                }
            }
        } else {
            if (dataBytes > 0 && Ch341OwnershipUsb.blockRead) {
                Ch341OwnershipUsb.blockRead = false
                Ch341OwnershipUsb.entered.countDown()
                var done = false
                while (!done) try { Ch341OwnershipUsb.release.await(); done = true } catch (_: InterruptedException) { }
            }
            bytes.fill(0, 0, length)
            for (index in (length - dataBytes).coerceAtLeast(0) until length) bytes[index] = 1
        }
        return length
    }
}
