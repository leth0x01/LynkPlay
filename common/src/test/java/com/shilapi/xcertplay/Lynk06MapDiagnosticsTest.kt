package com.shilapi.xcertplay

import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test

class Lynk06MapDiagnosticsTest {
    private val lines = mutableListOf<String>()
    private val owner = Any()
    private val prefix = "10-13 14:08:10.491  1237 26368 D ECarXPowerManagerService: <ECarXScreenProjectionService>"

    @Before fun setUp() { Lynk06MapDiagnostics.resetForTest() }
    @After fun tearDown() { Lynk06MapDiagnostics.resetForTest() }
    private fun native(body: String) = Lynk06MapDiagnostics.nativeLine(owner, prefix + body, lines::add)
    private fun history() = Lynk06MapDiagnostics.report().lineSequence().filter { it.startsWith("seq=") }.toList()
    private fun header() = Lynk06MapDiagnostics.report().lineSequence().first { it.startsWith("history ") }
    private fun assertBounded() {
        val report = Lynk06MapDiagnostics.report()
        val entries = report.lineSequence().filter { it.startsWith("seq=") }.toList()
        assertTrue(entries.size <= 64)
        assertTrue(entries.all { it.length <= 160 })
        assertTrue(report.substringAfter("\nhistory ").length + "history ".length <= 8192)
        assertEquals(entries.sumOf { it.length + 1 }, Regex("chars=(\\d+)").find(header())!!.groupValues[1].toInt())
    }

    @Test fun historyKeepsStartupAndRecentEventsAndEvictsOldestTailAtCountLimit() {
        val generation = Lynk06MapDiagnostics.beginLink(owner, lines::add)
        repeat(100) { Lynk06MapDiagnostics.naviModeCall(generation, it, true) }
        val entries = history()
        assertEquals(64, entries.size)
        assertTrue(entries.first().contains("seq=1 "))
        assertTrue(entries.first().contains("kind=link-start"))
        assertTrue(entries[7].contains("mode=6 "))
        assertTrue(entries[8].contains("mode=44 "))
        assertTrue(entries.last().contains("mode=99 "))
        assertTrue(header().contains("truncated=37 "))
        assertBounded()
    }

    @Test fun characterBudgetIncludesRowsAndHeaderAndKeepsFirstAndLatestCarTimes() {
        // 模拟极长运行后的大序号/代次，确实触发字符预算，而不是仅触发 64 条上限。
        for ((field, value) in listOf("linkGeneration" to Long.MAX_VALUE, "historySeq" to Long.MAX_VALUE - 500)) {
            Lynk06MapDiagnostics::class.java.getDeclaredField(field).apply { isAccessible = true }.setLong(null, value)
        }
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        // 长的 MCU 合并项使字符预算先于条目预算触发。
        repeat(150) { i ->
            val body = "sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY ${if (i % 2 == 0) "open" else "close"}"
            native(body)
            Lynk06MapDiagnostics.nativeLine(owner, prefix.replace("14:08:10.491", "14:09:20.123") + body, lines::add)
            assertBounded()
        }
        assertTrue(history().size < 64)
        assertTrue(history().first().contains("kind=capture-start"))
        assertTrue(history().last().contains("kind=mcu-close n=2 at=10-13 14:08:10.491 lastAt=10-13 14:09:20.123"))
        assertTrue(Regex("truncated=[1-9]\\d*").containsMatchIn(header()))
    }

    @Test fun repeatedMcuEventsMergeWithoutNewRevisionOrLosingOriginalEventTime() {
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open")
        val revision = Lynk06MapDiagnostics.snapshot().revision
        repeat(1000) {
            Lynk06MapDiagnostics.nativeLine(owner, prefix.replace("14:08:10.491", "14:09:20.123") +
                "sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open", lines::add)
        }
        assertEquals(2, history().size)
        assertEquals(revision, Lynk06MapDiagnostics.snapshot().revision)
        assertTrue(history().last().contains("n=1001 at=10-13 14:08:10.491 lastAt=10-13 14:09:20.123"))
        assertTrue(header().contains("merged=1000 "))
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY close")
        assertEquals(3, history().size)
        assertTrue(history().last().contains("kind=mcu-close n=1"))
    }

