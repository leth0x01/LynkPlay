package com.shilapi.xcertplay.airplay

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Audio lifecycle tests with real M1–M4 authentication supplied by the shared fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayAudioSessionOwnershipTest {
    private val sessions = mutableListOf<AirPlaySession>()
    private val events = mutableListOf<String>()
    private var duringStart: (() -> Unit)? = null
    private var duringStop: (() -> Unit)? = null
    private var duringMicrophoneStart: (() -> Unit)? = null
    private val engine: CarPlayMediaEngine = CarPlayMediaEngine(object : MediaSink {
        override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
            events.add("start:$firstSample")
            duringStart?.invoke()
        }
        override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
            events.add("rtp:$sample")
        }
        override fun onAudioStopped(id: AudioStreamId) {
            assertFalse(Thread.holdsLock(field(engine, "audioOutputLock")!!))
            events.add("stop")
            duringStop?.invoke()
        }
        override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
            assertFalse(Thread.holdsLock(field(engine, "audioOutputLock")!!))
            events.add("mic-start")
            duringMicrophoneStart?.invoke()
        }
        override fun onMicrophoneStopped(id: AudioStreamId) {
            assertFalse(Thread.holdsLock(field(engine, "audioOutputLock")!!))
            events.add("mic-stop")
        }
    }, microphoneEnabled = true)

    @org.junit.After fun cleanup() {
        duringStart = null
        duringStop = null
        duringMicrophoneStart = null
        sessions.forEach { engine.onSessionClosed(it); it.close() }
    }

    @Test fun emptySessionClosePreservesActiveFeedbackAndMicrophoneUntilTeardown() {
        val a = session()
        val b = session()
        setup(a, 1)
        listener(a).onStarted(10)
        engine.onSessionClosed(b)
        assertEquals(1, feedback(a).size)
        assertNull(engine.onFeedback(b))
        engine.onTeardown(a, 100)
        engine.onTeardown(a, 100)
        assertEquals(1, events.count { it == "mic-stop" })
        assertEquals(1, events.count { it == "stop" })
    }

    @Test fun emptySessionClosePreservesSilentStartButRetirementRejectsAlreadyQueuedTimer() {
        val scheduler = ManualScheduler()
        engine.javaClass.getDeclaredField("microphoneScheduler\$delegate").apply { isAccessible = true }
            .set(engine, lazy { scheduler })
        val a = session()
        val b = session()
        setup(a, 1, "speechrecognition")
        val originalTimer = scheduler.tasks.single()
        engine.onSessionClosed(b)
        originalTimer.run()
        assertEquals(listOf("mic-start"), events)
        val c = session()
        setup(c, 3, "speechrecognition")
        val pendingTimer = scheduler.tasks.last()
        val pendingListener = listener(c, "speechrecognition")
        val d = session()
        setup(d, 4, "speechrecognition")
        scheduler.tasks.last().run()
        events.clear()
        // Intentionally execute old runnables even though their Futures have been cancelled.
        originalTimer.run()
        pendingTimer.run()
        pendingListener.onStarted(30)
        engine.onSessionClosed(a)
        engine.onSessionClosed(c)
        assertTrue(events.isEmpty())
    }

    @Test fun unrelatedSessionCloseDoesNotCloseOrRemoveTheActiveCapture() {
        val directory = java.nio.file.Files.createTempDirectory("audio-ownership").toFile()
        val captureEngine = CarPlayMediaEngine(object : MediaSink {}, audioCaptureDirectory = directory)
        val a = session()
        val b = session()
        try {
            assertNotNull(captureEngine.onAudio(a, 100, description(1, "media")))
            @Suppress("UNCHECKED_CAST")
            val owners = field(captureEngine, "ordinaryAudio") as Map<CarPlayMediaEngine.StreamKey, Any>
            val owner = owners.getValue(CarPlayMediaEngine.StreamKey(a, 100, "media"))
            val capture = field(owner, "capture") as AudioPacketCapture
            val closed = field(capture, "closed") as java.util.concurrent.atomic.AtomicBoolean
            captureEngine.onSessionClosed(b)
            assertFalse(closed.get())
            (field(owner, "listener") as AudioStream.Listener).onPacket(byteArrayOf(1), null, null, null)
            assertEquals(1, field(capture, "packets"))
            captureEngine.onSessionClosed(a)
            assertTrue(closed.get())
        } finally {
            captureEngine.onSessionClosed(a)
            captureEngine.onSessionClosed(b)
            directory.deleteRecursively()
        }
    }

    @Test fun reentrantSessionCloseClosesOtherResourcesOutsideTheOutputLock() {
        val a = session()
        setup(a, 1)
        val lock = field(engine, "audioOutputLock")!!
        var closed = false
        @Suppress("UNCHECKED_CAST")
        val streams = field(engine, "streams") as MutableMap<CarPlayMediaEngine.StreamKey, java.io.Closeable>
        streams[CarPlayMediaEngine.StreamKey(a, 130)] = java.io.Closeable {
            assertFalse(Thread.holdsLock(lock))
            closed = true
        }
        duringStart = { engine.onSessionClosed(a) }
        listener(a).onStarted(10)
        assertTrue(closed)
        assertFalse(events.contains("mic-start"))
    }

    @Test fun feedbackContainsOnlyTheRequestingSession() {
        val a = session()
        val b = session()
        setup(a, 1)
        listener(a).onStarted(10)
        setup(b, 2, "media")
        listener(b, "media").onStarted(20)
        assertEquals(listOf(1L), feedback(a).map { it["streamConnectionID"] })
        assertEquals(listOf(2L), feedback(b).map { it["streamConnectionID"] })
    }

    @Test fun closingOwnerWithoutTeardownStopsBothOutputsExactlyOnce() {
        val a = session()
        setup(a, 1)
        listener(a).onStarted(10)
        engine.onSessionClosed(a)
        engine.onSessionClosed(a)
        assertEquals(listOf("start:10", "mic-start", "mic-stop", "stop"), events)
        assertNull(engine.onFeedback(a))
    }

    @Test fun replacementRejectsOldStartRtpTimerAndSessionCleanup() {
        val a = session()
        val b = session()
        setup(a, 1)
        val stale = listener(a)
        val oldMicrophone = field(owner(a), "microphoneStart") as MicrophoneStart
        setup(b, 2)
        listener(b).onStarted(20)
        events.clear()
        stale.onStarted(10)
        stale.onRtp(byteArrayOf(1), 10)
        oldMicrophone.onDownlink()
        engine.onTeardown(a, 100)
        engine.onSessionClosed(a)
        listener(b).onRtp(byteArrayOf(2), 20)
        assertEquals(listOf("rtp:20"), events)
        assertEquals(1, feedback(b).size)
    }

    @Test fun invalidReplacementHasNoEffectOnHealthyOwner() {
        val a = session()
        setup(a, 1)
        val original = listener(a)
        events.clear()
        assertNull(engine.onAudio(a, 100, mapOf("audioType" to "telephony")))
        assertSame(original, listener(a))
        original.onStarted(10)
        assertEquals(listOf("start:10", "mic-start"), events)
    }

    @Test fun reentrantTeardownCannotRestartMicrophoneOrCrossTheRetirementBarrier() {
        val a = session()
        val b = session()
        setup(a, 1)
        val stale = listener(a)
        duringStart = {
            engine.onTeardown(a, 100)
            assertNull(engine.onAudio(b, 100, description(2)))
        }
        stale.onStarted(10)
        duringStart = null
        assertFalse(events.contains("mic-start"))
        assertEquals(1, events.count { it == "stop" })
        setup(b, 2)
        listener(b).onStarted(20)
        events.clear()
        stale.onRtp(byteArrayOf(1), 10)
        assertTrue(events.isEmpty())
    }

    @Test fun sinkStopReentryCannotInstallAnOwnerBeforeCleanupCompletes() {
        val a = session()
        val b = session()
        setup(a, 1)
        duringStop = { assertNull(engine.onAudio(b, 100, description(3))) }
        setup(b, 2)
        duringStop = null
        listener(b).onStarted(20)
        assertEquals("mic-start", events.last())
    }

    @Test fun asynchronousSetupCannotCrossAnInFlightStopReservation() {
        val a = session()
        val b = session()
        setup(a, 1)
        val stale = listener(a)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        duringStop = { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }
        try {
            val retirement = executor.submit { engine.onTeardown(a, 100) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val rejected = executor.submit<Boolean> { engine.onAudio(b, 100, description(2)) == null }
            assertTrue(rejected.get(5, TimeUnit.SECONDS))
            stale.onStarted(10)
            stale.onRtp(byteArrayOf(1), 10)
            assertFalse(events.contains("start:10"))
            release.countDown()
            retirement.get(5, TimeUnit.SECONDS)
            duringStop = null
            setup(b, 3)
            listener(b).onStarted(30)
            assertEquals("mic-start", events.last())
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun reentrantRetirementWaitsForMicrophoneStartToReturnBeforeStoppingIt() {
        val a = session()
        val b = session()
        setup(a, 1)
        duringMicrophoneStart = {
            engine.onTeardown(a, 100)
            assertNull(engine.onAudio(b, 100, description(2)))
            events.add("mic-return")
        }
        listener(a).onStarted(10)
        duringMicrophoneStart = null
        assertEquals(listOf("start:10", "mic-start", "mic-return", "mic-stop", "stop"), events)
        setup(b, 3)
        listener(b).onStarted(30)
        assertEquals("mic-start", events.last())
    }

    @Test fun failedSinkCleanupDoesNotPublishASuccessorOrAllowOldOutputToRestart() {
        val a = session()
        val b = session()
        setup(a, 1)
        val stale = listener(a)
        duringStop = { throw IllegalStateException("sink cleanup failed") }
        assertNull(engine.onAudio(b, 100, description(2)))
        duringStop = null
        events.clear()
        stale.onStarted(10)
        stale.onRtp(byteArrayOf(1), 10)
        assertNull(engine.onAudio(b, 100, description(3)))
        assertTrue(events.isEmpty())
        assertNull(engine.onFeedback(b))
    }

    @Test fun stopCallbackCanCancelTheCandidateBeforeItIsPublished() {
        val a = session()
        val b = session()
        setup(a, 1)
        duringStop = { engine.onTeardown(b, 100) }
        assertNull(engine.onAudio(b, 100, description(2)))
        duringStop = null
        assertNull(engine.onFeedback(b))
        setup(b, 3)
        listener(b).onStarted(30)
        assertEquals("mic-start", events.last())
    }

    @Test fun takeoverWaitsForInFlightDeliveryThenOldCallbacksBecomeInert() {
        val a = session()
        val b = session()
        setup(a, 1)
        val stale = listener(a)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        duringStart = { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }
        try {
            val delivery = executor.submit { stale.onStarted(10) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val takeover = executor.submit { attempted.countDown(); setup(b, 2) }
            assertTrue(attempted.await(5, TimeUnit.SECONDS))
            release.countDown()
            delivery.get(5, TimeUnit.SECONDS)
            takeover.get(5, TimeUnit.SECONDS)
            duringStart = null
            listener(b).onStarted(20)
            events.clear()
            stale.onStarted(10)
            stale.onRtp(byteArrayOf(1), 10)
            engine.onSessionClosed(a)
            assertTrue(events.isEmpty())
        } finally { release.countDown(); executor.shutdownNow() }
    }

    private class ManualScheduler : ScheduledThreadPoolExecutor(1) {
        val tasks = mutableListOf<Runnable>()
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            tasks.add(command)
            return object : FutureTask<Unit>(command, Unit), ScheduledFuture<Unit> {
                override fun getDelay(unit: TimeUnit): Long = 0
                override fun compareTo(other: Delayed): Int = 0
            }
        }
    }

    private fun description(id: Long, audioType: String = "telephony") = mapOf<String, Any?>(
        "audioType" to audioType, "audioFormat" to 0x8000L,
        "streamConnectionID" to id, "dataPort" to 12345,
    )

    private fun setup(session: AirPlaySession, id: Long, audioType: String = "telephony") {
        assertNotNull(engine.onAudio(session, 100, description(id, audioType)))
    }

    @Suppress("UNCHECKED_CAST")
    private fun feedback(session: AirPlaySession) = engine.onFeedback(session)!!["streams"] as List<Map<String, Any?>>

    private fun field(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(target)

    @Suppress("UNCHECKED_CAST")
    private fun owner(session: AirPlaySession, audioType: String = "telephony"): Any =
        (field(engine, "ordinaryAudio") as Map<CarPlayMediaEngine.StreamKey, Any>)
            .getValue(CarPlayMediaEngine.StreamKey(session, 100, audioType))

    private fun listener(session: AirPlaySession, audioType: String = "telephony") =
        field(owner(session, audioType), "listener") as AudioStream.Listener

    private fun session(): AirPlaySession {
        val session = authenticatedTestSession(
            config = AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480)),
            listener = object : AirPlaySessionListener {}, media = object : AirPlayMediaHandler {},
        )
        assertTrue(session.isAuthenticated)
        sessions.add(session)
        return session
    }
}
