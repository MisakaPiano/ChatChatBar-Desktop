package com.example.chatbar.desktop

import com.example.chatbar.data.local.entity.AppSettings
import com.example.chatbar.domain.voice.FishAudioTtsModels
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*

class DesktopFishModelAlignmentTest {
    @Test fun `actual chat facade sends current free header and normal latency`() = runBlocking {
        DesktopChatVoiceRuntimeTest.Fixture().use { f ->
            f.seed(); f.enqueue()
            f.done(f.runtime.generate(f.message, "alice"))
            val request = assertNotNull(withContext(Dispatchers.IO) { f.server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) })
            assertEquals("s3-pro-free", request.getHeader("model"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("normal", body.getValue("latency").jsonPrimitive.content)
            assertEquals("reference", body.getValue("reference_id").jsonPrimitive.content)
            assertEquals(1, f.repo.listForSession(f.session.id).size)
        }
    }

    @Test fun `current free transport works after the old fixed expiry and never changes tier`() = runBlocking {
        DesktopChatVoiceRuntimeTest.Fixture().use { f ->
            f.seed(); f.enqueue()
            val transport = DesktopFishVoiceTransport(f.credentials, f.audio, okhttp3.OkHttpClient(),
                f.server.url("/").toString(), today = { LocalDate.of(2026, 12, 8) })
            try {
                transport.synthesize("s3-pro-free", "reference", "synthetic", f.session.id, "current-free")
                val request = assertNotNull(withContext(Dispatchers.IO) {
                    f.server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
                })
                assertEquals("s3-pro-free", request.getHeader("model"))
                assertEquals("normal", Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                    .getValue("latency").jsonPrimitive.content)
            } finally { transport.closeAndDrain() }
        }
    }

    @Test fun `actual chat facade preserves explicitly selected paid tier without model fallback`() = runBlocking {
        for (model in listOf("s3-pro", "drama-3", "s2.1-pro", "s2-pro")) {
            DesktopChatVoiceRuntimeTest.Fixture().use { f ->
                f.seed(); f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = model) }; f.enqueue()
                f.done(f.runtime.generate(f.message, "alice"))
                assertEquals(model, assertNotNull(withContext(Dispatchers.IO) { f.server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) }).getHeader("model"))
                assertEquals(model, f.repo.listForSession(f.session.id).single().fishModelId)
                assertEquals(model, f.settings.getAppSettings().fishAudioTtsModelId)
                assertEquals(1, f.server.requestCount)
            }
        }
    }

    @Test fun `legacy unpriced and unknown saved configuration remains unchanged and sends no chat request`() = runBlocking {
        for (model in listOf("s2.1-pro-free", "unknown", "", "s3-pro-free ")) {
            DesktopChatVoiceRuntimeTest.Fixture().use { f ->
                f.seed(); f.settings.updateAppSettings { it.copy(fishAudioTtsModelId = model) }
                f.done(f.runtime.generate(f.message, "alice"))
                assertEquals(0, f.server.requestCount)
                assertEquals(model, f.settings.getAppSettings().fishAudioTtsModelId)
                assertTrue(f.repo.listForSession(f.session.id).isEmpty())
            }
        }
    }

    @Test fun `missing credentials never sends chat request or selects provider default`() = runBlocking {
        DesktopChatVoiceRuntimeTest.Fixture().use { f ->
            f.seed(); f.credentials.clear()
            f.done(f.runtime.generate(f.message, "alice"))
            assertEquals(0, f.server.requestCount)
            assertEquals("s3-pro-free", f.settings.getAppSettings().fishAudioTtsModelId)
        }
    }

    @Test fun `S1 selection retains ID until declared retirement and refuses server paid fallback afterward`() {
        assertEquals("s1", DesktopFishModelPolicy.synthesis("s1", LocalDate.of(2026, 12, 8)))
        assertFails { DesktopFishModelPolicy.synthesis("s1", LocalDate.of(2027, 1, 1)) }
        assertEquals("s3-pro-free", DesktopFishModelPolicy.synthesis("s3-pro-free", LocalDate.of(2027, 1, 1)))
        assertEquals("s3-pro-free", AppSettings().fishAudioTtsModelId)
        assertEquals(FishAudioTtsModels.S3_PRO_FREE, DesktopSettingsDraft().fishAudioTtsModelId)
    }
}
