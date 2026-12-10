package com.example.chatbar.desktop

import com.example.chatbar.data.local.JsonFileStorage
import com.example.chatbar.data.local.entity.ChatMessage
import com.example.chatbar.data.local.entity.ChatSession
import com.example.chatbar.data.local.entity.MessageRole
import com.example.chatbar.domain.lanSync.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlinx.coroutines.runBlocking
import kotlin.test.*

/** First batch: real receiver validation only, not display/request/export or native restart. */
class DesktopAvifReceptionWorkerTest {
    private val still = Base64.getDecoder().decode("AAAAIGZ0eXBhdmlmAAAAAGF2aWZtaWYxbWlhZk1BMUEAAADybWV0YQAAAAAAAAAoaGRscgAAAAAAAAAAcGljdAAAAAAAAAAAAAAAAGxpYmF2aWYAAAAADnBpdG0AAAAAAAEAAAAeaWxvYwAAAABEAAABAAEAAAABAAABGgAAABcAAAAoaWluZgAAAAAAAQAAABppbmZlAgAAAAABAABhdjAxQ29sb3IAAAAAamlwcnAAAABLaXBjbwAAABRpc3BlAAAAAAAAAAEAAAABAAAAEHBpeGkAAAAAAwgICAAAAAxhdjFDgSAAAAAAABNjb2xybmNseAABAA0ABoAAAAAXaXBtYQAAAAAAAAABAAEEAQKDBAAAAB9tZGF0EgAKBzgABhAQ0GkyCh/wP///xAAAr3A=")
    private val sequence = Base64.getDecoder().decode("AAAALGZ0eXBhdmlzAAAAAGF2aWZhdmlzbXNmMWlzbzhtaWYxbWlhZk1BMUEAAADrbWV0YQAAAAAAAAAhaGRscgAAAAAAAAAAcGljdAAAAAAAAAAAAAAAAAAAAAAOcGl0bQAAAAAAAQAAAB5pbG9jAAAAAEQAAAEAAQAAAAEAAAPlAAAAGwAAAChpaW5mAAAAAAABAAAAGmluZmUCAAAAAAEAAGF2MDFDb2xvcgAAAABqaXBycAAAAEtpcGNvAAAAFGlzcGUAAAAAAAAAAgAAAAIAAAAQcGl4aQAAAAADCAgIAAAADGF2MUOBIAAAAAAAE2NvbHJuY2x4AAEADQAAAAAAABdpcG1hAAAAAAAAAAEAAQQBAoMEAAACxm1vb3YAAAB4bXZoZAEAAAAAAAAA5z/i0gAAAADnP+LSAAAAAf//////////AAEAAAEAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAEAAAJGdHJhawAAAGh0a2hkAQAAAQAAAADnP+LSAAAAAOc/4tIAAAABAAAAAP//////////AAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAQAAAAAACAAAAAgAAAAAALGVkdHMAAAAkZWxzdAEAAAEAAAABAAAAAAAAAAIAAAAAAAAAAAABAAAAAAGqbWRpYQAAACxtZGhkAQAAAAAAAADnP+LSAAAAAOc/4tIAAAABAAAAAAAAAAJVxAAAAAAAIWhkbHIAAAAAAAAAAHBpY3QAAAAAAAAAAAAAAAAAAAABVW1pbmYAAAAUdm1oZAAAAAEAAAAAAAAAAAAAACRkaW5mAAAAHGRyZWYAAAAAAAAAAQAAAAx1cmwgAAAAAQAAARVzdGJsAAAAlXN0c2QAAAAAAAAAAQAAAIVhdjAxAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAIAAgBIAAAASAAAAAAAAAABCkFPTSBDb2RpbmcAAAAAAAAAAAAAAAAAAAAAAAAAAAAAGP//AAAADGF2MUOBIAAAAAAAE2NvbHJuY2x4AAEADQAAAAAAABBjY3N0AAAAAHwAAAAAAAAYc3R0cwAAAAAAAAABAAAAAgAAAAEAAAAcc3RzYwAAAAAAAAABAAAAAQAAAAIAAAABAAAAHHN0c3oAAAAAAAAAAAAAAAIAAAAbAAAAGQAAABRzdGNvAAAAAAAAAAEAAAPlAAAAFHN0c3MAAAAAAAAAAQAAAAEAAAA8bWRhdBIACgsgAAAABm18kBDQAjIKEACAAAAP+j8hxRIAMhUwA4CA/fh6AAQAAoOVEw1vcXHJMBg=")