    @Test fun callResultsRetainRawBooleansAndNeverChangeCurrentState() {
        val old = Lynk06MapDiagnostics.beginLink(owner, lines::add)
        Lynk06MapDiagnostics.navigation(owner, true, lines::add)
        Lynk06MapDiagnostics.endLink(owner, lines::add)
        val generation = Lynk06MapDiagnostics.beginLink(Any(), lines::add)
        val before = Lynk06MapDiagnostics.snapshot()
        Lynk06MapDiagnostics.projectionCall(old, false, true)
        Lynk06MapDiagnostics.projectionCall(generation, true, true)
        Lynk06MapDiagnostics.projectionCall(generation, true, false)
        Lynk06MapDiagnostics.projectionCall(old, false, false)
        Lynk06MapDiagnostics.naviModeCall(generation, 3, true)
        Lynk06MapDiagnostics.naviModeCall(generation, 3, false)
        Lynk06MapDiagnostics.naviModeCall(generation, 3, null)
        assertEquals(before, Lynk06MapDiagnostics.snapshot())
        val text = history().joinToString("\n")
        assertTrue(text.contains("gen=$old kind=projection-off-returned"))
        assertTrue(text.contains("gen=$old kind=projection-off-failed"))
        assertTrue(text.contains("kind=projection-on-returned"))
        assertTrue(text.contains("kind=projection-on-failed"))
        assertTrue(text.contains("kind=navi-mode-returned n=1 mode=3 return=true"))
        assertTrue(text.contains("kind=navi-mode-returned n=1 mode=3 return=false"))
        assertTrue(text.contains("kind=navi-mode-failed n=1 mode=3"))
        assertFalse(text.contains("sourceBinding=true"))
    }

    @Test fun historyIsWhitelistedRedactedAndDiagnosticFailureDoesNotInterruptState() {
        val generation = Lynk06MapDiagnostics.beginLink(owner) { error("token=synthetic-secret road=private-road") }
        Lynk06MapDiagnostics.navigation(owner, true) { error("raw-exception-message") }
        Lynk06MapDiagnostics.presentation(owner, true, true, 0, 1f, 1, true, true, "create", lines::add)
        Lynk06MapDiagnostics.presentation(owner, false, false, 4, 0f, 1, false, false,
            "token=synthetic-secret https://example.invalid/cover", lines::add)
        Lynk06MapDiagnostics.capture(owner, "token=synthetic-secret", lines::add)
        Lynk06MapDiagnostics.naviModeCall(generation, Int.MAX_VALUE, null)
        val entries = history()
        assertTrue(entries.all { DiagnosticRedactor.redact(it) == it })
        val text = entries.joinToString("\n")
        listOf("token", "synthetic-secret", "private-road", "raw-exception-message", "example.invalid", "Surface", "Throwable")
            .forEach { assertFalse(text.contains(it)) }
        assertEquals(true, Lynk06MapDiagnostics.snapshot().navigationRequested)
        assertTrue(text.contains("kind=navi-mode-failed"))
        assertBounded()
    }

    @Test fun presentationRecordsFirstValidSurfaceAndStreamAndWindowTransitionsNotRepeatedUpdates() {
        fun present(visible: Boolean, surface: Boolean, stream: Boolean, reason: String) =
            Lynk06MapDiagnostics.presentation(owner, true, visible, if (visible) 0 else 4,
                if (visible) 1f else 0f, 1, surface, stream, reason, lines::add)
        present(false, false, false, "create")
        present(true, true, true, "surface-created")
        repeat(100) { present(true, true, true, "stream-change") }
        present(false, false, false, "surface-destroyed")
        present(true, true, true, "surface-created")
        val entries = history()
        assertEquals(1, entries.count { it.contains("kind=presentation-first-surface") })
        assertEquals(1, entries.count { it.contains("kind=presentation-first-stream") })
        assertEquals(2, entries.count { it.contains("kind=presentation-window-shown") })
        assertEquals(1, entries.count { it.contains("kind=presentation-window-hidden") })
        assertEquals(1, entries.count { it.contains("kind=presentation-surface-lost") })
    }

