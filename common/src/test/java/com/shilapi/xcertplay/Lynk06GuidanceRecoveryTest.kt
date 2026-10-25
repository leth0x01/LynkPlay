package com.shilapi.xcertplay

import android.os.Handler
import android.os.Looper
import com.ecarx.xui.adaptapi.diminteraction.DimInteraction
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Application calls only: these assertions do not establish physical OEM rendering/withdrawal. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class Lynk06GuidanceRecoveryTest {
    private lateinit var vendor: DimInteraction
    private lateinit var link: Lynk06ClusterLink
    private val logs = CopyOnWriteArrayList<String>()
    private var now = 1_000L
    private val guidance = ClusterTurnGuidance(5, 0, 123, "road", remainingSeconds = 120,
        remainingMeters = 3000, appleManeuverType = 14, drivingSide = 0)

    @Before fun setUp() {
        vendor = DimInteraction()
        DimInteraction.instance = vendor
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), {}, {},
            diagnostic = { logs.add(it) }, elapsedRealtime = { now })
        link.start()
        drain() // initialize queues attach
        drain()
        link.setNavigation(true)
        drain()
    }

    private fun drain() {
        val worker = link.javaClass.getDeclaredField("worker").apply { isAccessible = true }.get(link) as Handler
        val done = CountDownLatch(1)
        worker.post { done.countDown() }
        assertTrue("worker barrier", done.await(5, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun tearDown() {
        link.close()
        val thread = link.javaClass.getDeclaredField("thread").apply { isAccessible = true }.get(link) as Thread
        thread.join(5000)
        assertFalse("worker closed", thread.isAlive)
    }

    @Test fun `same guidance resumes immediately within old throttle windows without OEM withdrawal`() {
        link.setGuidance(guidance)
        drain()
        assertEquals(1, vendor.navigationInfos.size)
        val projectionCalls = vendor.powerOperation.calls.size
        now += 100 // inside both 500ms and 10s windows
        link.setGuidance(null)
        repeat(8) { link.setGuidance(null) }
        drain()
        assertEquals(1, vendor.navigationInfos.size)
        assertEquals(listOf(1), vendor.notifications.toList())
        assertEquals(0, vendor.tbtStopCalls)
        assertTrue(vendor.tbtActive)
        assertTrue(vendor.presentationSwitches.all { it.endsWith(",true") })
        assertEquals(projectionCalls, vendor.powerOperation.calls.size)
        assertEquals(1, logs.count { it.contains("本地提示失效") })
        assertTrue(logs.any { it.contains("未执行撤销") && it.contains("实际显示状态未验证") })
        link.setGuidance(guidance)
        drain()
        assertEquals(2, vendor.navigationInfos.size)
        assertTrue(vendor.navigationInfos.all { it.getNavigationStatus() == 1 })
        assertTrue(logs.any { it.contains("恢复发送尝试") })
        assertTrue(logs.any { it.contains("恢复接口调用成功") && it.contains("实际显示状态未验证") })
        link.setGuidance(guidance)
        drain()
        assertEquals("normal duplicate throttling resumes after recovery", 2, vendor.navigationInfos.size)
    }

    @Test fun `failed resumed call is not recorded as successful and retries at same time`() {
        link.setGuidance(guidance)
        drain()
        link.setGuidance(null)
        drain()
        vendor.infoFailuresRemaining = 1
        link.setGuidance(guidance)
        drain()
        assertEquals(0, vendor.infoFailuresRemaining)
        assertEquals(1, vendor.navigationInfos.size)
        link.setGuidance(guidance)
        drain()
        assertEquals(2, vendor.navigationInfos.size)
        link.setNavigation(false)
        drain()
        assertEquals(0, vendor.navigationInfos.last().getNavigationStatus())
        assertEquals(listOf(1, 0), vendor.notifications.toList())
        assertEquals(1, vendor.tbtStopCalls)
    }

    @Test fun `incomplete guidance invalidates the baseline just like null without an OEM stop`() {
        link.setGuidance(guidance)
        drain()
        link.setGuidance(guidance.copy(remainingMeters = null))
        drain()
        assertEquals(1, vendor.navigationInfos.size)
        assertEquals(0, vendor.tbtStopCalls)
        link.setGuidance(guidance)
        drain()
        assertEquals(2, vendor.navigationInfos.size)
        assertTrue(vendor.navigationInfos.all { it.getNavigationStatus() == 1 })
        assertEquals(listOf(1), vendor.notifications.toList())
    }

    @Test fun `initial and repeated invalid guidance never synthesize a card or cleanup`() {
        repeat(5) { link.setGuidance(null) }
        link.setGuidance(guidance.copy(remainingMeters = null))
        drain()
        assertTrue(vendor.navigationInfos.isEmpty())
        assertEquals(listOf(1), vendor.notifications.toList())
        assertEquals(0, vendor.tbtStopCalls)
        assertTrue(vendor.presentationSwitches.all { it.endsWith(",true") })
        assertTrue(logs.none { it.contains("本地提示失效") })
    }
}