    @Test fun ordinaryAndMisnamedAvifPassTheActualWorkspaceReceiver() {
        for (name in listOf("photo.avif", "legacy.jpg")) fixture { root ->
            val source = Files.createDirectory(root.resolve("source")); val target = Files.createDirectory(root.resolve("target"))
            val image = Files.createDirectories(source.resolve("images")).resolve(name); Files.write(image, still)
            seed(source, "new text", "images/$name")
            val sender = workspace(source, root.resolve("source-state"), validated = false)
            val receiver = workspace(target, root.resolve("target-state"), validated = true)
            sender.capture("sender").use { frozen ->
                receiver.apply(LanSyncPlan(UUID.randomUUID().toString(), frozen.snapshot, emptyMap()), emptyMap(), "receiver", frozen.blobs)
                val message = requireNotNull(JsonFileStorage(target).loadEntity("chat_messages", "s_m", ChatMessage.serializer()))
                assertEquals("new text", message.content)
                val retained = DesktopCharacterResourceStore(target).resolveOwnedReference(message.images.single())
                assertContentEquals(still, Files.readAllBytes(retained))
                assertEquals(hash(still), LanSyncResourceStore.hashFile(retained, still.size.toLong()))
                assertContentEquals(still, Files.readAllBytes(image))
            }
        }
    }

    @Test fun normalPngKeepsTheExistingResourceValidationPath() = fixture { root ->
        val source = Files.createDirectory(root.resolve("source")); val target = Files.createDirectory(root.resolve("target"))
        val png = png()
        Files.write(Files.createDirectories(source.resolve("images")).resolve("control.png"), png)
        seed(source, "png text", "images/control.png")
        workspace(source, root.resolve("source-state"), false).capture("sender").use { frozen ->
            workspace(target, root.resolve("target-state"), true).apply(LanSyncPlan(UUID.randomUUID().toString(), frozen.snapshot, emptyMap()), emptyMap(), "receiver", frozen.blobs)
            val message = requireNotNull(JsonFileStorage(target).loadEntity("chat_messages", "s_m", ChatMessage.serializer()))
            assertEquals("png text", message.content)
            assertContentEquals(png, Files.readAllBytes(DesktopCharacterResourceStore(target).resolveOwnedReference(message.images.single())))
        }
    }

    @Test fun invalidAvifLeavesExistingReceiverRecordsAndOriginalBytesIntact() = fixture { root ->
        val source = Files.createDirectory(root.resolve("source")); val target = Files.createDirectory(root.resolve("target"))
        val invalid = still.copyOf(16)
        Files.write(Files.createDirectories(source.resolve("images")).resolve("bad.avif"), invalid)
        val old = Files.write(Files.createDirectories(target.resolve("images")).resolve("old.png"), png())
        seed(source, "incoming text", "images/bad.avif"); seed(target, "retained text", "images/old.png")
        val before = Files.readAllBytes(target.resolve("entities/chat_messages/s_m.json")); val oldBytes = Files.readAllBytes(old)
        val receiver = workspace(target, root.resolve("target-state"), true)
        receiver.capture("receiver").use { current ->
            workspace(source, root.resolve("source-state"), false).capture("sender").use { incoming ->
                assertFailsWith<LanSyncInvalidImage> {
                    receiver.apply(LanSyncPlan(UUID.randomUUID().toString(), incoming.snapshot, emptyMap()), current.snapshot.hashes(), "receiver", incoming.blobs)
                }
            }
        }
        assertContentEquals(before, Files.readAllBytes(target.resolve("entities/chat_messages/s_m.json")))
        assertContentEquals(oldBytes, Files.readAllBytes(old))
        assertContentEquals(invalid, Files.readAllBytes(source.resolve("images/bad.avif")))
    }

