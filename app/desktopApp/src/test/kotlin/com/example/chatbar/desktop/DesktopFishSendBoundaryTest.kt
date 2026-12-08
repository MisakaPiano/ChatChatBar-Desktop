package com.example.chatbar.desktop

import com.example.chatbar.desktop.security.InMemoryDesktopSecretStore
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import okio.Buffer
import kotlin.test.*

class DesktopFishSendBoundaryTest {
    private class Fixture(client: OkHttpClient = OkHttpClient()) : AutoCloseable {
        val day = AtomicReference(LocalDate.of(2026, 12, 31))
        val root = Files.createTempDirectory("fish-send-boundary-")
        val server = MockWebServer().also { it.start() }
        val credentials = DesktopFishAudioCredentials(InMemoryDesktopSecretStore()).also { it.save("synthetic") }
        val transport = DesktopFishVoiceTransport(credentials, DesktopVoiceAudioStore(root), client,
            server.url("/").toString().trimEnd('/'), today = { day.get() })
        fun audio() = MockResponse().setHeader("Content-Type", "audio/mpeg")
            .setBody(Buffer().write(fishPreviewMp3()))
        override fun close() {
            runBlocking { transport.closeAndDrain() }
            server.shutdown(); root.toFile().deleteRecursively()
        }
    }

    @Test fun `queued first S1 send rechecks retirement before HTTP`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            entered.complete(Unit)
            runBlocking { release.await() }
            chain.proceed(chain.request())
        }.build()
        Fixture(client).use { f ->
            f.server.enqueue(f.audio())
            try {
                val pending = async(Dispatchers.Default) {
                    runCatching { f.transport.synthesize("s1", "reference", "hello", "session", "voice") }
                }
                withTimeout(5_000) { entered.await() }
                assertEquals(0, f.server.requestCount)
                f.day.set(LocalDate.of(2027, 1, 1)); release.complete(Unit)
                val error = withTimeout(5_000) { pending.await() }.exceptionOrNull()
                assertNotNull(error)
                assertTrue(error.message.orEmpty().contains("S1"))
                assertEquals(0, f.server.requestCount)
            } finally { release.complete(Unit) }
        }
    }

    @Test fun `S1 rejected before retirement is not sent again after backoff crosses cutoff`() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
            f.server.enqueue(f.audio())
            val error = assertFails {
                f.transport.synthesize("s1", "reference", "hello", "session", "voice", onRetry = { attempt, _ ->
                    assertEquals(1, attempt)
                    f.day.set(LocalDate.of(2027, 1, 1))
                })
            }
            assertTrue(error.message.orEmpty().contains("S1"))
            assertEquals(1, f.server.requestCount)
            assertEquals("s1", assertNotNull(f.server.takeRequest(1, TimeUnit.SECONDS)).getHeader("model"))
            assertNull(f.server.takeRequest(100, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun `S1 same day rejection retries exact tier and payload normally`() = runBlocking {
        Fixture().use { f ->
            f.server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0"))
            f.server.enqueue(f.audio())
            assertTrue(f.transport.synthesize("s1", "reference", "hello", "session", "voice").byteLength > 0)
            assertEquals(2, f.server.requestCount)
            val first = assertNotNull(f.server.takeRequest(1, TimeUnit.SECONDS))
            val second = assertNotNull(f.server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("s1", first.getHeader("model")); assertEquals("s1", second.getHeader("model"))
            assertEquals(first.body.readUtf8(), second.body.readUtf8())
        }
    }

    @Test fun `actual chat free generation retries across S1 cutoff without changing tier`() = runBlocking {
        val day = AtomicReference(LocalDate.of(2026, 12, 31))
        DesktopChatVoiceRuntimeTest.Fixture(today = { day.get() }).use { f ->
            f.seed()
            val requests = AtomicInteger()
            f.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (requests.incrementAndGet() == 1) {
                        day.set(LocalDate.of(2027, 1, 1))
                        MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                    } else MockResponse().setHeader("Content-Type", "audio/mpeg")
                        .setBody(Buffer().write(fishPreviewMp3()))
            }
            f.done(f.runtime.generate(f.message, "alice"))
            assertEquals(1, f.repo.listForSession(f.session.id).size)
            assertEquals(2, f.server.requestCount)
            val first = assertNotNull(f.server.takeRequest(1, TimeUnit.SECONDS))
            val second = assertNotNull(f.server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("s3-pro-free", first.getHeader("model"))
            assertEquals("s3-pro-free", second.getHeader("model"))
            assertEquals(first.body.readUtf8(), second.body.readUtf8())
            assertEquals("s3-pro-free", f.settings.getAppSettings().fishAudioTtsModelId)
        }
    }
}
