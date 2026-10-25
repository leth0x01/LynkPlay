package com.shilapi.xcertplay.airplay

import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class AirPlaySessionAuthenticationTest {
    @Test fun m2AndFailedM3CannotReachSensitiveHandlersEvenWithHandshakePaths() {
        for (failure in listOf("m2", "signature", "identity", "malformed")) {
            val effects = CopyOnWriteArrayList<String>()
            val media = object : AirPlayMediaHandler {
                override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
                    effects += "audio"; return null
                }
                override fun onBufferedAudioControl(session: AirPlaySession, method: String, body: Map<String, Any?>): Map<String, Any?>? {
                    effects += "buffered"; return null
                }
                override fun onFeedback(session: AirPlaySession): Map<String, Any?>? { effects += "feedback"; return null }
            }
            PairVerifyTestPeer(authenticationTestConfig().copy(mainBufferedAudio = true), media,
                object : AirPlaySessionListener {
                    override fun onSessionActive(session: AirPlaySession) { effects += "record" }
                    override fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) { effects += "command" }
                }).use { f ->
                f.begin()
                when (failure) {
                    "signature" -> f.write(f.m3(false))
                    "identity" -> f.write(f.m3(id = "unknown"))
                    "malformed" -> f.write(request("POST", "/pair-verify", byteArrayOf(6)))
                }
                if (failure != "m2") assertNotNull(Tlv8Codec.decode(f.readPlain().body)[7])
                assertFalse(f.session.isAuthenticated)
                assertNull(f.session.sharedSecret); assertNull(f.session.controllerId)
                val sensitive = listOf("SETUP" to "/info", "RECORD" to "/pair-verify",
                    "SET_PARAMETER" to "/pair-setup", "TEARDOWN" to "/auth-setup",
                    "POST" to "/command", "POST" to "/feedback", "SETRATE" to "*", "GETANCHOR" to "*")
                for ((method, path) in sensitive) {
                    f.write(request(method, path, byteArrayOf(1, 2, 3))) // invalid plist must never be decoded
                    assertEquals("$failure $method", "403", f.readPlain().path)
                }
                assertTrue(effects.isEmpty())
            }
        }
    }

    @Test fun m3PlaintextTailNeverBecomesAnAuthenticatedSetup() {
        for (sameRead in listOf(true, false)) {
            val calls = CopyOnWriteArrayList<String>()
            PairVerifyTestPeer(media = countingMedia(calls)).use { f ->
                f.begin()
                val setup = setup()
                if (sameRead) f.write(f.m3() + setup) else f.write(f.m3())
                f.assertM4()
                if (!sameRead) f.write(setup)
                f.peer.shutdownOutput()
                await { f.session.isClosed }
                assertTrue(calls.isEmpty())
                assertNull(f.session.sharedSecret)
            }
        }
    }

    @Test fun m4IsPlainAndRawEncryptedTailSurvivesBothCoalescingAndFragmentation() {
        for (split in listOf(0, 1, 9)) {
            val calls = CopyOnWriteArrayList<String>()
            PairVerifyTestPeer(media = countingMedia(calls)).use { f ->
                f.begin()
                val encrypted = f.control.encrypt(setup())
                val first = if (split == 0) encrypted.size else split
                f.write(f.m3() + encrypted.copyOfRange(0, first))
                f.assertM4()
                if (first < encrypted.size) f.write(encrypted.copyOfRange(first, encrypted.size))
                assertEquals("200", f.readEncrypted().path)
                await { calls.contains("sent") }
                assertEquals(listOf("setup", "sent"), calls.toList())
                assertTrue(f.session.isAuthenticated)
                val copy = f.session.sharedSecret!!; copy.fill(0)
                assertArrayEquals(f.shared, f.session.sharedSecret)
            }
        }
    }

    @Test fun encryptedControlAndEventUseTheirExistingKeyDirections() {
        PairVerifyTestPeer().use { f ->
            f.authenticate() // saved pairing, with no pair-setup or MFi prerequisite
            f.write(f.control.encrypt(request("SETUP", "*", BplistCodec.encode(emptyMap<String, Any?>()))))
            val ports = BplistCodec.decode(f.readEncrypted().body) as Map<*, *>
            Socket("::1", (ports["eventPort"] as Number).toInt()).use { event ->
                event.soTimeout = 3000
                val events = ControlCipher(f.key("Events-Salt", "Events-Write-Encryption-Key"),
                    f.key("Events-Salt", "Events-Read-Encryption-Key"))
                await { f.session.sendCommand(mapOf("type" to "forceKeyFrame")) }
                val command = f.readEncrypted(event, events)
                assertEquals("forceKeyFrame", (BplistCodec.decode(command.body) as Map<*, *>)["type"])
                event.getOutputStream().apply { write(events.encrypt(request("POST", "/feedback"))); flush() }
                assertEquals("200", f.readEncrypted(event, events).path)
            }
        }
    }

    @Test fun reverifyClosesAnAuthenticatedConnectionAndRevokesItsIdentity() {
        PairVerifyTestPeer().use { f ->
            f.authenticate()
            f.write(f.control.encrypt(request("POST", "/pair-verify", Tlv8Codec.encode(listOf(Tlv8Item(6, byteArrayOf(1)))))))
            await { f.session.isClosed }
            assertFalse(f.session.isAuthenticated)
            assertNull(f.session.controllerId); assertNull(f.session.sharedSecret)
        }
    }

    @Test fun closeDuringM4FlushCannotPublishAuthenticationAfterClose() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        PairVerifyTestPeer(listener = object : AirPlaySessionListener {
            override fun onDebugLog(message: String) {
                if (message == "airplay control M4 flushed") {
                    entered.countDown(); check(release.await(3, TimeUnit.SECONDS))
                }
            }
        }).use { f ->
            f.begin(); f.write(f.m3()); f.assertM4()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            f.session.close(); release.countDown()
            await { f.session.isClosed }
            assertFalse(f.session.isAuthenticated); assertNull(f.session.sharedSecret)
        }
    }

    @Test fun failedVerificationCannotOpenMediaOrScheduleMicrophoneThroughDirectEngineEntrypoints() {
        val effects = CopyOnWriteArrayList<String>()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onAudioStopped(id: AudioStreamId) { effects += "stop" }
            override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) { effects += "mic" }
            override fun onScreenStreamActive(type: Int, active: Boolean) { effects += "screen" }
        }, microphoneEnabled = true)
        PairVerifyTestPeer(authenticationTestConfig().copy(videoInCar = true)).use { f ->
            f.begin(); f.write(f.m3(false)); f.readPlain()
            assertNull(engine.onAudio(f.session, 100, mapOf("audioType" to "speechRecognition", "dataPort" to 1234,
                "audioFormat" to 0x8000L, "streamConnectionID" to 1L, "input" to true)))
            assertNull(engine.onScreen(f.session, 110, mapOf("streamConnectionID" to 1L)))
            assertNull(engine.onBufferedAudio(f.session, mapOf("shk" to ByteArray(32), "audioFormat" to 0x800000)))
            assertNull(engine.onDataStream(f.session, mapOf("clientTypeUUID" to VideoInCar.REMOTE_CONTROL_UUIDS.first(), "controlType" to 1)))
            val scheduler = engine.javaClass.getDeclaredField("microphoneScheduler\$delegate").apply { isAccessible = true }.get(engine) as Lazy<*>
            assertFalse("No recording timer may be created", scheduler.isInitialized())
            assertTrue(effects.isEmpty())
        }
    }

    @Test fun authenticatedSpeechRecognitionStillStartsMicrophoneWithoutDownlink() {
        val started = CountDownLatch(1)
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) { started.countDown() }
        }, microphoneEnabled = true)
        PairVerifyTestPeer(media = engine).use { f ->
            f.authenticate()
            assertNotNull(engine.onAudio(f.session, 100, mapOf("audioType" to "speechRecognition",
                "dataPort" to 1234, "audioFormat" to 0x8000L, "streamConnectionID" to 1L, "input" to true)))
            assertTrue("Authenticated recording must retain silent-start support", started.await(3, TimeUnit.SECONDS))
            engine.onTeardown(f.session, 100)
        }
    }

    @Test fun failedHandshakeCanRetryOnTheSameConnectionWithoutFreshPairSetup() {
        PairVerifyTestPeer().use { f ->
            f.begin(); f.write(f.m3(false)); f.readPlain()
            assertFalse(f.session.isAuthenticated)
            f.authenticate()
            f.write(f.control.encrypt(request("RECORD", "*")))
            assertEquals("200", f.readEncrypted().path)
        }
    }

    private fun setup() = request("SETUP", "*", BplistCodec.encode(mapOf("streams" to listOf(mapOf("type" to 100)))))
    private fun countingMedia(calls: MutableList<String>) = object : AirPlayMediaHandler {
        override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?> {
            calls += "setup"; return mapOf("type" to type, "dataPort" to 1234)
        }
        override fun onSetupResponseSent(session: AirPlaySession) { calls += "sent" }
    }
}