    @Test fun pixelFrameAndMetadataBudgetsRefuseWithoutChangingInputs() = fixture { root ->
        val ordinary = Files.write(root.resolve("普通 photo.avif"), still)
        DesktopAvifWorker.validate(ordinary, 1)
        val wide = still.copyOf(); val at = wide.indices.first { it + 4 <= wide.size && String(wide, it, 4, Charsets.US_ASCII) == "ispe" }
        ByteBuffer.wrap(wide, at + 8, 8).putInt(2).putInt(1)
        val declared = Files.write(root.resolve("declared.avif"), wide)
        assertEquals("SYNC_IMAGE_WORKING_BUDGET", assertFailsWith<LanSyncImageFormatUnsupported> { DesktopAvifWorker.validate(declared, 1) }.message)
        val animation = Files.write(root.resolve("two-frame.avif"), sequence)
        assertFailsWith<LanSyncImageFormatUnsupported> { DesktopAvifWorker.validate(animation, 32_000_000) }
        val metadata = root.resolve("metadata.avif")
        Files.newOutputStream(metadata).use { out ->
            out.write(still, 0, 32)
            out.write(ByteBuffer.allocate(8).putInt(4 * 1024 * 1024 + 9).put("meta".toByteArray()).array())
            out.write(ByteArray(4 * 1024 * 1024 + 1))
        }
        val metadataHash = hash(Files.readAllBytes(metadata))
        assertEquals("SYNC_IMAGE_WORKING_BUDGET", assertFailsWith<LanSyncImageFormatUnsupported> { DesktopAvifWorker.validate(metadata, 32_000_000) }.message)
        assertEquals(metadataHash, hash(Files.readAllBytes(metadata)))
        assertContentEquals(still, Files.readAllBytes(ordinary)); assertContentEquals(wide, Files.readAllBytes(declared))
        assertContentEquals(sequence, Files.readAllBytes(animation))
    }

    @Test fun genuineInputIoIsNotPresentedAsInvalidImageContent() = fixture { root ->
        assertEquals("SYNC_IMAGE_CODEC_INPUT_IO", assertFailsWith<LanSyncCodecAccessFailure> { DesktopAvifWorker.validate(root.resolve("missing.avif"), 32_000_000) }.message)
        val input = Files.write(root.resolve("held.avif"), still)
        FileChannel.open(input, WRITE).use {
            val failure = assertFailsWith<IOException> { DesktopAvifWorker.validate(input, 32_000_000) }
            assertEquals("SYNC_IMAGE_CODEC_INPUT_IO", failure.message)
        }
        assertContentEquals(still, Files.readAllBytes(input))
    }

    @Test fun actualWindowsJobRefusesCommitAboveItsPrivateMemoryLimit() = fixture { root ->
        val raw = requireNotNull(javaClass.getResourceAsStream("/native/avif/budget-probe.exe")).use { it.readBytes() }
        val expected = requireNotNull(javaClass.getResourceAsStream("/native/avif/budget-probe.sha256")).use { it.readBytes().toString(Charsets.US_ASCII).trim() }
        assertEquals(expected, hash(raw))
        val exe = Files.write(root.resolve("budget-probe.exe"), raw)
        val answer = DesktopAvifProcess.run(listOf(exe.toString()), 5000)
        assertEquals(0, answer.exit)
        assertEquals("CCB_AVIF_JOB_MEMORY_REFUSAL", answer.stdout.toString(Charsets.US_ASCII).trim())
        val limits = requireNotNull(Regex("CCB_AVIF_JOB_MEMORY requested=([0-9]+) applied=([0-9]+) page=([0-9]+)").matchEntire(answer.stderr.toString(Charsets.US_ASCII).trim()))
        val requested=limits.groupValues[1].toLong(); val applied=limits.groupValues[2].toLong(); val page=limits.groupValues[3].toLong()
        assertEquals(64L*1024*1024+24,requested)
        assertTrue(page>0 && applied>0 && applied<=requested && requested-applied<page && applied%page==0L)
    }

