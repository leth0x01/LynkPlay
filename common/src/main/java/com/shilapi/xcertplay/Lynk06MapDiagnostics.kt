package com.shilapi.xcertplay

/** 分别记录应用地图窗口与原车投影指令，不把其中任一项冒充物理仪表像素反馈。 */
internal object Lynk06MapDiagnostics {
    internal data class Snapshot(
        val revision: Long = 0,
        val navigationRequested: Boolean? = null,
        val adapterAvailable: Boolean? = null,
        val policyShowMap: Boolean? = null,
        val menuMode: Int? = null,
        val menuCallbackMode: Int? = null,
        val presentationOption: Int? = null,
        val presentationCallbackOption: Int? = null,
        val presentationShowing: Boolean = false,
        val windowMapVisible: Boolean? = null,
        val windowVisibility: Int? = null,
        val windowAlpha: Float? = null,
        val displayId: Int? = null,
        val surfaceValid: Boolean = false,
        val streamActive: Boolean = false,
        val factoryReset: Boolean? = null,
        val naviNotStarted: Boolean? = null,
        val ihuState: Int? = null,
        val lcdState: Int? = null,
        val nativeStartRequested: Boolean? = null,
        val signalConnected: Boolean? = null,
        val nativeRejected: Boolean? = null,
        val lastMcuProjectionRequest: Boolean? = null,
        val nativeCapture: String = "not-started",
        val nativeLogGap: Boolean = false,
        val lastNativeEvent: String? = null,
    ) {
        val appMapReady: Boolean get() = presentationShowing && windowMapVisible == true &&
            windowVisibility == 0 && windowAlpha == 1f && surfaceValid && streamActive

        fun summary(): String = "mapRevision=$revision nav=$navigationRequested adapter=$adapterAvailable policyMap=$policyShowMap " +
            "menu=$menuMode menuCallback=$menuCallbackMode option=$presentationOption optionCallback=$presentationCallbackOption " +
            "presentation=$presentationShowing mapWindow=$windowMapVisible visibility=$windowVisibility alpha=$windowAlpha " +
            "display=$displayId surface=$surfaceValid stream=$streamActive appMapReady=$appMapReady " +
            "factoryReset=$factoryReset naviNotStarted=$naviNotStarted ihu=$ihuState lcd=$lcdState " +
            "nativeStart=$nativeStartRequested signal=$signalConnected rejected=$nativeRejected " +
            "mcuRequest=$lastMcuProjectionRequest capture=$nativeCapture gap=$nativeLogGap"
    }

    private const val HISTORY_LIMIT = 64
    private const val HISTORY_ENTRY_LIMIT = 160
    private const val HISTORY_CHAR_LIMIT = 8192
    // 固定首区与滚动尾部共用预算；尾部超限淘汰最旧项，启动证据不再被重复事件挤掉。
    private const val HISTORY_STARTUP_LIMIT = 8
    private const val HISTORY_HEADER_RESERVE = 256
    private enum class Kind(val text: String) {
        LINK_START("link-start"), LINK_CLOSE("link-close"),
        NAV_TRUE("navigation-true"), NAV_FALSE("navigation-false"),
        CAPTURE_START("capture-start"), CAPTURE_RUNNING("capture-running"),
        CAPTURE_STOPPED("capture-stopped"), CAPTURE_GAP("capture-gap"),
        SURFACE("presentation-first-surface"), STREAM("presentation-first-stream"),
        WINDOW_SHOWN("presentation-window-shown"), WINDOW_HIDDEN("presentation-window-hidden"),
        SURFACE_LOST("presentation-surface-lost"),
        MCU_OPEN("mcu-open"), MCU_CLOSE("mcu-close"),
        PROJECTION_ON_RETURNED("projection-on-returned"), PROJECTION_OFF_RETURNED("projection-off-returned"),
        PROJECTION_ON_FAILED("projection-on-failed"), PROJECTION_OFF_FAILED("projection-off-failed"),
        NAVI_MODE_RETURNED("navi-mode-returned"), NAVI_MODE_FAILED("navi-mode-failed"),
    }
    private data class HistoryKey(val kind: Kind, val generation: Long, val value: Int?, val detail: Int?)
    // 不持有 owner、Snapshot 或任何业务对象。所有保留文本均在进入 history 前脱敏。
    private data class HistoryEntry(
        val key: HistoryKey, val seq: Long, val elapsedMs: Long, val wallMillis: Long,
        val count: Long, val firstAt: Long?, val lastAt: Long?, val text: String,
    )
    private val history = ArrayList<HistoryEntry>()
    private var historySeq = 0L
    private var historyOriginNanos = 0L
    private var historyTruncated = 0L
    private var historyMerged = 0L
    private var linkGeneration = 0L
    private var firstSurfaceSeen = false
    private var firstStreamSeen = false

