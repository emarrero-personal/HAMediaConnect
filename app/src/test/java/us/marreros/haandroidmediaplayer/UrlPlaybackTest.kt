package us.marreros.haandroidmediaplayer

import android.content.Intent
import android.content.Context
import android.content.BroadcastReceiver
import android.app.NotificationManager
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.Executors

/** URL delivery through the real Media3 OkHttp source against a deterministic local HTTP fixture. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UrlPlaybackTest {
    private val controller = Robolectric.buildService(PlaybackService::class.java)
    private lateinit var service: PlaybackService
    private val server = ServerSocket(0)
    private val executor = Executors.newCachedThreadPool()
    @Volatile private var status = 200
    @Volatile private var corruptPath: String? = null
    private val requests = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun wav(millis: Int): ByteArray {
        val samples = 8000 * millis / 1000
        return ByteBuffer.allocate(44 + samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + samples * 2); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples * 2)
            repeat(samples) { putShort((Math.sin(it * 0.3) * 6000).toInt().toShort()) }
        }.array()
    }

    @Before fun setUp() {
        DeliveryTracker.reset()
        service = controller.create().get()
        val body = wav(300)
        executor.execute {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: Exception) { break }
                executor.execute {
                    socket.use {
                        val reader = it.getInputStream().bufferedReader()
                        val line = reader.readLine() ?: return@use
                        requests += line
                        while (reader.readLine()?.isNotEmpty() == true) {}
                        val code = status
                        val corrupt = corruptPath?.let { path -> line.startsWith("GET $path ") } == true
                        val payload = when {
                            code != 200 -> "secret".toByteArray()
                            corrupt -> ByteArray(4096) { 0x5a }
                            else -> body
                        }
                        val type = if (code == 200) "audio/wav" else "text/plain"
                        it.getOutputStream().write(listOf(
                            "HTTP/1.1 $code Fixture", "Content-Type: $type",
                            "Content-Length: ${payload.size}", "Connection: close", "", ""
                        ).joinToString("\r\n").toByteArray() + payload)
                    }
                }
            }
        }
    }
    @After fun tearDown() {
        server.close(); executor.shutdownNow(); controller.destroy()
    }

    private fun player() = PlaybackService::class.java.getDeclaredField("player").apply { isAccessible = true }.get(service) as ExoPlayer
    private fun play(url: String, key: String, announce: Boolean = true, alert: String? = null, file: File? = null) {
        DeliveryTracker.begin(key, key, DeliveryMethod.URL, announce)
        service.onStartCommand(InternalPlayback.authorize(Intent().setAction(PlaybackService.CMD_PLAY_MEDIA)
            .putExtra(PlaybackService.EXTRA_URL, url).putExtra(PlaybackService.EXTRA_ANNOUNCE, announce)
            .putExtra(PlaybackService.EXTRA_PRE_MESSAGE_URL, alert)
            .putExtra(PlaybackService.EXTRA_FILE, file?.absolutePath)
            .putExtra(PlaybackService.EXTRA_DELIVERY_KEY, key)), 0, 1)
    }
    private fun awaitTerminal(limitMs: Long = 20_000): DeliveryStatus {
        val deadline = System.currentTimeMillis() + limitMs
        while (DeliveryTracker.latest?.phase?.terminal != true && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)); Thread.sleep(5)
        }
        return DeliveryTracker.latest!!.also { assertTrue("not terminal: $it", it.phase.terminal) }
    }
    private val local get() = "http://127.0.0.1:${server.localPort}"

    @Test fun localHttpTtsIsRetrievedDecodedAndCompleted() {
        val phases = mutableListOf<DeliveryPhase>()
        val observer: (DeliveryStatus) -> Unit = { phases += it.phase }
        DeliveryTracker.observe(observer)
        try {
            play("$local/api/tts_proxy/fixture-token.wav", "A".repeat(16))
            assertEquals(DeliveryPhase.COMPLETED, awaitTerminal().phase)
            assertEquals(DeliveryPhase.RETRIEVING, phases[1])
            assertTrue(phases.toString(), phases.indexOf(DeliveryPhase.PLAYING) in 2 until phases.indexOf(DeliveryPhase.COMPLETED))
            assertTrue(requests.single().startsWith("GET /api/tts_proxy/fixture-token.wav"))
        } finally { DeliveryTracker.unobserve(observer) }
    }

    @Test fun alertThenUrlSpeechCompletesOnlyAfterBothItems() {
        val transitions = mutableListOf<String>()
        player().addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                mediaItem?.localConfiguration?.uri?.path?.let(transitions::add)
            }
        })
        play("$local/speech.wav", "P".repeat(16), alert = "$local/chime.wav")
        assertEquals(2, player().mediaItemCount)
        assertEquals("$local/chime.wav", player().currentMediaItem!!.localConfiguration!!.uri.toString())
        assertEquals(DeliveryPhase.COMPLETED, awaitTerminal().phase)
        assertEquals(listOf("/chime.wav", "/speech.wav"), transitions)
        assertEquals(2, requests.size)
        assertTrue(requests[0].startsWith("GET /chime.wav"))
        assertTrue(requests[1].startsWith("GET /speech.wav"))
    }

    @Test fun alertAndTransferredSpeechRestorePausedMusicOnceAndDeleteSpeech() {
        play("$local/music.wav", "M".repeat(16), announce = false)
        player().pause()
        player().seekTo(125L)
        val file = File(TransferFiles.dir(service.cacheDir).apply { mkdirs() }, "T".repeat(22) + ".audio")
            .apply { writeBytes(wav(300)) }
        val transitions = mutableListOf<String>()
        player().addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                mediaItem?.localConfiguration?.uri?.path?.let(transitions::add)
            }
        })
        play("", "S".repeat(16), alert = "$local/chime.wav", file = file)
        assertTrue(file.exists())
        assertEquals(2, player().mediaItemCount)
        assertEquals(DeliveryPhase.COMPLETED, awaitTerminal().phase)
        assertEquals(listOf("/chime.wav", file.absolutePath, "/music.wav"), transitions)
        assertEquals(1, player().mediaItemCount)
        assertEquals(125L, player().currentPosition)
        assertFalse(player().playWhenReady)
        assertFalse(file.exists())
    }

    @Test fun failedAlertAbortsSpeechAndRestoresMusic() {
        play("$local/music.wav", "M".repeat(16), announce = false)
        player().pause()
        player().seekTo(100L)
        status = 404
        play("$local/speech.wav", "F".repeat(16), alert = "$local/missing.wav")
        assertEquals(DeliveryReason.MISSING, awaitTerminal().reason)
        assertEquals(1, player().mediaItemCount)
        assertEquals("$local/music.wav", player().currentMediaItem!!.localConfiguration!!.uri.toString())
        assertFalse(player().playWhenReady)
        assertEquals(100L, player().currentPosition)
    }

    @Test fun failedSpeechAfterSuccessfulAlertIsNotReportedCompleted() {
        corruptPath = "/corrupt-speech.wav"
        play("$local/corrupt-speech.wav", "F".repeat(16), alert = "$local/chime.wav")
        val result = awaitTerminal()
        assertEquals(DeliveryPhase.FAILED, result.phase)
        assertEquals(DeliveryReason.DECODE, result.reason)
        assertTrue(requests.first().startsWith("GET /chime.wav"))
        assertTrue(requests.any { it.startsWith("GET /corrupt-speech.wav") })
    }

    @Test fun muteAndDndApplyDuringEitherItemAndRestoreMusic() {
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        val receiver = PlaybackService::class.java.getDeclaredField("dndReceiver")
            .apply { isAccessible = true }.get(service) as BroadcastReceiver
        for (index in 0..1) {
            play("$local/music.wav", "M$index".padEnd(16, 'x'), announce = false)
            player().pause()
            player().seekTo(120L)
            play("$local/speech.wav", "D$index".padEnd(16, 'x'), alert = "$local/chime.wav")
            player().pause()
            player().seekTo(index, 0L)
            service.onStartCommand(InternalPlayback.authorize(Intent().setAction(PlaybackService.CMD_MUTE)
                .putExtra(PlaybackService.EXTRA_MUTED, true)), 0, 1)
            assertEquals(0f, player().volume, 0f)
            manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
            try {
                receiver.onReceive(service, Intent(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED))
                assertEquals(DeliveryPhase.SUPPRESSED, DeliveryTracker.latest!!.phase)
                assertEquals(DeliveryReason.DND, DeliveryTracker.latest!!.reason)
                assertEquals(1, player().mediaItemCount)
                assertEquals("$local/music.wav", player().currentMediaItem!!.localConfiguration!!.uri.toString())
                assertEquals(120L, player().currentPosition)
                assertFalse(player().playWhenReady)
                assertEquals(0f, player().volume, 0f)
            } finally { manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) }
        }
    }

    @Test fun dndSuppressesEntireSequenceAndInvalidAlertNeverReplacesMusic() {
        play("$local/music.wav", "M".repeat(16), announce = false)
        player().pause()
        play("$local/speech.wav", "I".repeat(16), alert = "file:///tmp/chime.wav")
        assertEquals(DeliveryPhase.FAILED, DeliveryTracker.latest!!.phase)
        assertEquals("$local/music.wav", player().currentMediaItem!!.localConfiguration!!.uri.toString())
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(manager).setNotificationPolicyAccessGranted(true)
        manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
        try {
            play("$local/speech.wav", "D".repeat(16), alert = "$local/chime.wav")
            assertEquals(DeliveryPhase.SUPPRESSED, DeliveryTracker.latest!!.phase)
            assertEquals(DeliveryReason.DND, DeliveryTracker.latest!!.reason)
            assertEquals(1, player().mediaItemCount)
            assertEquals("$local/music.wav", player().currentMediaItem!!.localConfiguration!!.uri.toString())
        } finally { manager.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) }
    }

    @Test fun httpFailuresAreClassifiedWithoutLeakingResponses() {
        for ((code, reason) in listOf(401 to DeliveryReason.ACCESS_DENIED, 403 to DeliveryReason.ACCESS_DENIED,
            404 to DeliveryReason.MISSING, 410 to DeliveryReason.MISSING, 500 to DeliveryReason.SERVER_ERROR,
            503 to DeliveryReason.SERVER_ERROR)) {
            status = code
            play("$local/api/tts_proxy/opaque-name.mp3?token=secret", "H$code".padEnd(16, 'x'))
            val result = awaitTerminal()
            assertEquals("HTTP $code", DeliveryPhase.FAILED, result.phase)
            assertEquals("HTTP $code", reason, result.reason)
            val card = PlaybackDiagnostic.summary(PlayerStateBus.latest!!, delivery = result)
            assertFalse(card, card.contains("secret") || card.contains("127.0.0.1") || card.contains("opaque-name"))
        }
        // A failure is not sticky: the next request plays normally.
        status = 200
        play("$local/api/tts_proxy/fresh.wav", "N".repeat(16))
        assertEquals(DeliveryPhase.COMPLETED, awaitTerminal().phase)
    }

    @Test fun dnsAndTlsFailuresAreDistinguished() {
        play("https://hamediaconnect-fixture.invalid/api/tts_proxy/a.mp3", "D".repeat(16))
        assertEquals(DeliveryReason.DNS, awaitTerminal().reason)
        // A plaintext reply to a TLS ClientHello: the handshake itself fails.
        ServerSocket(0).use { plain ->
            // Answer every attempt: OkHttp retries a failed handshake on a fresh connection.
            executor.execute {
                while (!plain.isClosed) try {
                    plain.accept().use { it.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray()) }
                } catch (_: Exception) { break }
            }
            play("https://127.0.0.1:${plain.localPort}/api/tts_proxy/a.mp3", "T".repeat(16))
            assertEquals(DeliveryReason.TLS, awaitTerminal().reason)
        }
    }
}