    @Test fun captureLifecycleCloseRetentionAndResetAreExplicit() {
        Lynk06MapDiagnostics.beginLink(owner, lines::add)
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        Lynk06MapDiagnostics.capture(owner, "running", lines::add)
        Lynk06MapDiagnostics.capture(owner, "rate-limited", lines::add)
        Lynk06MapDiagnostics.capture(owner, "stopped", lines::add)
        Lynk06MapDiagnostics.endLink(owner, lines::add)
        val entries = history()
        listOf("link-start", "capture-start", "capture-running", "capture-gap", "capture-stopped", "link-close")
            .forEach { kind -> assertTrue(entries.any { it.contains("kind=$kind ") }) }
        Lynk06MapDiagnostics.endLink(owner, lines::add)
        assertEquals(entries, history())
        Lynk06MapDiagnostics.resetForTest()
        assertTrue(history().isEmpty())
        assertTrue(header().contains("truncated=0 merged=0"))
        Lynk06MapDiagnostics.beginLink(Any(), lines::add)
        assertTrue(history().single().startsWith("seq=1 ms=0 wall="))
        assertTrue(history().single().contains("gen=1 kind=link-start"))
    }

    @Test fun historySequenceAndMonotonicRelativeTimeSurviveConcurrentReports() {
        val generation = Lynk06MapDiagnostics.beginLink(owner, lines::add)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val workers = List(3) { worker ->
            Thread {
                runCatching {
                    repeat(100) {
                        Lynk06MapDiagnostics.naviModeCall(generation, worker * 100 + it, true)
                        val report = Lynk06MapDiagnostics.report()
                        assertTrue(report.substringAfter("\nhistory ").length + "history ".length <= 8192)
                    }
                }.onFailure { failure.compareAndSet(null, it) }
            }.apply { start() }
        }
        workers.forEach { it.join() }
        failure.get()?.let { throw it }
        val seq = history().map { Regex("seq=(\\d+)").find(it)!!.groupValues[1].toLong() }
        val ms = history().map { Regex("ms=(\\d+)").find(it)!!.groupValues[1].toLong() }
        assertEquals(seq.sorted().distinct(), seq)
        assertEquals(ms.sorted(), ms)
        assertTrue(history().all { Regex("wall=\\d{2}:\\d{2}:\\d{2}\\.\\d{3}").containsMatchIn(it) })
        assertBounded()
    }

    @Test fun mapsOemOpenAndCloseIndependentlyOfNavigationAndAndroidWindow() {
        Lynk06MapDiagnostics.beginLink(owner, lines::add)
        Lynk06MapDiagnostics.navigation(owner, true, lines::add)
        Lynk06MapDiagnostics.link(owner, true, true, 1, 0, lines::add)
        Lynk06MapDiagnostics.presentation(owner, true, true, 0, 1f, 1, true, true, "create", lines::add)
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open")
        assertTrue(Lynk06MapDiagnostics.snapshot().appMapReady)
        assertEquals(true, Lynk06MapDiagnostics.snapshot().lastMcuProjectionRequest)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY close")
        val snapshot = Lynk06MapDiagnostics.snapshot()
        assertTrue(snapshot.appMapReady)
        assertEquals(true, snapshot.navigationRequested)
        assertEquals(false, snapshot.lastMcuProjectionRequest)
        assertTrue(Lynk06MapDiagnostics.report().contains("physicalVisibility=unknown"))
    }