    /** 只接收内部枚举/整数及严格 MCU 时间；失败不能影响调用方。所有入口及报告共用同一锁。 */
    @Synchronized private fun remember(kind: Kind, generation: Long = linkGeneration,
        value: Int? = null, detail: Int? = null, eventAt: String? = null) {
        runCatching {
            val key = HistoryKey(kind, generation, value, detail)
            val previous = history.lastOrNull()?.takeIf { it.key == key }
            val now = System.nanoTime()
            if (historyOriginNanos == 0L) historyOriginNanos = now
            // MM-dd HH:mm:ss.SSS 来自严格 POWER 匹配；只保留整数，不另存时间字符串挤占字符预算。
            val at = eventAt?.let { time -> time.filter { it in '0'..'9' }.toLongOrNull() ?: return }
            val entry = if (previous != null) previous.copy(count = previous.count + 1, lastAt = at)
            else HistoryEntry(key, historySeq + 1, (now - historyOriginNanos) / 1_000_000,
                System.currentTimeMillis(), 1, at, at, "")
            val wall = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT).format(java.util.Date(entry.wallMillis))
            fun carTime(time: Long): String {
                val digits = time.toString().padStart(13, '0')
                return "${digits.substring(0, 2)}-${digits.substring(2, 4)} ${digits.substring(4, 6)}:" +
                    "${digits.substring(6, 8)}:${digits.substring(8, 10)}.${digits.substring(10)}"
            }
            val text = buildString {
                append("seq=${entry.seq} ms=${entry.elapsedMs} wall=$wall gen=$generation kind=${kind.text} n=${entry.count}")
                when (kind) {
                    Kind.NAVI_MODE_RETURNED -> append(" mode=$value return=${detail == 1}")
                    Kind.NAVI_MODE_FAILED -> append(" mode=$value")
                    Kind.WINDOW_SHOWN, Kind.WINDOW_HIDDEN -> append(" display=$value visibility=$detail")
                    Kind.SURFACE, Kind.STREAM, Kind.SURFACE_LOST -> append(" display=$value")
                    Kind.CAPTURE_STOPPED, Kind.CAPTURE_GAP -> append(" status=$value")
                    else -> Unit
                }
                entry.firstAt?.let { append(" at=${carTime(it)}") }
                if (entry.lastAt != entry.firstAt) entry.lastAt?.let { append(" lastAt=${carTime(it)}") }
            }
            val safe = DiagnosticRedactor.redact(text)?.take(HISTORY_ENTRY_LIMIT) ?: return
            val stored = entry.copy(text = safe)
            if (previous != null) { history[history.lastIndex] = stored; historyMerged++ }
            else { history.add(stored); historySeq++ }
            while (history.size > HISTORY_LIMIT || history.sumOf { it.text.length + 1 } >
                HISTORY_CHAR_LIMIT - HISTORY_HEADER_RESERVE) {
                history.removeAt(if (history.size > HISTORY_STARTUP_LIMIT) HISTORY_STARTUP_LIMIT else 0)
                historyTruncated++
            }
        }
    }

    /** generation 来自 beginLink；旧链路的关闭补偿仍可记录，但绝不回写当前 Snapshot。 */
    @Synchronized fun projectionCall(generation: Long, on: Boolean, returned: Boolean) {
        if (generation <= 0 || generation > linkGeneration) return
        remember(if (on) {
            if (returned) Kind.PROJECTION_ON_RETURNED else Kind.PROJECTION_ON_FAILED
        } else {
            if (returned) Kind.PROJECTION_OFF_RETURNED else Kind.PROJECTION_OFF_FAILED
        }, generation)
    }

    @Synchronized fun naviModeCall(generation: Long, mode: Int, returnValue: Boolean?) {
        if (generation <= 0 || generation > linkGeneration) return
        remember(if (returnValue == null) Kind.NAVI_MODE_FAILED else Kind.NAVI_MODE_RETURNED,
            generation, mode, returnValue?.let { if (it) 1 else 0 })
    }

    private var state = Snapshot()
    private var linkOwner: Any? = null
    private var presentationOwner: java.lang.ref.WeakReference<Any>? = null
    private var nativeOwner: Any? = null
    private var nativeObservedNanos = 0L
    private var lastMcuOpenAt: String? = null
    private var lastMcuCloseAt: String? = null

    @Synchronized fun snapshot(): Snapshot = state
    @Synchronized fun context(): String = "mapRevision=${state.revision} appMapReady=${state.appMapReady} " +
        "mcuRequest=${state.lastMcuProjectionRequest}"

    private fun change(reason: String, log: (String) -> Unit, next: Snapshot, presentationEvent: Boolean = false) {
        // link/capture 起点即使快照相同也必须进入 history；不改变既有 revision/日志去抖。
        if (next != state || presentationEvent || reason == "link-start" || reason == "link-close" || reason == "native-capture-start") {
            runCatching {
                when (reason) {
                    "link-start" -> remember(Kind.LINK_START)
                    "link-close" -> remember(Kind.LINK_CLOSE)
                    "navigation-request" -> remember(if (next.navigationRequested == true) Kind.NAV_TRUE else Kind.NAV_FALSE)
                    "native-capture-start" -> remember(Kind.CAPTURE_START)
                    "native-capture-running" -> remember(Kind.CAPTURE_RUNNING)
                    "native-capture-stopped" -> remember(Kind.CAPTURE_STOPPED, value = 0)
                    "native-capture-exited" -> remember(Kind.CAPTURE_STOPPED, value = 1)
                    "native-capture-permission-denied" -> remember(Kind.CAPTURE_STOPPED, value = 2)
                    "native-capture-rate-limited" -> remember(Kind.CAPTURE_GAP, value = 3)
                }
                if (presentationEvent) {
                    if (next.surfaceValid && !firstSurfaceSeen) {
                        remember(Kind.SURFACE, value = next.displayId); firstSurfaceSeen = true
                    }
                    if (next.streamActive && !firstStreamSeen) {
                        remember(Kind.STREAM, value = next.displayId); firstStreamSeen = true
                    }
                    if (state.surfaceValid && !next.surfaceValid) remember(Kind.SURFACE_LOST, value = next.displayId)
                    fun shown(s: Snapshot) = s.presentationShowing && s.windowMapVisible == true &&
                        s.windowVisibility == 0 && s.windowAlpha == 1f
                    if (shown(next) != shown(state)) remember(
                        if (shown(next)) Kind.WINDOW_SHOWN else Kind.WINDOW_HIDDEN,
                        value = next.displayId, detail = next.windowVisibility)
                }
            }
        }
        if (next == state) return
        state = next.copy(revision = state.revision + 1)
        runCatching { log("仪表显示诊断：reason=$reason ${state.summary()}") }
    }

    @Synchronized fun beginLink(owner: Any, log: (String) -> Unit): Long {
        linkGeneration++
        linkOwner = owner
        change("link-start", log, state.copy(navigationRequested = false, adapterAvailable = false,
            policyShowMap = false, menuMode = null, menuCallbackMode = null,
            presentationOption = null, presentationCallbackOption = null))
        return linkGeneration
    }

    @Synchronized fun navigation(owner: Any, active: Boolean, log: (String) -> Unit) {
        if (linkOwner === owner) change("navigation-request", log, state.copy(navigationRequested = active))
    }

    @Synchronized fun link(owner: Any, available: Boolean, showMap: Boolean, mode: Int?, option: Int?, log: (String) -> Unit) {
        if (linkOwner === owner) change("adapter-state", log, state.copy(adapterAvailable = available,
            policyShowMap = showMap, menuMode = mode, presentationOption = option))
    }

    @Synchronized fun callback(owner: Any, name: String, value: Int?, log: (String) -> Unit) {
        if (linkOwner !== owner) return
        val next = when (name) {
            "onChangeNaviMode" -> state.copy(menuCallbackMode = value)
            "onShowPresentationOptionChanged" -> state.copy(presentationCallbackOption = value)
            else -> state
        }
        // 回调即使值相同也保留，便于与后续 getter 对比；不根据未经核对的值切换地图。
        log("仪表显示回调：callback=$name value=$value ${context()}")
        change("callback-$name", log, next)
    }

    @Synchronized fun endLink(owner: Any, log: (String) -> Unit) {
        if (linkOwner !== owner) return
        change("link-close", log, state.copy(navigationRequested = false, adapterAvailable = false, policyShowMap = false))
        linkOwner = null
    }

    @Synchronized fun presentation(owner: Any, showing: Boolean, visible: Boolean, visibility: Int?, alpha: Float?,
        display: Int, surface: Boolean, stream: Boolean, reason: String, log: (String) -> Unit) {
        if (reason == "create" || reason == "start") {
            if (presentationOwner?.get() !== owner) { firstSurfaceSeen = false; firstStreamSeen = false }
            presentationOwner = java.lang.ref.WeakReference(owner)
        }
        if (presentationOwner?.get() !== owner) return
        change(reason, log, state.copy(presentationShowing = showing, windowMapVisible = visible,
            windowVisibility = visibility, windowAlpha = alpha, displayId = display, surfaceValid = surface, streamActive = stream),
            presentationEvent = true)
    }

    @Synchronized fun capture(owner: Any, status: String, log: (String) -> Unit) {
        if (status == "starting") {
            nativeOwner = owner
            nativeObservedNanos = 0
            lastMcuOpenAt = null
            lastMcuCloseAt = null
            change("native-capture-start", log, state.copy(factoryReset = null, naviNotStarted = null,
                ihuState = null, lcdState = null, nativeStartRequested = null, signalConnected = null,
                nativeRejected = null, lastMcuProjectionRequest = null, lastNativeEvent = null,
                nativeCapture = status, nativeLogGap = false))
        } else if (nativeOwner === owner) {
            change("native-capture-$status", log, state.copy(nativeCapture = status,
                nativeLogGap = state.nativeLogGap || status != "running"))
        }
    }

    /** 只接受已核对的 Power 服务日志，不把应用转述或其他标签当作原车反馈。 */
    @Synchronized fun nativeLine(owner: Any, line: String, log: (String) -> Unit) {
        if (nativeOwner !== owner) return
        val match = POWER.matchEntire(line) ?: return
        val body = match.groupValues[2]
        var next = state
        FLAGS.find(body)?.let { next = next.copy(factoryReset = it.groupValues[1].toBoolean(), naviNotStarted = it.groupValues[2].toBoolean()) }
        POWER_STATE.find(body)?.let { next = next.copy(ihuState = it.groupValues[1].toIntOrNull(), lcdState = it.groupValues[2].toIntOrNull()) }
        START.find(body)?.let { next = next.copy(nativeStartRequested = it.groupValues[1].toBoolean(),
            signalConnected = it.groupValues[2].toBoolean(), nativeRejected = body.endsWith("not enable Screen Projection.")) }
        MCU.matchEntire(body)?.let { mcu ->
            // 事件时间来自外层 POWER 日志，不是 MCU 匹配本身。
            val at = match.groupValues[1]
            val open = mcu.groupValues[1] == "open"
            // 重复 open 也保留原车事件时间，不能把旧的 true 当作新的投影反馈。
            if (open) lastMcuOpenAt = at else lastMcuCloseAt = at
            remember(if (open) Kind.MCU_OPEN else Kind.MCU_CLOSE, eventAt = at)
            next = next.copy(lastMcuProjectionRequest = open)
        }
        if (next == state) {
            // 相同有效事件仍更新时间，其他 Power 日志不能刷新投影证据时间。
            if (!FLAGS.containsMatchIn(body) && !POWER_STATE.containsMatchIn(body) &&
                !START.containsMatchIn(body) && !MCU.matches(body)) return
        }
        nativeObservedNanos = System.nanoTime()
        if (next != state) change("native-projection", log, next.copy(lastNativeEvent = match.groupValues[1]))
        else state = state.copy(lastNativeEvent = match.groupValues[1])
    }

    @Synchronized fun report(): String = state.summary() +
        // 本固件可能只发 open、从不发 close；没有 close 时不能把 mcuRequest=true 读成“当前在投影”。
        // 这是“采集期间曾见过 close”的闩锁，不代表现在已关闭；当前状态看 summary 的 mcuRequest。
        "\nmcuCloseEverSeen=${lastMcuCloseAt != null} lastMcuOpenAt=$lastMcuOpenAt lastMcuCloseAt=$lastMcuCloseAt " +
        "\nlastNativeEvent=${state.lastNativeEvent} " +
        "nativeObservedAgoMs=${if (nativeObservedNanos == 0L) null else (System.nanoTime() - nativeObservedNanos) / 1_000_000} " +
        "physicalVisibility=unknown（记录应用窗口与原车投影指令，未取得仪表像素回执）" +
        historyReport()

    @Synchronized private fun historyReport(): String = buildString {
        append("\nhistory count=${history.size} limit=$HISTORY_LIMIT chars=${history.sumOf { it.text.length + 1 }} " +
            "charLimit=$HISTORY_CHAR_LIMIT entryLimit=$HISTORY_ENTRY_LIMIT truncated=$historyTruncated " +
            "merged=$historyMerged startupLimit=$HISTORY_STARTUP_LIMIT\n")
        history.forEach { appendLine(it.text) }
    }

    @Synchronized internal fun resetForTest() {
        state = Snapshot(); linkOwner = null; presentationOwner = null; nativeOwner = null; nativeObservedNanos = 0
        lastMcuOpenAt = null; lastMcuCloseAt = null
        history.clear(); historySeq = 0; historyOriginNanos = 0; historyTruncated = 0; historyMerged = 0
        linkGeneration = 0; firstSurfaceSeen = false; firstStreamSeen = false
    }

    private val POWER = Regex("^(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+\\d+\\s+\\d+\\s+[VDIWEF]\\s+(?:ECarXPowerManagerService:\\s+<ECarXScreenProjectionService>|ECarXScreenProjectionService:\\s*)(.*)$")
    private val FLAGS = Regex("^isEnableScreenProjection isFactoryReset=(true|false) isNaviNotStarted=(true|false)$")
    private val POWER_STATE = Regex("^isEnableScreenProjection ihuState=(-?\\d+) lcdState=(-?\\d+)$")
    private val START = Regex("^startScreenProjection start=(true|false) mIsECarXSingalConnect=(true|false)(?: not enable Screen Projection\\.)?$")
    private val MCU = Regex("^sendBytesToMcuByPropID INFO_ID_MMI_NAVSYNCDISPLAY (open|close)$")
}
