package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A replaced screen stream's thread may still be delivering when its successor starts. Its codec, config and
 * frames must not reach the sink, which by then belongs to the successor's decoder.
 */
@RunWith(RobolectricTestRunner::class) // CarPlayMediaEngine.onScreen logs through android.util.Log.
@Config(sdk = [29], manifest = Config.NONE)
class CurrentScreenListenerTest {
    private sealed class Event {
        data class Codec(val type: Int, val codec: VideoCodec) : Event()
        data class CodecData(val type: Int, val data: List<Byte>) : Event()
        data class Frame(val type: Int, val data: List<Byte>) : Event()
        data class TimedFrame(val type: Int, val data: List<Byte>, val senderNanos: Long, val arrivalNanos: Long) : Event()
    }

    /** Records the four video deliveries; the 4-argument frame is recorded on its own, not via the 3-argument default. */
    private class RecordingSink : MediaSink {
        val events: MutableList<Event> = Collections.synchronizedList(mutableListOf())
        val activity: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
        var ownershipLock: Any? = null
        override fun onScreenStreamActive(type: Int, active: Boolean) {
            ownershipLock?.let { assertFalse("Sink callback under screen ownership lock", Thread.holdsLock(it)) }
            activity += active
        }
        override fun onVideoCodec(type: Int, codec: VideoCodec) { events += Event.Codec(type, codec) }
        override fun onVideoConfig(type: Int, codecData: ByteArray) { events += Event.CodecData(type, codecData.toList()) }
        override fun onVideoFrame(type: Int, naluBytes: ByteArray) { events += Event.Frame(type, naluBytes.toList()) }
        override fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
            events += Event.TimedFrame(type, naluBytes.toList(), senderNanos, arrivalNanos)
        }
        fun take(): List<Event> = synchronized(events) { events.toList().also { events.clear() } }
    }

    private val config = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
    private val frame = byteArrayOf(0, 0, 0, 1, 0x65, 0x11)
    private val timedFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x22)

    private fun ScreenStream.Listener.deliverAll(codec: VideoCodec = VideoCodec.H265) {
        onCodec(codec)
        onConfig(config)
        onFrame(frame)
        onFrame(timedFrame, 1_234_567_890L, 9_876_543_210L)
    }

    private fun expected(type: Int, codec: VideoCodec = VideoCodec.H265) = listOf(
        Event.Codec(type, codec),
        Event.CodecData(type, config.toList()),
        Event.Frame(type, frame.toList()),
        Event.TimedFrame(type, timedFrame.toList(), 1_234_567_890L, 9_876_543_210L),
    )

    @Test
    fun currentStreamDeliversEveryCallbackWithItsTypeAndTimes() {
        val sink = RecordingSink()
        val current = AtomicBoolean(true)
        val listener = currentScreenListener(111, sink) { current.get() }

        listener.deliverAll()

        assertEquals(expected(111), sink.take())
    }

    @Test
    fun replacedStreamDeliversNothing() {
        val sink = RecordingSink()
        val current = AtomicBoolean(true)
        val listener = currentScreenListener(110, sink) { current.get() }
        listener.deliverAll(VideoCodec.H264)
        assertEquals(expected(110, VideoCodec.H264), sink.take())

        current.set(false) // A replacing stream for the same key has been registered.
        listener.deliverAll(VideoCodec.H264)

        assertEquals(emptyList<Event>(), sink.take())
    }

    @Test
    fun currencyIsCheckedAtEachDeliveryNotOnce() {
        val sink = RecordingSink()
        val current = AtomicBoolean(true)
        var checks = 0
        val listener = currentScreenListener(110, sink) { checks++; current.get() }

        listener.onCodec(VideoCodec.H264)
        listener.onConfig(config)
        current.set(false)
        listener.onFrame(frame)
        listener.onFrame(timedFrame, 1L, 2L)

        assertEquals(4, checks)
        assertEquals(
            listOf(Event.Codec(110, VideoCodec.H264), Event.CodecData(110, config.toList())),
            sink.take(),
        )
    }

    @Test
    fun onScreenStopsTheReplacedStreamsListenerForTheSameKey() {
        val sink = RecordingSink()
        val engine = CarPlayMediaEngine(sink)
        val session = testSession()
        try {
            withSharedSecret(session)
            val streams = streamsOf(engine)
            val mainKey = CarPlayMediaEngine.StreamKey(session, 110)

            assertNotNull(engine.onScreen(session, 110, mapOf("streamConnectionID" to 1L)))
            val first = streams[mainKey] as ScreenStream
            val firstListener = listenerOf(first)
            firstListener.deliverAll()
            assertEquals(expected(110), sink.take())

            // The cluster stream of the same session has a different key and is not affected by the replacement.
            assertNotNull(engine.onScreen(session, 111, mapOf("streamConnectionID" to 3L)))
            val clusterListener = listenerOf(streams[CarPlayMediaEngine.StreamKey(session, 111)] as ScreenStream)

            assertNotNull(engine.onScreen(session, 110, mapOf("streamConnectionID" to 2L)))
            val second = streams[mainKey] as ScreenStream
            assertNotSame(first, second)
            val secondListener = listenerOf(second)

            // The replaced stream's thread was already past its read when it was closed and still delivers.
            firstListener.deliverAll()
            firstListener.onClosed(null) // A delayed EOF from the retired generation is harmless.
            assertFalse(session.isClosed)
            assertTrue(sink.activity.all { it })
            assertEquals(emptyList<Event>(), sink.take())

            secondListener.deliverAll(VideoCodec.H264)
            assertEquals(expected(110, VideoCodec.H264), sink.take())
            clusterListener.deliverAll()
            assertEquals(expected(111), sink.take())
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun currentOwnerEndClosesSessionAndRejectsSetupDuringTermination() {
        val session = testSession()
        lateinit var engine: CarPlayMediaEngine
        var attemptedReplacement = false
        val activity = mutableListOf<Boolean>()
        val sink = object : MediaSink {
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                activity += active
                if (!active && !attemptedReplacement) {
                    attemptedReplacement = true
                    // The current screen was removed, but session.close has not run yet.
                    assertFalse(session.isClosed)
                    assertNull(engine.onScreen(session, type, mapOf("streamConnectionID" to 2L)))
                }
            }
        }
        engine = CarPlayMediaEngine(sink)
        try {
            withSharedSecret(session)
            assertNotNull(engine.onScreen(session, 110, mapOf("streamConnectionID" to 1L)))
            val screen = streamsOf(engine)[CarPlayMediaEngine.StreamKey(session, 110)] as ScreenStream
            // Keep the fixture's listening socket under test ownership when invoking its callback directly.
            screen.use { listenerOf(it).onClosed(null) }
            assertTrue(session.isClosed)
            assertTrue(attemptedReplacement)
            assertEquals(listOf(true, false), activity)
            assertTrue(streamsOf(engine).isEmpty())
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test
    fun missingControlEndpointsDeclineScreenWithoutActivatingSink() {
        val sink = RecordingSink()
        val engine = CarPlayMediaEngine(sink)
        val session = testSession(endpoints = false)
        try {
            withSharedSecret(session)
            assertNull(engine.onScreen(session, 110, mapOf("streamConnectionID" to 1L)))
            assertTrue(streamsOf(engine).isEmpty())
            assertTrue(sink.activity.isEmpty())
            assertFalse(session.isClosed)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test fun cancelledPendingScreenCannotOverwriteSuccessorHandlers() {
        var recovery: (() -> Unit)? = null
        var diagnostic: ((String) -> Unit)? = null
        val recoveryPublications = AtomicInteger()
        val diagnosticPublications = AtomicInteger()
        val rendered = AtomicInteger()
        val sink = object : MediaSink {
            override fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {
                recovery = handler
                recoveryPublications.incrementAndGet()
            }
            override fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {
                diagnostic = handler
                diagnosticPublications.incrementAndGet()
            }
            override fun onScreenStreamActive(type: Int, active: Boolean) {
                if (!active) { recovery = null; diagnostic = null }
            }
        }
        val engine = CarPlayMediaEngine(sink)
        PairVerifyTestPeer(media = engine, listener = object : AirPlaySessionListener {
            override fun onVideoFrameRendered(session: AirPlaySession) { rendered.incrementAndGet() }
        }).use { peer ->
            peer.authenticate()
            peer.write(peer.control.encrypt(request("SETUP", "*", BplistCodec.encode(emptyMap<String, Any?>()))))
            val ports = BplistCodec.decode(peer.readEncrypted().body) as Map<*, *>
            Socket("::1", (ports["eventPort"] as Number).toInt()).use { event ->
                event.soTimeout = 3000
                val cipher = ControlCipher(peer.key("Events-Salt", "Events-Write-Encryption-Key"),
                    peer.key("Events-Salt", "Events-Read-Encryption-Key"))
                await { peer.session.sendCommand(mapOf("type" to "probe")) }
                peer.readEncrypted(event, cipher)
                val reached = CountDownLatch(1)
                val release = CountDownLatch(1)
                val failure = AtomicReference<Throwable?>()
                val result = AtomicReference<Int?>()
                engine.afterScreenPrepared = {
                    reached.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                val setupA = Thread {
                    try { result.set(engine.onScreen(peer.session, 110, mapOf("streamConnectionID" to 51L))) }
                    catch (error: Throwable) { failure.set(error) }
                }.apply { start() }
                try {
                    assertTrue(reached.await(3, TimeUnit.SECONDS))
                    assertEquals(0, recoveryPublications.get())
                    assertEquals(0, diagnosticPublications.get())
                    engine.onTeardown(peer.session, 110)
                    engine.afterScreenPrepared = null
                    assertNotNull(engine.onScreen(peer.session, 110, mapOf("streamConnectionID" to 52L)))
                    release.countDown()
                    setupA.join(3000)
                    assertFalse(setupA.isAlive)
                    failure.get()?.let { throw AssertionError("Cancelled A failed", it) }
                    assertNull(result.get())
                    assertEquals(1, recoveryPublications.get())
                    assertEquals(1, diagnosticPublications.get())
                    requireNotNull(recovery).invoke()
                    val command = peer.readEncrypted(event, cipher)
                    assertEquals("/command", command.path)
                    assertEquals("forceKeyFrame", (BplistCodec.decode(command.body) as Map<*, *>)["type"])
                    requireNotNull(diagnostic).invoke("first frame rendered")
                    assertEquals(1, rendered.get())
                    assertFalse(peer.session.isClosed)
                } finally {
                    release.countDown()
                    setupA.join(3000)
                    engine.afterScreenPrepared = null
                }
            }
        }
    }

    @Test fun realSessionCloseCancelsScreenPausedBeforeInstallation() = cancelledInstallation(true)
    @Test fun teardownCancelsScreenPausedBeforeInstallation() = cancelledInstallation(false)
    @Test fun realCloseBetweenAdmissionAndRegistrationSharesOwnershipLock() = cancelledInstallation(true, true)

    private fun cancelledInstallation(closeSession: Boolean, registration: Boolean = false) {
        val sink = RecordingSink()
        val engine = CarPlayMediaEngine(sink)
        sink.ownershipLock = CarPlayMediaEngine::class.java.getDeclaredField("screenOwnershipLock")
            .apply { isAccessible = true }.get(engine)
        PairVerifyTestPeer(media = engine).use { peer ->
            peer.authenticate()
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
            val candidate = AtomicReference<ScreenStream>()
            val result = AtomicReference<Int?>()
            val failure = AtomicReference<Throwable?>()
            val barrier: (ScreenStream) -> Unit = { screen ->
                candidate.set(screen)
                reached.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            if (registration) engine.beforeScreenRegistration = barrier else engine.beforeScreenInstall = barrier
            val setup = Thread {
                try { result.set(engine.onScreen(peer.session, 110, mapOf("streamConnectionID" to 44L))) }
                catch (error: Throwable) { failure.set(error) }
            }.apply { start() }
            try {
                assertTrue(reached.await(3, TimeUnit.SECONDS))
                val closing = if (registration) Thread { peer.session.close() }.apply { start() } else null
                if (registration) {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (!peer.session.isClosed && System.nanoTime() < deadline) Thread.yield()
                    assertTrue(peer.session.isClosed)
                    assertTrue(closing!!.isAlive) // Close cannot finish cleanup ahead of registration.
                } else if (closeSession) peer.session.close() else engine.onTeardown(peer.session, 110)
                release.countDown()
                closing?.join(3000)
                if (closing != null) assertFalse(closing.isAlive)
                setup.join(3000)
                assertFalse(setup.isAlive)
                failure.get()?.let { throw AssertionError("SETUP failed", it) }
                assertNull(result.get())
                assertTrue(streamsOf(engine).isEmpty())
                assertFalse(sink.activity.contains(true))
                val server = ScreenStream::class.java.getDeclaredField("server").apply { isAccessible = true }
                    .get(candidate.get()) as java.net.ServerSocket
                assertTrue(server.isClosed)
                val reader = ScreenStream::class.java.getDeclaredField("thread").apply { isAccessible = true }
                    .get(candidate.get()) as Thread
                reader.join(3000)
                assertFalse(reader.isAlive)
                if (!closeSession) {
                    engine.beforeScreenInstall = null
                    assertNotNull(engine.onScreen(peer.session, 110, mapOf("streamConnectionID" to 45L)))
                    engine.onTeardown(peer.session, 110)
                    assertTrue(streamsOf(engine).isEmpty())
                }
            } finally {
                release.countDown()
                setup.join(3000)
                engine.beforeScreenInstall = null
                engine.beforeScreenRegistration = null
            }
        }
    }

    private fun withSharedSecret(session: AirPlaySession) {
        // testSession completes a real M1–M4 exchange before exercising screen ownership.
        assertTrue(session.isAuthenticated)
        assertTrue(session.sharedSecret != null)
    }

    @Suppress("UNCHECKED_CAST")
    private fun streamsOf(engine: CarPlayMediaEngine): Map<CarPlayMediaEngine.StreamKey, Closeable> =
        CarPlayMediaEngine::class.java.getDeclaredField("streams").apply { isAccessible = true }
            .get(engine) as Map<CarPlayMediaEngine.StreamKey, Closeable>

    private fun listenerOf(screen: ScreenStream): ScreenStream.Listener =
        ScreenStream::class.java.getDeclaredField("listener").apply { isAccessible = true }
            .get(screen) as ScreenStream.Listener

    private fun testSession(endpoints: Boolean = true): AirPlaySession = authenticatedTestSession(
        config = AirPlayConfig(
            deviceName = "test",
            deviceId = "02:00:00:00:00:02",
            btMac = "02:00:00:00:00:01",
            sourceVersion = "1.0",
            main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
        ),
        listener = object : AirPlaySessionListener {},
        media = object : AirPlayMediaHandler {},
    ).also { session ->
        if (!endpoints) {
            // Remove only the endpoint after real authentication; never fake keys/verification.
            AirPlaySession::class.java.getDeclaredField("localAddress").apply { isAccessible = true }
                .set(session, null)
        }
    }
}
