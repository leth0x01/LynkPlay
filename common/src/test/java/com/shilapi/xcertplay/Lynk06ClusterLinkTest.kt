package com.shilapi.xcertplay

import android.os.Looper
import com.ecarx.xui.adaptapi.diminteraction.DimInteraction
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class Lynk06ClusterLinkTest {
    private lateinit var vendor: DimInteraction
    private lateinit var link: Lynk06ClusterLink
    private val states = CopyOnWriteArrayList<Lynk06ClusterState>()
    private val logs = CopyOnWriteArrayList<String>()

    @Before fun setUp() {
        Lynk06MapDiagnostics.resetForTest()
        vendor = DimInteraction()
        DimInteraction.instance = vendor
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, { logs.add(it) })
        link.start()
        await { states.lastOrNull()?.available == true }
    }

    @After fun tearDown() {
        link.close(); await { vendor.disconnected && vendor.watcher == null }
        Lynk06MapDiagnostics.resetForTest()
    }

    private fun history() = Lynk06MapDiagnostics.report().lineSequence().filter { it.startsWith("seq=") }.toList()

    @Test fun `critical history records returned projection and raw mode boolean then survives close cleanup`() {
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        assertTrue(history().any { it.contains("kind=projection-on-returned") })
        assertTrue(history().any { it.contains("kind=navi-mode-returned n=1 mode=3 return=true") })
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        val entries = history()
        assertTrue(entries.first().contains("kind=link-start"))
        val close = entries.indexOfFirst { it.contains("kind=link-close") }
        val off = entries.indexOfFirst { it.contains("kind=projection-off-returned") }
        assertTrue(close >= 0 && off > close)
        assertEquals(false, Lynk06MapDiagnostics.snapshot().navigationRequested)
        assertEquals(false, Lynk06MapDiagnostics.snapshot().adapterAvailable)
    }

    @Test fun `critical history records projection failures without copying vendor exception messages`() {
        vendor.failPresentationSwitch = true
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        assertTrue(history().any { it.contains("kind=projection-on-failed") })
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertTrue(history().any { it.contains("kind=projection-off-failed") })
        assertFalse(history().any { it.contains("模拟投影声明失败") || it.contains("Throwable") || it.contains("Exception") })
    }

    @Test fun `critical history does not interpret false mode return as a failed call`() {
        vendor.switchAccepted = false
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        assertTrue(history().any { it.contains("kind=navi-mode-returned n=1 mode=3 return=false") })
        assertFalse(history().any { it.contains("kind=navi-mode-failed") })
    }

    @Test fun `critical history records thrown mode call without retaining raw exception or URI`() {
        val type = com.ecarx.xui.adaptapi.diminteraction.IDimMenuInteraction::class.java
        val throwingMenu = java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            if (method.name == "switchNaviMode") error("token=synthetic-secret road=private-road https://example.invalid/cover")
            method.invoke(vendor, *(args ?: emptyArray()))
        }
        Lynk06ClusterLink::class.java.getDeclaredField("menu").apply { isAccessible = true }.set(link, throwingMenu)
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        val entries = history()
        assertTrue(entries.any { it.contains("kind=navi-mode-failed n=1 mode=3") })
        assertTrue(entries.all { DiagnosticRedactor.redact(it) == it })
        listOf("synthetic-secret", "private-road", "example.invalid", "Exception", "com.ecarx")
            .forEach { raw -> assertFalse(entries.any { it.contains(raw) }) }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 12_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Thread.sleep(5)
        }
        assertTrue("异步仪表状态未在时限内完成", condition())
    }

    private fun realGuidance(meters: Int = 123) = com.shilapi.xcertplay.hud.ClusterTurnGuidance(
        5, 0, meters, "测试道路", remainingSeconds = 11280, remainingMeters = 281800,
        appleManeuverType = 14, drivingSide = 0,
    )

    @Test fun `diagnostics retain callback values even when getter and navigation remain unchanged`() {
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        vendor.mode = 1
        vendor.menuCallback!!.onChangeNaviMode(3)
        vendor.interactionCallback!!.onShowPresentationOptionChanged(2)
        await { Lynk06MapDiagnostics.snapshot().menuMode == 1 }
        val snapshot = Lynk06MapDiagnostics.snapshot()
        assertEquals(3, snapshot.menuCallbackMode)
        assertEquals(2, snapshot.presentationCallbackOption)
        assertTrue(states.last().showMap)
        assertNull(snapshot.lastMcuProjectionRequest)
    }

    @Test fun `full card retries a rejected transaction and stops publishing when real navigation ends`() {
        vendor.infoFailuresRemaining = 1
        link.setNavigation(true)
        link.setGuidance(realGuidance())
        await { vendor.navigationInfos.isNotEmpty() }
        assertEquals(105, vendor.navigationInfos.last().getNavigationTurnId())
        assertEquals(11280L, vendor.navigationInfos.last().getETA())
        link.setGuidance(realGuidance(77))
        await { vendor.navigationInfos.last().getDistanceToNextGuidancePoint() == 77L }
        link.setNavigation(false)
        await {
            vendor.notifications.lastOrNull() == 0 &&
                vendor.presentationSwitches.lastOrNull()?.endsWith(",false") == true &&
                !vendor.tbtActive
        }
        val count = vendor.navigationInfos.size
        link.setGuidance(realGuidance(50))
        // Synchronize through a menu callback rather than an arbitrary sleep.
        vendor.mode = 1
        vendor.menuCallback!!.onChangeNaviMode(1)
        await { states.lastOrNull()?.mode == 1 }
        assertEquals(count, vendor.navigationInfos.size)
        assertFalse(states.last().showMap)
    }

    @Test fun `complete navigation card waits for cluster output then publishes exactly once`() {
        link.setClusterOutputReady(false)
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        link.setGuidance(realGuidance())
        // 导航开始的模式请求完成后，菜单回调排在 guidance 后，等待 worker 完成。
        vendor.mode = 1
        vendor.menuCallback!!.onChangeNaviMode(1)
        await { states.lastOrNull()?.mode == 1 && states.lastOrNull()?.showMap == true }
        assertTrue(vendor.navigationInfos.isEmpty())
        assertEquals(0, vendor.powerOperation.attempts)
        assertEquals(listOf(1), vendor.notifications.toList())
        assertTrue(vendor.tbtActive)

        link.setClusterOutputReady(true)
        await { Lynk06ClusterLink.diagnosticReport().contains("fullNavigationInfoSent=1") }
        assertEquals(1, vendor.navigationInfos.size)
        assertEquals(1, vendor.navigationInfos.single().getNavigationStatus())
        assertEquals(listOf(false to 2), vendor.powerOperation.calls.toList())
        link.setClusterOutputReady(true)
        vendor.mode = 2
        vendor.menuCallback!!.onChangeNaviMode(2)
        await { states.lastOrNull()?.mode == 2 }
        assertEquals(1, vendor.navigationInfos.size)
        assertEquals(1, vendor.powerOperation.attempts)
    }

    @Test fun `output not ready does not block failed route end card retry or other cleanup`() {
        link.setNavigation(true)
        link.setGuidance(realGuidance())
        await { Lynk06ClusterLink.diagnosticReport().contains("fullNavigationInfoSent=1") }
        link.setClusterOutputReady(false)
        vendor.infoFailuresRemaining = 1
        link.setNavigation(false)
        await {
            vendor.endInfoCalls == 1 && vendor.notifications.lastOrNull() == 0 && !vendor.tbtActive &&
                vendor.presentationSwitches.lastOrNull()?.endsWith(",false") == true &&
                Lynk06ClusterLink.diagnosticReport().contains("navigationInfoCleanupPending=false")
        }
        assertEquals(0, vendor.infoFailuresRemaining)
        assertEquals(2, vendor.navigationInfos.size)
        assertEquals(0, vendor.navigationInfos.last().getNavigationStatus())
        assertEquals(listOf(1, 0), vendor.notifications.toList())
        assertEquals(1, vendor.tbtStopCalls)
        assertEquals(listOf(false to 2, true to 2), vendor.powerOperation.calls.toList())
    }

    @Test fun `output not ready does not block close end card after failed internal power`() {
        vendor.powerOperation.failuresRemaining = 1
        link.setNavigation(true)
        link.setGuidance(realGuidance())
        await { logs.any { it.contains("接口调用失败 模拟投屏门控失败") } }
        link.setClusterOutputReady(false)
        assertTrue(vendor.navigationInfos.isEmpty())
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertEquals(1, vendor.endInfoCalls)
        assertEquals(0, vendor.navigationInfos.single().getNavigationStatus())
        assertEquals(listOf(1, 0), vendor.notifications.toList())
        assertFalse(vendor.tbtActive)
        assertTrue(vendor.presentationSwitches.last().endsWith(",false"))
        assertEquals(listOf(true to 2), vendor.powerOperation.calls.toList())
        assertEquals(2, vendor.powerOperation.attempts)
    }

    @Test fun `firmware projection failure is consumed internally and retried only with a navigation card`() {
        vendor.powerOperation.failuresRemaining = 1
        link.setNavigation(true)
        link.setGuidance(realGuidance())
        await { logs.any { it.contains("接口调用失败 模拟投屏门控失败") } }
        assertEquals(0, vendor.powerOperation.failuresRemaining)
        assertEquals(1, vendor.powerOperation.attempts)
        assertEquals(0, vendor.navigationInfos.size)
        assertEquals(0, vendor.endInfoCalls)
        assertTrue(vendor.powerOperation.calls.isEmpty())
        assertTrue(Lynk06ClusterLink.diagnosticReport().contains("fullNavigationInfoSent=0"))
        val sentAt = android.os.SystemClock.elapsedRealtime()
        link.setGuidance(realGuidance())
        await { states.lastOrNull()?.showMap == true }
        assertTrue(android.os.SystemClock.elapsedRealtime() - sentAt < 10_000L)
        // 内部 power 故障发生在落卡前；重发成功才记录卡片，而不是反射补偿 power。
        assertEquals(1, vendor.navigationInfos.size)
        assertTrue(Lynk06ClusterLink.diagnosticReport().contains("fullNavigationInfoSent=1"))
        assertEquals(listOf(false to 2), vendor.powerOperation.calls.toList())
        assertEquals(2, vendor.powerOperation.attempts)
        link.setGuidance(realGuidance())
        // 用 worker 读菜单作为同步点，确认同一卡片节流时没有额外 power 调用。
        vendor.mode = 1
        vendor.menuCallback!!.onChangeNaviMode(1)
        await { states.lastOrNull()?.mode == 1 }
        assertTrue(android.os.SystemClock.elapsedRealtime() - sentAt < 10_000L)
        assertEquals(1, vendor.navigationInfos.size)
        assertTrue(Lynk06ClusterLink.diagnosticReport().contains("fullNavigationInfoSent=1"))
        assertEquals(listOf(false to 2), vendor.powerOperation.calls.toList())
        assertEquals(2, vendor.powerOperation.attempts)
    }

    @Test fun `firmware projection gate runs exactly once before recording a complete navigation card`() {
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        assertTrue(vendor.navigationInfos.isEmpty())
        assertEquals(0, vendor.powerOperation.attempts)
        vendor.infoFailuresRemaining = 100
        link.setGuidance(realGuidance())
        await { logs.any { it.contains("接口调用失败 模拟完整卡片发送失败") } }
        assertTrue(vendor.infoFailuresRemaining < 100)
        assertTrue(vendor.navigationInfos.isEmpty())
        assertEquals(0, vendor.powerOperation.attempts)
        vendor.infoFailuresRemaining = 0
        link.setGuidance(realGuidance())
        await { states.lastOrNull()?.showMap == true }
        assertEquals(1, vendor.navigationInfos.size)
        assertEquals(listOf(false to 2), vendor.powerOperation.calls.toList())
        assertEquals(1, vendor.powerOperation.attempts)
        val sentAt = android.os.SystemClock.elapsedRealtime()
        link.setGuidance(realGuidance())
        vendor.mode = 1
        vendor.menuCallback!!.onChangeNaviMode(1)
        await { states.lastOrNull()?.mode == 1 }
        assertTrue(android.os.SystemClock.elapsedRealtime() - sentAt < 10_000L)
        assertEquals(1, vendor.navigationInfos.size)
        assertEquals(listOf(false to 2), vendor.powerOperation.calls.toList())
        assertEquals(1, vendor.powerOperation.attempts)
    }

    @Test fun `real navigation without complete guidance never sends a synthetic card`() {
        link.setNavigation(true)
        link.setGuidance(realGuidance().copy(remainingMeters = null))
        await { states.lastOrNull()?.showMap == true }
        assertTrue(vendor.navigationInfos.isEmpty())
        assertEquals(0, vendor.powerOperation.attempts)
    }

    @Test fun `initialization does not clear OEM navigation and navigation start requests map mode once`() {
        assertTrue(vendor.notifications.isEmpty())
        assertTrue(vendor.switchRequests.isEmpty())
        assertTrue(vendor.presentationSwitches.isEmpty())
        link.setNavigation(true)
        // 替身默认简洁模式；导航开始后先调用投影声明，再请求一次地图模式，不验证物理切换。
        await { states.lastOrNull()?.showMap == true }
        assertEquals(listOf(3), vendor.switchRequests.toList())
        assertEquals(1, vendor.presentationSwitches.size)
        assertTrue(vendor.presentationSwitches.single().endsWith(",true"))
        assertTrue(vendor.tbtActive)
        vendor.mode = 2
        vendor.menuCallback!!.onChangeNaviMode(2)
        await { states.lastOrNull()?.mode == 2 }
        // 显示门控不依赖原车模式：导航期间切回简洁模式，地图窗口仍保持显示。
        assertTrue(states.last().showMap)
        // 用户手动切回简洁后，本次导航不再请求地图模式。
        assertEquals(listOf(3), vendor.switchRequests.toList())
        assertEquals(listOf(1), vendor.notifications.toList())
        link.setNavigation(false)
        await { vendor.notifications.lastOrNull() == 0 }
        // 导航结束时撤销投影声明与 TurnByTurn，把仪表还给原车导航。
        assertEquals(2, vendor.presentationSwitches.size)
        assertTrue(vendor.presentationSwitches.last().endsWith(",false"))
        assertFalse(vendor.tbtActive)
    }

    @Test fun `navigation requests map mode once even when getter already reports full mode`() {
        vendor.mode = 3
        vendor.menuCallback!!.onChangeNaviMode(3)
        await { states.lastOrNull()?.mode == 3 }
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        assertEquals(listOf(3), vendor.switchRequests.toList())

        // getter 变为 1 时只更新诊断，本次导航不重复请求。
        vendor.mode = 1
        vendor.menuCallback!!.onChangeNaviMode(1)
        await { states.lastOrNull()?.mode == 1 }
        assertTrue(states.last().showMap)
        assertEquals(listOf(3), vendor.switchRequests.toList())

        link.setNavigation(false)
        await { states.lastOrNull()?.navigating == false }
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        assertEquals(listOf(3, 3), vendor.switchRequests.toList())
    }

    @Test fun `presentation calls report only return and unknown effect for both on and off`() {
        link.setNavigation(true)
        await {
            states.lastOrNull()?.showMap == true &&
                Lynk06ClusterLink.diagnosticReport().contains("presentationSwitchOn=true") &&
                logs.any { it.contains("投影声明开启调用返回；来源绑定与效果未知") }
        }
        val report = Lynk06ClusterLink.diagnosticReport()
        assertTrue(report.contains("lastPresentationSwitchSuccess=true"))
        assertTrue(report.contains("switchFullModeAccepted=true"))
        assertTrue(report.contains("presentationOption=0"))
        assertTrue(states.last().showMap)
        assertTrue(logs.any { it.contains("接口返回 accepted=true；实际模式切换未验证（BX11 该接口为固定值）") })

        link.setNavigation(false)
        await {
            Lynk06ClusterLink.diagnosticReport().contains("presentationSwitchOn=false") &&
                Lynk06ClusterLink.diagnosticReport().contains("projectionCleanupPending=false") &&
                logs.any { it.contains("投影声明关闭调用返回；来源绑定与效果未知") }
        }
        assertTrue(Lynk06ClusterLink.diagnosticReport().contains("lastPresentationSwitchSuccess=true"))
        val projectionLogs = logs.filter { it.contains("投影声明") || it.contains("请求地图模式") }
        assertFalse(projectionLogs.any { it.contains("成功") || it.contains("已接受") || it.contains("已绑定") })
    }

    @Test fun `presentation switch failure still sends navigation and is diagnosed`() {
        vendor.failPresentationSwitch = true
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        // 投影声明失败不阻止导航状态与地图模式请求。
        assertEquals(listOf(1), vendor.notifications.toList())
        assertEquals(listOf(3), vendor.switchRequests.toList())
        val report = Lynk06ClusterLink.diagnosticReport()
        assertTrue(report.contains("lastPresentationSwitchSuccess=false"))
        assertTrue(report.contains("presentationSwitchOn=false"))
        assertTrue(logs.any { it.contains("投影声明失败") })
    }

    @Test fun `rejected map mode request still shows the map and is diagnosed`() {
        vendor.switchAccepted = false
        link.setNavigation(true)
        await { vendor.switchRequests.isNotEmpty() && states.lastOrNull()?.navigating == true }
        // 模式请求被拒不阻止地图显示；拒绝结果保留在诊断中。
        assertTrue(states.last().showMap)
        assertEquals(2, states.last().mode)
        val report = Lynk06ClusterLink.diagnosticReport()
        assertTrue(report.contains("switchFullModeAccepted=false"))
        assertTrue(report.contains("presentationOption=0"))
        assertTrue(logs.any { it.contains("接口返回 accepted=false；实际模式切换未验证") })
        assertFalse(logs.any { it.contains("已接受") || it.contains("被拒绝") })
    }

    @Test fun `close restores only navigation owned by this connection and releases callbacks`() {
        link.setNavigation(true)
        await { vendor.notifications.lastOrNull() == 1 }
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertEquals(listOf(1, 0), vendor.notifications.toList())
        assertTrue(vendor.presentationSwitches.last().endsWith(",false"))
        assertNull(vendor.menuCallback)
        assertNull(vendor.watcher)
    }

    @Test fun `route end hides map before a blocked vendor cleanup returns`() {
        link.setNavigation(true)
        await { states.lastOrNull()?.showMap == true }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        vendor.endNotificationEntered = entered
        vendor.endNotificationRelease = release
        try {
            link.setNavigation(false)
            await { entered.count == 0L }
            await { states.lastOrNull()?.showMap == false }
            assertEquals(1L, release.count)
        } finally {
            release.countDown()
        }
        await { vendor.notifications.lastOrNull() == 0 }
    }

    @Test fun `route end sends an inactive full card and retries it independently`() {
        link.setNavigation(true)
        link.setGuidance(realGuidance())
        await { vendor.navigationInfos.isNotEmpty() }
        vendor.infoFailuresRemaining = 1
        link.setNavigation(false)
        await { vendor.notifications.lastOrNull() == 0 && !vendor.tbtActive }
        await { vendor.endInfoCalls == 1 && vendor.navigationInfos.last().getNavigationStatus() == 0 }
        assertEquals(0, vendor.infoFailuresRemaining)
        assertEquals(1, vendor.endInfoCalls)
        assertEquals(2, vendor.navigationInfos.size)
        val ended = vendor.navigationInfos.last()
        assertEquals(0, ended.getNavigationStatus())
        assertEquals(0, ended.getNavigationTurnId())
        assertEquals("", ended.getNextGuidancePointName())
        assertEquals(0L, ended.getDistanceToDestination())
        assertEquals(0L, ended.getETA())
        assertEquals(listOf(1, 0), vendor.notifications.toList())
        assertEquals(1, vendor.tbtStopCalls)
        assertEquals(listOf(false to 2, true to 2), vendor.powerOperation.calls.toList())
        assertEquals(2, vendor.powerOperation.attempts)
    }

    @Test fun `failed close end card survives a new link and is cleared before reuse`() {
        link.setNavigation(true)
        link.setGuidance(realGuidance())
        await { vendor.navigationInfos.isNotEmpty() }
        vendor.infoFailuresRemaining = 3
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertTrue(Lynk06ClusterLink.diagnosticReport().contains("navigationInfoCleanupPending=true"))
        assertEquals(0, vendor.infoFailuresRemaining)
        assertEquals(0, vendor.endInfoCalls)
        assertEquals(1, vendor.navigationInfos.size)
        assertEquals(listOf(false to 2), vendor.powerOperation.calls.toList())
        assertEquals(1, vendor.powerOperation.attempts)
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, {})
        link.start()
        // 原车调用记录先更新，旧链路状态仍可能是可用；等待新链路发布清理后的诊断快照。
        await { vendor.navigationInfos.last().getNavigationStatus() == 0 && states.lastOrNull()?.available == true &&
            Lynk06ClusterLink.diagnosticReport().contains("navigationInfoCleanupPending=false") }
        assertEquals(1, vendor.endInfoCalls)
        assertEquals(2, vendor.navigationInfos.size)
        assertTrue(Lynk06ClusterLink.diagnosticReport().contains("navigationInfoCleanupPending=false"))
        assertEquals(listOf(false to 2, true to 2), vendor.powerOperation.calls.toList())
        assertEquals(2, vendor.powerOperation.attempts)
    }

    @Test fun `route end retries TBT stop after navigation status was cleared`() {
        link.setNavigation(true)
        await { vendor.tbtActive }
        vendor.tbtStopFailuresRemaining = 1
        link.setNavigation(false)
        await { vendor.notifications.lastOrNull() == 0 }
        await { !vendor.tbtActive && vendor.tbtStopCalls == 2 }
        assertEquals(listOf(1, 0), vendor.notifications.toList())
        assertTrue(vendor.presentationSwitches.last().endsWith(",false"))
    }

    @Test fun `route end retries projection release independently of other cleanup`() {
        link.setNavigation(true)
        await { vendor.tbtActive }
        vendor.presentationReleaseFailuresRemaining = 1
        link.setNavigation(false)
        await { vendor.notifications.lastOrNull() == 0 }
        await { vendor.presentationSwitches.last().endsWith(",false") }
        assertEquals(1, vendor.tbtStopCalls)
        assertEquals(listOf(1, 0), vendor.notifications.toList())
    }

    @Test fun `reconnect retains projection cleanup after repeated release failures`() {
        link.setNavigation(true)
        await { vendor.tbtActive }
        vendor.presentationReleaseFailuresRemaining = 3
        link.setNavigation(false)
        await { vendor.connectCalls >= 2 }
        await { vendor.presentationSwitches.last().endsWith(",false") }
        assertEquals(listOf(1, 0), vendor.notifications.toList())
    }

    @Test fun `close retries failed cleanup before disconnecting`() {
        link.setNavigation(true)
        await { vendor.tbtActive }
        vendor.notificationFailuresRemaining = 1
        vendor.tbtStopFailuresRemaining = 1
        vendor.presentationReleaseFailuresRemaining = 1
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertEquals(listOf(1, 0), vendor.notifications.toList())
        assertFalse(vendor.tbtActive)
        assertTrue(vendor.presentationSwitches.last().endsWith(",false"))
    }

    @Test fun `exhausted close cleanup survives a new link and finishes before navigation restarts`() {
        link.setNavigation(true)
        await { vendor.tbtActive }
        vendor.presentationReleaseFailuresRemaining = 3
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertTrue(Lynk06ClusterLink.diagnosticReport().contains("projectionCleanupPending=true"))
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, {})
        link.start()
        link.setNavigation(true)
        await { vendor.presentationSwitches.count { it.endsWith(",false") } == 1 && vendor.notifications.lastOrNull() == 1 && vendor.tbtActive }
        assertTrue(vendor.presentationSwitches.takeLast(2)[0].endsWith(",false"))
        assertTrue(vendor.presentationSwitches.last().endsWith(",true"))
        assertTrue(vendor.tbtActive)
    }

    @Test fun `new link waits for closing retries before taking navigation ownership`() {
        link.setNavigation(true)
        await { vendor.tbtActive }
        vendor.notificationFailuresRemaining = 1
        val previous = link
        previous.close()
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, {})
        link.start()
        link.setNavigation(true)
        await { vendor.notifications.toList() == listOf(1, 0, 1) && vendor.tbtActive }
        assertEquals(1, vendor.naviCallbacks.size)
        assertEquals(1, vendor.interactionCallbacks.size)
        assertTrue(vendor.presentationSwitches.last().endsWith(",true"))
    }

    @Test fun `reconnect replaces callbacks without leaving previous registrations`() {
        vendor.watcher!!.onDisConnected()
        await { vendor.connectCalls == 2 && vendor.menuRegistrationCalls == 2 && vendor.naviCallbacks.size == 1 && vendor.interactionCallbacks.size == 1 }
        assertEquals(1, vendor.naviCallbacks.size)
        assertEquals(1, vendor.interactionCallbacks.size)
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertTrue(vendor.naviCallbacks.isEmpty())
        assertTrue(vendor.interactionCallbacks.isEmpty())
    }

    @Test fun `first read failure automatically recovers without a service callback`() {
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        states.clear()
        vendor = DimInteraction().apply { readFailuresRemaining = 1; mode = 3 }
        DimInteraction.instance = vendor
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, {})
        link.start()
        await { states.lastOrNull()?.available == true }
        assertEquals(2, vendor.readCalls)
        assertEquals(1, vendor.connectCalls)
    }

    @Test fun `repeated read failures reconnect and republish session navigation`() {
        link.setNavigation(true)
        await { vendor.notifications.lastOrNull() == 1 }
        vendor.failRead = true
        vendor.menuCallback!!.onChangeNaviMode(3)
        await { vendor.connectCalls >= 2 }
        vendor.failRead = false
        vendor.mode = 3
        await { states.lastOrNull()?.showMap == true }
        assertEquals(listOf(1, 1), vendor.notifications.toList())
        link.close()
        await { vendor.watcher == null }
        assertEquals(listOf(1, 1, 0), vendor.notifications.toList())
    }

    @Test fun `navigation notification failure automatically retries`() {
        vendor.notificationFailuresRemaining = 1
        link.setNavigation(true)
        await { states.lastOrNull()?.navigating == true }
        assertEquals(listOf(1), vendor.notifications.toList())
        vendor.notificationFailuresRemaining = 1
        link.setNavigation(false)
        await { vendor.notifications.lastOrNull() == 0 }
        await { states.lastOrNull()?.available == true }
    }

    @Test fun `service disconnect automatically reconnects`() {
        vendor.watcher!!.onDisConnected()
        await { vendor.connectCalls == 2 && states.lastOrNull()?.available == true }
    }

    @Test fun `diagnostic report reflects the attached link`() {
        val report = Lynk06ClusterLink.diagnosticReport()
        assertTrue(report.contains("linkCreated=true"))
        assertTrue(report.contains("adapterCreated=true"))
        assertTrue(report.contains("watcherRegistered=true"))
        assertTrue(report.contains("adapterConnected=true"))
        assertTrue(report.contains("menuAttached=true"))
        assertTrue(report.contains("naviAttached=true"))
        assertTrue(report.contains("lastError=none"))
        assertTrue(report.contains("presentationOption=0"))
        assertTrue(report.contains("naviCallbackRegistered=true"))
        assertTrue(report.contains("interactionCallbackRegistered=true"))
        assertTrue(report.contains("projectionDeclarationEffect=unknown"))
        assertTrue(report.contains("BX11 setPresentationToDimSwitch 为空实现/no-op；调用返回不代表来源绑定"))
        assertTrue(report.contains("presentationSwitchOn 为本地调用记账"))
        assertTrue(report.contains("lastPresentationSwitchSuccess 仅记录调用返回/失败，来源绑定与效果未知"))
        assertTrue(report.contains("BX11 getShowPresentationOption 固定返回 0；0 不代表物理投影关闭"))
        assertTrue(report.contains("switchFullModeAccepted 为接口原始返回值"))
        assertFalse(report.contains("projectionGateReleased"))
        assertNotNull(vendor.naviCallback)
        assertNotNull(vendor.interactionCallback)
    }

    @Test fun `diagnostic report shows navigation notification and mode`() {
        link.setNavigation(true)
        await { states.lastOrNull()?.navigating == true }
        vendor.mode = 3
        vendor.menuCallback!!.onChangeNaviMode(3)
        await { states.lastOrNull()?.showMap == true }
        val report = Lynk06ClusterLink.diagnosticReport()
        assertTrue(report.contains("navigationRequested=true"))
        assertTrue(report.contains("navigationSent=true"))
        assertTrue(report.contains("lastNotifySuccess=true"))
        assertTrue(report.contains("naviMode=3"))
        assertTrue(report.contains("showMap=true"))
    }

    @Test fun `missing connect callback retries until the service returns`() {
        vendor.suppressConnectCallback = true
        vendor.watcher!!.onDisConnected()
        await { vendor.connectCalls >= 2 }
        vendor.suppressConnectCallback = false
        await { vendor.connectCalls >= 3 && states.lastOrNull()?.available == true }
    }

    @Test fun `close cancels a pending recovery`() {
        vendor.failRead = true
        vendor.menuCallback!!.onChangeNaviMode(3)
        await { states.lastOrNull()?.available == false }
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        val readCalls = vendor.readCalls
        val connectCalls = vendor.connectCalls
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(readCalls, vendor.readCalls)
        assertEquals(connectCalls, vendor.connectCalls)
    }

    @Test fun `ABI snapshot lists runtime signatures without invoking vendor methods`() {
        val readCalls = vendor.readCalls
        val snapshot = Lynk06ClusterAbiProbe.snapshot()
        assertTrue(snapshot.any { it.contains("getNaviMode()") })
        assertTrue(snapshot.any { it.contains("notifyNavigationStatus(int)") })
        assertTrue(snapshot.any { it.contains("onDisConnected()") })
        assertEquals(readCalls, vendor.readCalls)
        assertTrue(vendor.notifications.isEmpty())
    }

    @Test fun `ABI runtime failure does not prevent connection and is attempted once`() {
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        states.clear()
        var probeCalls = 0
        val logs = CopyOnWriteArrayList<String>()
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, { logs.add(it) },
            abiSnapshot = { probeCalls++; throw SecurityException("模拟 ROM 拒绝反射") })
        link.start()
        await { states.lastOrNull()?.available == true }
        assertTrue(logs.any { it.contains("ABI：采集失败") })
        vendor.watcher!!.onDisConnected()
        await { states.lastOrNull()?.available == false }
        await { states.lastOrNull()?.available == true }
        assertEquals(1, probeCalls)
    }

    @Test fun `slow service connection is allowed to finish without being disconnected`() {
        vendor.connectCallbackDelayMillis = 2500
        vendor.watcher!!.onDisConnected()
        await { states.lastOrNull()?.available == false }
        await { states.lastOrNull()?.available == true }
        assertEquals(2, vendor.connectCalls)
    }

    @Test fun `cold start waits for a slow initial connection`() {
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        states.clear()
        vendor = DimInteraction().apply { connectCallbackDelayMillis = 2500 }
        DimInteraction.instance = vendor
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, {})
        link.start()
        await { states.lastOrNull()?.available == true }
        assertEquals(1, vendor.connectCalls)
    }

    @Test fun `missing callbacks reduce reconnect pressure with increasing delays`() {
        vendor.suppressConnectCallback = true
        vendor.watcher!!.onDisConnected()
        await { vendor.connectCalls >= 4 }
        val times = vendor.connectTimes.toList().take(4)
        val firstRetryGap = times[2] - times[1]
        val secondRetryGap = times[3] - times[2]
        assertTrue("连接等待应超过瞬时读取重试间隔", firstRetryGap >= 5000)
        assertTrue("持续缺失回调时应增加退避", secondRetryGap > firstRetryGap)
    }

    @Test fun `first watcher registration failure retries initialization and recovers`() {
        assertWatcherRegistrationRecovers(afterStoringWatcher = false)
    }

    @Test fun `partial watcher registration failure is cleaned up before retry`() {
        assertWatcherRegistrationRecovers(afterStoringWatcher = true)
    }

    private fun assertWatcherRegistrationRecovers(afterStoringWatcher: Boolean) {
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        states.clear()
        vendor = DimInteraction().apply {
            watcherRegistrationFailuresRemaining = 1
            failAfterStoringWatcher = afterStoringWatcher
        }
        DimInteraction.instance = vendor
        link = Lynk06ClusterLink(RuntimeEnvironment.getApplication(), { states.add(it) }, {})
        link.start()
        await { states.lastOrNull()?.available == true }
        assertEquals(2, vendor.createCalls)
        assertEquals(2, vendor.watcherRegistrationCalls)
        assertEquals(1, vendor.connectCalls)
        assertEquals(1, vendor.watcherUnregisterCalls)
        if (afterStoringWatcher) {
            val menuRegistrations = vendor.menuRegistrationCalls
            vendor.failedWatcher!!.onConnected()
            // 后续 worker 操作完成后，确认旧回调没有再次获取和注册菜单接口。
            link.setNavigation(true)
            await { states.lastOrNull()?.navigating == true }
            assertEquals(menuRegistrations, vendor.menuRegistrationCalls)
        }
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
    }

    @Test fun `read failure hides map and teardown still restores navigation`() {
        link.setNavigation(true)
        await { vendor.notifications.lastOrNull() == 1 }
        vendor.failRead = true
        vendor.menuCallback!!.onChangeNaviMode(3)
        await { states.lastOrNull()?.available == false }
        assertFalse(states.last().showMap)
        link.setNavigation(false)
        await { vendor.notifications.lastOrNull() == 0 }
        link.close()
        await { vendor.disconnected && vendor.watcher == null }
        assertEquals(listOf(1, 0), vendor.notifications.toList())
    }
}
