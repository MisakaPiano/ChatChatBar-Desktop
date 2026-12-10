package com.example.chatbar.desktop

import com.example.chatbar.domain.lanSync.LanSyncImageFormatUnsupported
import com.example.chatbar.domain.lanSync.LanSyncInvalidImage
import com.example.chatbar.domain.lanSync.LanSyncCodecAccessFailure
import com.example.chatbar.domain.lanSync.LanSyncImageValidationCancellation
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Validation only. The original bytes, display, request and export owners stay unchanged. */
internal object DesktopAvifWorker {
    private val admission = Semaphore(1)
    private const val PREFIX = "/native/avif/windows-x64/"

    fun recognizes(path: Path): Boolean = localInput {
        LanSyncImageValidationCancellation.checkActive()
        val bytes = FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
            val buffer = ByteBuffer.allocate(minOf(channel.size(), 1040L).toInt())
            while (buffer.hasRemaining()) {
                val count = channel.read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("SYNC_IMAGE_CODEC_INPUT_IO")
                checkInterrupted()
            }
            buffer.array().copyOf(buffer.position())
        }
        if (bytes.size < 12 || String(bytes, 4, 4, Charsets.US_ASCII) != "ftyp") return@localInput false
        val declared = ByteBuffer.wrap(bytes).int.toLong() and 0xffffffffL
        val start = if (declared == 1L) 16 else 8
        if (bytes.size < start + 4) return@localInput false
        val end = when {
            declared == 0L -> bytes.size
            declared == 1L && bytes.size >= 16 -> ByteBuffer.wrap(bytes, 8, 8).long.let {
                if (it < 0) bytes.size else minOf(it, bytes.size.toLong()).toInt()
            }
            else -> minOf(declared, bytes.size.toLong()).toInt()
        }
        (start until end - 3 step 4).any { offset ->
            offset != start + 4 && String(bytes, offset, 4, Charsets.US_ASCII) in setOf("avif", "avis")
        }
    }

    fun validate(path: Path, maximumPixels: Long) {
        require(maximumPixels in 1..32_000_000L)
        LanSyncImageValidationCancellation.checkActive()
        val absolute = path.toAbsolutePath().normalize()
        val before = localInput {
            if (absolute.parent.toRealPath() != absolute.parent) throw IOException("SYNC_UNSAFE_PATH")
            Files.readAttributes(absolute, BasicFileAttributes::class.java, NOFOLLOW_LINKS).also {
                if (!it.isRegularFile || it.isSymbolicLink || it.isOther) throw IOException("SYNC_UNSAFE_PATH")
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        var entered = false
        try {
            while (!admission.tryAcquire(25, TimeUnit.MILLISECONDS)) {
                LanSyncImageValidationCancellation.checkActive()
                if (System.nanoTime() >= deadline) throw workBudget()
            }
            entered = true
            val executable = resource("worker.exe", 16 * 1024 * 1024)
            val digest = resource("worker.sha256", 128).toString(Charsets.US_ASCII).trim()
            if (!digest.matches(Regex("[a-f0-9]{64}")) ||
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(executable)) != digest)
                throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INTEGRITY")
            val directory = Files.createTempDirectory("ccb-avif-worker-").toRealPath()
            val worker = directory.resolve("worker.exe")
            try {
                Files.write(worker, executable, CREATE_NEW, WRITE)
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remaining <= 0) throw workBudget()
                val answer = DesktopAvifProcess.run(listOf(worker.toString(), absolute.toString(), maximumPixels.toString()), remaining) {
                    LanSyncImageValidationCancellation.checkActive()
                    Thread.currentThread().isInterrupted
                }
                when (answer.exit) {
                    0 -> {
                        val match = Regex("CCB_AVIF_OK ([1-9][0-9]{0,4}) ([1-9][0-9]{0,4})\\n").matchEntire(answer.stdout.toString(Charsets.US_ASCII))
                            ?: throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_OUTPUT")
                        val width = match.groupValues[1].toLong(); val height = match.groupValues[2].toLong()
                        if (width > 16384 || height > 16384 || width * height > maximumPixels) throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_OUTPUT")
                    }
                    20 -> throw LanSyncInvalidImage()
                    21 -> throw LanSyncImageFormatUnsupported("SYNC_IMAGE_CODEC_UNSUPPORTED")
                    22 -> throw workBudget()
                    30 -> throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INPUT_IO")
                    31 -> throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INPUT_CHANGED")
                    else -> throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_EXECUTION_FAILED")
                }
                val after = Files.readAttributes(absolute, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                LanSyncImageValidationCancellation.checkActive()
                if (after.fileKey() != before.fileKey() || after.size() != before.size() ||
                    after.lastModifiedTime() != before.lastModifiedTime() || after.creationTime() != before.creationTime())
                    throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INPUT_CHANGED")
            } finally {
                Files.deleteIfExists(worker)
                Files.deleteIfExists(directory)
            }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("SYNC_IMAGE_CODEC_INTERRUPTED").also { it.initCause(failure) }
        } catch (failure: InterruptedIOException) {
            throw failure
        } catch (failure: LanSyncCodecAccessFailure) {
            throw failure
        } catch (failure: IOException) {
            throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_LOCAL_IO", failure)
        } finally { if (entered) admission.release() }
    }

    private inline fun <T> localInput(read: () -> T): T = try { read() }
    catch (failure: InterruptedIOException) { throw failure }
    catch (failure: LanSyncCodecAccessFailure) { throw failure }
    catch (failure: java.nio.file.AccessDeniedException) { throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INPUT_IO", failure) }
    catch (failure: IOException) { throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INPUT_IO", failure) }
    catch (failure: SecurityException) { throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INPUT_IO", failure) }

    private fun resource(name: String, maximum: Int): ByteArray {
        val input = DesktopAvifWorker::class.java.getResourceAsStream(PREFIX + name)
            ?: throw LanSyncImageFormatUnsupported("SYNC_IMAGE_CODEC_UNAVAILABLE")
        return input.use { it.readNBytes(maximum + 1) }.also {
            if (it.size > maximum) throw LanSyncCodecAccessFailure("SYNC_IMAGE_CODEC_INTEGRITY")
        }
    }

    private fun workBudget() = LanSyncImageFormatUnsupported("SYNC_IMAGE_WORKING_BUDGET")
    private fun checkInterrupted() { if (Thread.currentThread().isInterrupted) throw InterruptedIOException("SYNC_IMAGE_CODEC_INTERRUPTED") }
}

/** One bounded child without a shell. Production supplies only the verified bundled worker. */
internal object DesktopAvifProcess {
    data class Output(val exit: Int, val stdout: ByteArray, val stderr: ByteArray)

    fun run(command: List<String>, timeoutMillis: Long, cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }): Output {
        require(timeoutMillis in 1..15_000)
        if (cancelled()) throw InterruptedIOException("SYNC_IMAGE_CODEC_INTERRUPTED")
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val process = ProcessBuilder(command).start()
        process.outputStream.close()
        val failure = AtomicReference<Throwable?>()
        val stdout = ByteArrayOutputStream(); val stderr = ByteArrayOutputStream()
        fun reader(input: java.io.InputStream, output: ByteArrayOutputStream, limit: Int, name: String) = Thread({
            try {
                input.use {
                    val buffer = ByteArray(256)
                    while (true) {
                        val count = it.read(buffer); if (count < 0) break
                        if (output.size() + count > limit) throw IOException("SYNC_IMAGE_CODEC_OUTPUT_BUDGET")
                        output.write(buffer, 0, count)
                    }
                }
            } catch (error: Throwable) { failure.compareAndSet(null, error); process.destroyForcibly() }
        }, name).apply { isDaemon = true; start() }
        val readers = listOf(reader(process.inputStream, stdout, 128, "ccb-avif-out"), reader(process.errorStream, stderr, 1024, "ccb-avif-err"))
        try {
            while (true) {
                if (cancelled()) throw InterruptedIOException("SYNC_IMAGE_CODEC_INTERRUPTED")
                if (System.nanoTime() >= deadline) throw LanSyncImageFormatUnsupported("SYNC_IMAGE_WORKING_BUDGET")
                failure.get()?.let { throw IOException("SYNC_IMAGE_CODEC_OUTPUT", it) }
                if (process.waitFor(25, TimeUnit.MILLISECONDS)) break
            }
            for (thread in readers) thread.join(1000)
            if (readers.any { it.isAlive }) throw IOException("SYNC_IMAGE_CODEC_OUTPUT_PENDING")
            failure.get()?.let { throw IOException("SYNC_IMAGE_CODEC_OUTPUT", it) }
            if (cancelled()) throw InterruptedIOException("SYNC_IMAGE_CODEC_INTERRUPTED")
            if (System.nanoTime() >= deadline) throw LanSyncImageFormatUnsupported("SYNC_IMAGE_WORKING_BUDGET")
            return Output(process.exitValue(), stdout.toByteArray(), stderr.toByteArray())
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("SYNC_IMAGE_CODEC_INTERRUPTED").also { it.initCause(error) }
        } finally {
            var interrupted = Thread.interrupted()
            try {
                if (process.isAlive) process.destroyForcibly()
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (process.isAlive && System.nanoTime() < until) {
                    try { process.waitFor(50, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { interrupted = true }
                }
                if (process.isAlive) throw IOException("SYNC_IMAGE_CODEC_TERMINATION_PENDING")
                process.inputStream.close(); process.errorStream.close()
                for (thread in readers) {
                    try { thread.join(250) } catch (_: InterruptedException) { interrupted = true }
                }
                if (process.isAlive || readers.any { it.isAlive }) throw IOException("SYNC_IMAGE_CODEC_TERMINATION_PENDING")
            } finally { if (interrupted) Thread.currentThread().interrupt() }
        }
    }
}