    @Test fun rejectedStartIsNotAnMcuOpenRequest() {
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        native("isEnableScreenProjection isFactoryReset=false isNaviNotStarted=true")
        native("isEnableScreenProjection ihuState=17 lcdState=0")
        native("startScreenProjection start=true mIsECarXSingalConnect=true not enable Screen Projection.")
        val snapshot = Lynk06MapDiagnostics.snapshot()
        assertEquals(true, snapshot.nativeRejected)
        assertEquals(true, snapshot.naviNotStarted)
        assertEquals(false, snapshot.factoryReset)
        assertEquals(17, snapshot.ihuState)
        assertEquals(0, snapshot.lcdState)
        assertNull(snapshot.lastMcuProjectionRequest)
    }

    @Test fun ignoresForeignTagsMalformedValuesAndOldCaptureOwners() {
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        Lynk06MapDiagnostics.nativeLine(owner, prefix.replace("ECarXPowerManagerService", "OtherApp") +
            "sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open", lines::add)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY opened")
        native("startScreenProjection start=maybe mIsECarXSingalConnect=true")
        assertNull(Lynk06MapDiagnostics.snapshot().lastNativeEvent)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open")
        Lynk06MapDiagnostics.capture(Any(), "starting", lines::add)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY close")
        assertNull(Lynk06MapDiagnostics.snapshot().lastMcuProjectionRequest)
    }

    @Test fun oldLinkAndPresentationCannotOverwriteTheirReplacements() {
        Lynk06MapDiagnostics.beginLink(owner, lines::add)
        val next = Any()
        Lynk06MapDiagnostics.beginLink(next, lines::add)
        Lynk06MapDiagnostics.navigation(next, true, lines::add)
        Lynk06MapDiagnostics.endLink(owner, lines::add)
        assertEquals(true, Lynk06MapDiagnostics.snapshot().navigationRequested)
        Lynk06MapDiagnostics.presentation(next, true, true, 0, 1f, 1, true, true, "create", lines::add)
        Lynk06MapDiagnostics.presentation(owner, false, false, 4, 0f, 1, false, false, "stop", lines::add)
        assertTrue(Lynk06MapDiagnostics.snapshot().appMapReady)
        Lynk06MapDiagnostics.presentation(next, false, true, 0, 1f, 1, true, true, "stop", lines::add)
        assertFalse(Lynk06MapDiagnostics.snapshot().appMapReady)
    }

    @Test fun correlationSurvivesRedactionAndRepeatedPowerLogsDoNotFloodTransitions() {
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open")
        val revision = Lynk06MapDiagnostics.snapshot().revision
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open")
        assertEquals(revision, Lynk06MapDiagnostics.snapshot().revision)
        assertTrue(DiagnosticRedactor.redact("封面事件 ${Lynk06MapDiagnostics.context()}")!!.contains("mapRevision=$revision"))
        assertTrue(lines.all { DiagnosticRedactor.redact(it) == it })
        assertTrue(lines.last().contains("mcuRequest=true"))
    }

    @Test fun repeatedMcuOpenRefreshesEventTimeWithoutInventingAVisibilityTransition() {
        Lynk06MapDiagnostics.capture(owner, "starting", lines::add)
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open")
        val revision = Lynk06MapDiagnostics.snapshot().revision
        Lynk06MapDiagnostics.nativeLine(owner, prefix.replace("14:08:10.491", "14:09:20.123") +
            "sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY open", lines::add)
        assertEquals(revision, Lynk06MapDiagnostics.snapshot().revision)
        assertTrue(Lynk06MapDiagnostics.report().contains("lastMcuOpenAt=10-13 14:09:20.123"))
        assertTrue(Lynk06MapDiagnostics.report().contains("mcuCloseEverSeen=false"))
        native("sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY close")
        assertTrue(Lynk06MapDiagnostics.report().contains("lastMcuCloseAt=10-13 14:08:10.491"))
        assertTrue(Lynk06MapDiagnostics.report().contains("mcuCloseEverSeen=true"))
        Lynk06MapDiagnostics.capture(Any(), "starting", lines::add)
        assertTrue(Lynk06MapDiagnostics.report().contains("lastMcuOpenAt=null lastMcuCloseAt=null"))
    }
}
