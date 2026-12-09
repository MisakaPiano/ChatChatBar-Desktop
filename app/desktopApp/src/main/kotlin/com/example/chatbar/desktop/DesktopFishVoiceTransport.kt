package com.example.chatbar.desktop

import com.example.chatbar.domain.ProxyAwareClient
import com.example.chatbar.domain.voice.*
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okio.BufferedSink

/** Explicit formal synthesis adapter. Reuses official serialization; never accepts a sample URL.
 * Uses the exact explicitly selected model; no missing, unknown or paid fallback.
 */
internal class DesktopFishVoiceTransport(
    private val credentials: DesktopFishAudioCredentials,
    private val store: DesktopVoiceAudioStore,
    client: OkHttpClient = ProxyAwareClient.builder().build(),
    private val baseUrl: String = "https://api.fish.audio",
    private val today: () -> LocalDate = { LocalDate.now(ZoneOffset.UTC) },
    private val diagnostics: DesktopTransportDiagnosticsOwner? = null,
) {
    private class Attempt(private val media: DesktopMediaDiagnosticRecorder?) {
        val exchanges = AtomicInteger()
        private val recorded = AtomicBoolean()
        fun recordStarted(request: Request) {
            if (recorded.compareAndSet(false, true)) media?.attemptStarted(request)
        }
    }
    private class ModelAdmissionRejected(cause: IllegalArgumentException) : IOException(cause.message, cause)
    private val client = client.newBuilder().dispatcher(Dispatcher()).connectionPool(ConnectionPool())
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val attempt = checkNotNull(chain.request().tag(Attempt::class.java))
            if (attempt.exchanges.incrementAndGet() != 1) throw IOException("禁止重复语音请求")
            // Dispatcher queues and rejected-response backoff may cross model retirement.
            // Check the frozen wire header immediately before every actual HTTP exchange.
            try { DesktopFishModelPolicy.synthesis(chain.request().header("model").orEmpty(), today()) }
            catch (rejected: IllegalArgumentException) { throw ModelAdmissionRejected(rejected) }
            try { attempt.recordStarted(chain.request()) }
            catch (failure: Exception) { throw IOException("Fish 请求诊断记录失败；未发送请求", failure) }
            chain.proceed(chain.request())
        }.build()
    private val lock = Any()
    private val calls = mutableMapOf<Call, CompletableDeferred<Unit>>()
    private var closed = false

    suspend fun synthesize(modelId: String, referenceId: String, text: String, sessionId: String,
        voiceId: String, onRetry: (Int, Long) -> Unit = { _, _ -> },
        onProgress: (FishAudioDownloadProgress.Downloading) -> Unit = {},
    ): FishAudioStoredAudio = DesktopFishTtsAdmission.slots.withPermit {
        DesktopFishModelPolicy.synthesis(modelId, today())
        require(referenceId.isNotBlank() && referenceId.length <= 256 && text.isNotBlank())
        val credential = try { credentials.currentCall() } catch (_: Exception) { error("Fish 安全凭据不可用") }
        val key = credential.read()?.takeIf(String::isNotBlank) ?: error("Fish 安全凭据不可用")
        val sent = text.trim()
        val original = FishAudioRequestFactory.tts(baseUrl, key, modelId, referenceId, sent)
        val context = currentCoroutineContext()[DesktopUsageParent]?.value ?: DesktopUsageContext(DesktopUsageSource.OTHER, sessionId = sessionId)
        val media = diagnostics?.beginFishMedia(sessionId, modelId, key, credential.accountId, context, sent.codePointCount(0, sent.length).toLong())
        try {
            val audio = retryRejectedVoiceTts(onRetry = { _, attempt, wait -> onRetry(attempt, wait) }) {
                synthesizeAttempt(original, sessionId, voiceId, onProgress, media)
            }
            media?.audio(audio); media?.finish(DesktopTaskStatus.COMPLETED)
            audio
        } catch (cancelled: CancellationException) { media?.finish(DesktopTaskStatus.CANCELLED); throw cancelled }
        catch (failure: Throwable) { media?.finish(DesktopTaskStatus.FAILED); throw failure }
    }

    private suspend fun synthesizeAttempt(original: Request, sessionId: String,
        voiceId: String, onProgress: (FishAudioDownloadProgress.Downloading) -> Unit,
        media: DesktopMediaDiagnosticRecorder?,
    ): FishAudioStoredAudio {
        val body = checkNotNull(original.body)
        val attempt = Attempt(media)
        val request = original.newBuilder().tag(Attempt::class.java, attempt).post(object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        }).build()
        val call = client.newCall(request); val done = CompletableDeferred<Unit>()
        synchronized(lock) { check(!closed); calls[call] = done }
        try {
            return suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                fun finish() { synchronized(lock) { calls.remove(call) }; done.complete(Unit) }
                fun failure(): Throwable = IllegalStateException("Fish 语音网络失败；未自动重放")
                try { call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        try {
                            // A known local refusal is not a sent attempt. Unknown network failures
                            // retain their original uncertain-attempt accounting.
                            val observed = runCatching {
                                if (e !is ModelAdmissionRejected) attempt.recordStarted(request)
                                if (e is ModelAdmissionRejected) e else failure()
                            }.getOrElse { failure() }
                            if (continuation.isActive) continuation.resumeWith(Result.failure(observed))
                        } finally { finish() }
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try { response.use { result ->
                            if (runCatching { attempt.recordStarted(request) }.isFailure) {
                                if (continuation.isActive) continuation.resumeWith(Result.failure(failure()))
                                return@use
                            }
                            media?.response(result.code)
                            if (!continuation.isActive) return
                            val audio = runCatching {
                                if (!result.isSuccessful) throw FishAudioApiException(
                                    result.code, "Fish 语音请求失败（HTTP ${result.code}）",
                                    retryAfterMillis = VoiceRetryPolicy.retryAfterMillis(result.header("Retry-After")))
                                val content = checkNotNull(result.body)
                                check(content.contentType()?.let { it.type == "audio" && it.subtype in setOf("mpeg", "mp3") } == true)
                                // The callback owns body I/O until done. Cancellation cancels the Call and
                                // every write observes the continuation; caller cancellation still joins done.
                                runBlocking {
                                    content.byteStream().use { stream ->
                                        store.persist(sessionId, voiceId, stream, content.contentLength()) { bytes ->
                                            if (call.isCanceled() || !continuation.isActive) throw CancellationException()
                                            onProgress(FishAudioDownloadProgress.Downloading(bytes, content.contentLength().takeIf { it >= 0 }))
                                        }
                                    }
                                }
                            }.recoverCatching {
                                if (it is CancellationException || it is FishAudioApiException) throw it else throw failure()
                            }
                            if (continuation.isActive) continuation.resumeWith(audio)
                            else audio.getOrNull()?.let { runBlocking { store.deleteIfOwned(it.path) } }
                        } } finally { finish() }
                    }
                }) } catch (_: Exception) {
                    try { attempt.recordStarted(request) } catch (_: Exception) { /* Original dispatch failure remains visible below. */ }
                    finish(); if (continuation.isActive) continuation.resumeWith(Result.failure(failure()))
                }
            }
        } finally { withContext(NonCancellable) { done.await() } }
    }
    suspend fun closeAndDrain() = withContext(NonCancellable + Dispatchers.IO) {
        val pending = synchronized(lock) { closed = true; calls.map { (call, done) -> call.cancel(); done } }
        pending.forEach { it.await() }
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
        check(client.dispatcher.executorService.awaitTermination(30, TimeUnit.SECONDS))
    }
}
