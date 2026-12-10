package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.ChatMessage
import com.example.chatbar.data.local.entity.ChatSession
import com.example.chatbar.data.local.entity.MessageRole
import com.example.chatbar.domain.lanSync.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.coroutines.runBlocking
import kotlin.test.*

/** Actual Desktop admission/apply/display/request/export owners, not an Android decoder or device proof. */
class DesktopLanSyncAvifTest {
    // libavif white_1x1 at ab708ca; full provenance/license in tools/lan-sync/fixtures/AVIF_FIXTURE_NOTICE.txt.
    private val avif = Base64.getDecoder().decode("AAAAIGZ0eXBhdmlmAAAAAGF2aWZtaWYxbWlhZk1BMUEAAADybWV0YQAAAAAAAAAoaGRscgAAAAAAAAAAcGljdAAAAAAAAAAAAAAAAGxpYmF2aWYAAAAADnBpdG0AAAAAAAEAAAAeaWxvYwAAAABEAAABAAEAAAABAAABGgAAABcAAAAoaWluZgAAAAAAAQAAABppbmZlAgAAAAABAABhdjAxQ29sb3IAAAAAamlwcnAAAABLaXBjbwAAABRpc3BlAAAAAAAAAAEAAAABAAAAEHBpeGkAAAAAAwgICAAAAAxhdjFDgSAAAAAAABNjb2xybmNseAABAA0ABoAAAAAXaXBtYQAAAAAAAAABAAEEAQKDBAAAAB9tZGF0EgAKBzgABhAQ0GkyCh/wP///xAAAr3A=")

    @Test fun ordinaryAvifKeepsMessageAndOriginalThroughDesktopApply(): Unit = runBlocking {
        roundTrip("original.avif", avif, "avif", 1, 1)
    }

    @Test fun legacyJpgNamedAvifKeepsMessageAndOriginalThroughDesktopApply(): Unit = runBlocking {
        roundTrip("legacy.jpg", avif, "avif", 1, 1)
    }

    @Test fun ordinaryPngKeepsMessageAndOriginalThroughSameDesktopApply(): Unit = runBlocking {
        val raster = BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB)
        val bytes = try { ByteArrayOutputStream().use { check(ImageIO.write(raster, "png", it)); it.toByteArray() } }
            finally { raster.flush() }
        roundTrip("control.png", bytes, "png", 3, 2)
    }

    @Test fun unrecognizedAndMissingImageInputsRemainRefused() {
        val root = Files.createTempDirectory("synthetic-avif-negative-").toRealPath()
        try {
            val record = LanSyncRecord("chat_messages", "m", Json { encodeDefaults = true; ignoreUnknownKeys = false }.encodeToJsonElement(ChatMessage.serializer(),
                ChatMessage("m", "s", MessageRole.USER, "Synthetic", createdAt = 1, updatedAt = 1)).let {
                it as kotlinx.serialization.json.JsonObject })
            for (bytes in listOf("not an image".toByteArray(), avif.copyOf(16))) {
                val file = Files.write(root.resolve("invalid.avif"), bytes)
                assertFailsWith<IllegalArgumentException> { validateDesktopLanSyncResource("images", file, record) }
                assertContentEquals(bytes, Files.readAllBytes(file))
            }
            assertFailsWith<NoSuchFileException> { validateDesktopLanSyncResource("images", root.resolve("missing.avif"), record) }
        } finally { check(root.toFile().deleteRecursively()) }
    }

    private suspend fun roundTrip(name: String, bytes: ByteArray, extension: String, width: Int, height: Int) {
        val root = Files.createTempDirectory("synthetic-desktop-avif-").toRealPath()
        try {
            val source = Files.createDirectory(root.resolve("source"))
            val target = Files.createDirectory(root.resolve("target"))
            val image = Files.createDirectories(source.resolve("images")).resolve(name)
            Files.write(image, bytes)
            val expectedHash = LanSyncResourceStore.hashFile(image, bytes.size.toLong())
            val storage = JsonFileStorage(source)
            storage.saveEntity("chat_sessions", "s", ChatSession("s", "card", "Synthetic normal photo",
                createdAt = 1, updatedAt = 1), ChatSession.serializer())
            val message = ChatMessage("m", "s", MessageRole.USER, "Exact text beside the original photo",
                images = listOf("images/$name"), createdAt = 2, updatedAt = 2)
            storage.saveEntity("chat_messages", "s_m", message, ChatMessage.serializer())
            val sender = LanSyncWorkspace(source, root.resolve("source-state"), { source.resolve(it) },
                resourceReference = { _, path -> desktopLanSyncResourceReference(source, path) })
            val receiver = LanSyncWorkspace(target, root.resolve("target-state"), DesktopCharacterResourceStore(target)::resolveOwnedReference,
                resourceReference = { _, path -> desktopLanSyncResourceReference(target, path) }, validateResource = ::validateDesktopLanSyncResource)
            // Sender bytes are a documented format vector. This does not simulate or claim Android acceptance.
            sender.capture("synthetic-sender").use { capture ->
                receiver.apply(LanSyncPlan(UUID.randomUUID().toString(), capture.snapshot, emptyMap()), emptyMap(), "desktop", capture.blobs)
                val imported = requireNotNull(JsonFileStorage(target).loadEntity("chat_messages", "s_m", ChatMessage.serializer()))
                assertEquals(message.content, imported.content)
                val resources = DesktopCharacterResourceStore(target)
                val ref = imported.images.single()
                val retained = resources.resolveOwnedReference(ref)
                assertEquals(expectedHash, LanSyncResourceStore.hashFile(retained, bytes.size.toLong()))
                val displayBytes = resources.readDisplayImageBytes(ref)
                org.jetbrains.skia.Image.makeFromEncoded(displayBytes).use { display ->
                    assertEquals(width, display.width); assertEquals(height, display.height)
                    requireNotNull(display.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG, 100)).close()
                }
                val request = resources.readChatRequestImage(ref, 128)
                try { assertEquals(width, request.width); assertEquals(height, request.height) } finally { request.flush() }
                val original = resources.openMessageImageFile(ref)
                assertEquals(extension, original.originalType.defaultExtension)
                val exported = root.resolve("exported.$extension")
                original.saveOriginal(exported)
                assertContentEquals(bytes, Files.readAllBytes(exported))
                receiver.capture("desktop").use { assertEquals(capture.snapshot.hashes(), it.snapshot.hashes()) }
                assertContentEquals(bytes, Files.readAllBytes(image))
                assertEquals(expectedHash, LanSyncResourceStore.hashFile(retained, bytes.size.toLong()))
            }
        } finally { check(root.toFile().deleteRecursively()) }
    }
}
