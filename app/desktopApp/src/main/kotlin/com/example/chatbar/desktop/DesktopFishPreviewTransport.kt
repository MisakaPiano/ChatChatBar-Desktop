package com.example.chatbar.desktop

import com.example.chatbar.domain.ProxyAwareClient
import com.example.chatbar.domain.voice.FishAudioRequestFactory
import com.example.chatbar.domain.voice.FishAudioApiException
import com.example.chatbar.domain.voice.VoiceRetryPolicy
import com.example.chatbar.domain.voice.retryRejectedVoiceTts
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okio.BufferedSink

internal class DesktopFishPreviewHttpFailure(val status: Int, val attempts: Int) :
    IllegalStateException("Fish 预览失败（HTTP $status）；已尝试 $attempts 次")

/** Fixed-origin TTS only. Catalog sample URLs never enter this transport. */
internal class DesktopFishPreviewTransport(
    private val credentials: DesktopFishAudioCredentials,
    client: OkHttpClient = ProxyAwareClient.builder().build(),
    private val baseUrl: String = "https://api.fish.audio",
    private val diagnostics: DesktopTransportDiagnosticsOwner? = null,
) {
    private class Attempts(val count: AtomicInteger = AtomicInteger())
    private val client = client.newBuilder().dispatcher(Dispatcher()).connectionPool(ConnectionPool())
        .connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .addNetworkInterceptor { chain ->
            // Also stops HTTP follow-ups (e.g. 503 Retry-After:0), before a second exchange sends headers.
            if (chain.request().tag(Attempts::class.java)!!.count.incrementAndGet() != 1) throw IOException("禁止重复 TTS 请求")
            chain.proceed(chain.request())
        }.build()
    private val lock = Any()
    private val calls = mutableMapOf<Call, CompletableDeferred<Unit>>()
    private var closed = false
    internal val diagnosticOwner get() = diagnostics
    fun captureCall() = credentials.captureCall()

    suspend fun generate(reference: String, text: String, model: String, store: DesktopFishPreviewStore,
        diagnosticSessionId: String = "voice-preview", onRetry: (Int, Long) -> Unit = { _, _ -> },
    ): Path = DesktopFishTtsAdmission.slots.withPermit {
        require(model == com.example.chatbar.domain.voice.FishAudioTtsModels.S3_PRO_FREE) {
            "生成试听仅使用 s3-pro-free；请明确选择，不会替换为其他或付费模型"
        }
        require(text.isNotBlank() && text.codePointCount(0, text.length) <= 120 && reference.isNotBlank() && reference.length <= 256)
        val credential = try { credentials.currentCall() } catch (_: Exception) { error("Fish 安全凭据不可用") }
        val key = credential.read()?.takeIf(String::isNotBlank) ?: error("Fish 安全凭据不可用")
        val sent = text.trim()
        val original = FishAudioRequestFactory.tts(baseUrl, key, model, reference, sent)
        val context = currentCoroutineContext()[DesktopUsageParent]?.value
            ?: DesktopUsageContext(DesktopUsageSource.VOICE_PREVIEW)
        val media = diagnostics?.beginFishMedia(diagnosticSessionId, model, key, credential.accountId, context,
            sent.codePointCount(0, sent.length).toLong())
        var attempts = 0
        try {
            val clip = retryRejectedVoiceTts(onRetry = { _, attempt, wait -> onRetry(attempt, wait) }) {
                attempts++
                generateAttempt(original, store, media)
            }
            media?.let {
                val (durationMs, bytes) = store.measurements(clip)
                it.audio(durationMs, bytes)
            }
            media?.finish(DesktopTaskStatus.COMPLETED)
            clip
        } catch (cancelled: CancellationException) {
            media?.finish(DesktopTaskStatus.CANCELLED)
            throw cancelled
        } catch (rejected: FishAudioApiException) {
            media?.finish(DesktopTaskStatus.FAILED)
            throw DesktopFishPreviewHttpFailure(requireNotNull(rejected.statusCode), attempts)
        } catch (failure: Throwable) {
            media?.finish(DesktopTaskStatus.FAILED)
            throw failure
        }
    }

    /** A retry is admitted only after this attempt's response/body callback has fully drained. */
    private suspend fun generateAttempt(original: Request, store: DesktopFishPreviewStore,
        media: DesktopMediaDiagnosticRecorder?,
    ): Path {
        val body = requireNotNull(original.body)
        val request = original.newBuilder().tag(Attempts::class.java, Attempts()).method("POST", object : RequestBody() {
            override fun contentType() = body.contentType()
            override fun contentLength() = body.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        }).build()
        val call = client.newCall(request)
        val done = CompletableDeferred<Unit>()
        synchronized(lock) { check(!closed) { "预览连接已关闭" }; calls[call] = done }
        try {
            return suspendCancellableCoroutine<Path> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                fun finish() { synchronized(lock) { calls.remove(call) }; done.complete(Unit) }
                if (!continuation.isActive) { finish(); return@suspendCancellableCoroutine }
                try {
                    media?.attemptStarted(request)
                    call.enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            try { if (continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException("Fish 预览网络失败"))) }
                            finally { finish() }
                        }
                        override fun onResponse(call: Call, response: Response) {
                            try {
                                response.use {
                                    media?.response(it.code)
                                    if (!continuation.isActive) return
                                    val result = runCatching {
                                        if (!it.isSuccessful) throw FishAudioApiException(it.code,
                                            "Fish 预览请求失败（HTTP ${it.code}）",
                                            retryAfterMillis = VoiceRetryPolicy.retryAfterMillis(it.header("Retry-After")))
                                        val audio = requireNotNull(it.body)
                                        check(audio.contentType()?.let { type -> type.type == "audio" && type.subtype in setOf("mpeg", "mp3") } == true) { "预览响应不是 MP3" }
                                        audio.byteStream().use { stream -> store.write(stream, audio.contentLength()) {
                                            if (call.isCanceled() || !continuation.isActive) throw CancellationException("预览已取消")
                                        } }
                                    }
                                    if (continuation.isActive) continuation.resumeWith(result)
                                }
                            } finally { finish() }
                        }
                    })
                } catch (_: Exception) {
                    finish()
                    if (continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException("Fish 预览连接不可用")))
                }
            }
        } finally {
            // Cancellation of the coroutine is not proof that callback/body/file I/O has ended.
            withContext(NonCancellable) { done.await() }
        }
    }

    suspend fun closeAndDrain() = withContext(NonCancellable + Dispatchers.IO) {
        val pending = synchronized(lock) { closed = true; calls.map { (call, done) -> call.cancel(); done } }
        pending.forEach { it.await() }
        client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
        check(client.dispatcher.executorService.awaitTermination(30, TimeUnit.SECONDS)) { "预览连接尚未排水" }
    }
}