    @Test fun timeoutInterruptionAndOutputBudgetEndTheirOwnChild() = fixture { root ->
        fun command(marker: Path, mode: String = "sleep") = listOf(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(), "-Xmx32m", "-cp",
            requireNotNull(System.getProperty("ccb.readonly.classpath")), SyntheticAvifProcessChild::class.java.name, marker.toString(), mode)
        val timeout = root.resolve("timeout.pid")
        assertEquals("SYNC_IMAGE_WORKING_BUDGET", assertFailsWith<LanSyncImageFormatUnsupported> { DesktopAvifProcess.run(command(timeout), 2000) }.message)
        assertDead(timeout)
        val cancel = root.resolve("cancel.pid"); val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Unit> { DesktopAvifProcess.run(command(cancel), 10_000); Unit }
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!Files.exists(cancel) && System.nanoTime() < until) Thread.sleep(10)
            assertTrue(Files.exists(cancel)); assertTrue(future.cancel(true))
            executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); assertDead(cancel)
        } finally { executor.shutdownNow() }
        val flood = root.resolve("flood.pid")
        assertEquals("SYNC_IMAGE_CODEC_OUTPUT", assertFailsWith<IOException> { DesktopAvifProcess.run(command(flood, "flood"), 3000) }.message)
        assertDead(flood)
    }

    private fun assertDead(marker: Path) {
        assertTrue(Files.exists(marker), "child main must actually have started")
        val pid = Files.readString(marker).trim().toLong()
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
    }
    private suspend fun seed(root: Path, text: String, image: String) {
        val storage = JsonFileStorage(root)
        storage.saveEntity("chat_sessions", "s", ChatSession("s", "card", "Synthetic", createdAt=1, updatedAt=1), ChatSession.serializer())
        storage.saveEntity("chat_messages", "s_m", ChatMessage("m", "s", MessageRole.USER, text, images=listOf(image), createdAt=2, updatedAt=2), ChatMessage.serializer())
    }
    private fun workspace(root: Path, state: Path, validated: Boolean) = LanSyncWorkspace(root, state, DesktopCharacterResourceStore(root)::resolveOwnedReference,
        resourceReference={ _, path -> desktopLanSyncResourceReference(root,path) },
        validateResource={ kind,path,record -> if(validated) validateDesktopLanSyncResource(kind,path,record) })
    private fun png(): ByteArray = BufferedImage(2,2,BufferedImage.TYPE_INT_RGB).let { raster ->
        try { ByteArrayOutputStream().use { check(ImageIO.write(raster,"png",it)); it.toByteArray() } } finally { raster.flush() }
    }
    private fun hash(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun fixture(work: suspend (Path) -> Unit) = runBlocking {
        val root=Files.createTempDirectory("synthetic-avif-worker-").toRealPath()
        try { work(root) } finally {
            check(root.startsWith(Path.of(System.getProperty("java.io.tmpdir")).toRealPath()))
            check(root.toFile().deleteRecursively())
        }
    }
}

object SyntheticAvifProcessChild {
    @JvmStatic fun main(args: Array<String>) {
        Files.writeString(Path.of(args[0]), ProcessHandle.current().pid().toString())
        if(args[1]=="flood") { print("A".repeat(1024)); return }
        println("READY"); System.out.flush(); Thread.sleep(30_000)
    }
}
