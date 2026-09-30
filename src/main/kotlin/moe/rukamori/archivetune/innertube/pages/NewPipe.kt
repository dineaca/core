/*
* ArchiveTune (2026)
* © Rukamori — github.com/rukamori
* GPL-3.0 License | Contributors: see git history
* Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
*/

package moe.rukamori.archivetune.innertube

import io.ktor.http.URLBuilder
import io.ktor.http.parseQueryString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import moe.rukamori.archivetune.innertube.models.YouTubeClient
import moe.rukamori.archivetune.innertube.models.response.PlayerResponse
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ParsingException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private class NewPipeDownloaderImpl(
    proxy: Proxy?,
) : Downloader() {
    private val client =
        OkHttpClient
            .Builder()
            .proxy(proxy ?: Proxy.NO_PROXY)
            .retryOnConnectionFailure(true)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBuilder =
            okhttp3.Request
                .Builder()
                .method(httpMethod, dataToSend?.toRequestBody())
                .url(url)

        var hasUserAgent = false
        headers.forEach { (headerName, headerValueList) ->
            if (headerName.equals("User-Agent", ignoreCase = true) && headerValueList.isNotEmpty()) {
                hasUserAgent = true
            }

            if (headerValueList.size > 1) {
                requestBuilder.removeHeader(headerName)
                headerValueList.forEach { headerValue ->
                    requestBuilder.addHeader(headerName, headerValue)
                }
            } else if (headerValueList.size == 1) {
                requestBuilder.header(headerName, headerValueList[0])
            }
        }

        if (!hasUserAgent) {
            requestBuilder.header("User-Agent", YouTubeClient.USER_AGENT_WEB)
        }

        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("NewPipe request interrupted")
        // NewPipe requires a blocking downloader. Bridge interruption to Call.cancel(),
        // including cancellation while the callback is reading the response body.
        return runBlocking {
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(requestBuilder.build())
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: okhttp3.Response) {
                        try {
                            val result = response.use {
                                if (it.code == 429) throw ReCaptchaException("reCaptcha Challenge requested", url)
                                Response(it.code, it.message, it.headers.toMultimap(), it.body.string(), it.request.url.toString())
                            }
                            continuation.resume(result)
                        } catch (failure: Exception) {
                            continuation.resumeWithException(failure)
                        }
                    }
                })
            }
        }
    }
}

object NewPipeUtils {
    init {
        NewPipe.init(NewPipeDownloaderImpl(YouTube.streamProxy))
    }

    suspend fun getSignatureTimestamp(videoId: String): Result<Int> =
        runInterruptible(Dispatchers.IO) {
            try {
                Result.success(
                    withJavaScriptPlayerCacheRecovery {
                        YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId)
                    },
                )
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (error: Exception) {
                Result.failure(error)
            }
        }

    suspend fun getStreamUrl(
        format: PlayerResponse.StreamingData.Format,
        videoId: String,
        client: YouTubeClient? = null,
        authState: PlaybackAuthState = YouTube.currentPlaybackAuthState(),
    ): Result<String> = runInterruptible(Dispatchers.IO) {
        try {
            val directUrl = format.url
            if (directUrl != null) {
                val resolvedDirectUrl =
                    if (directUrl.toHttpUrlOrNull()?.queryParameter("n")?.isNotBlank() == true) {
                        getUrlWithThrottlingParameterDeobfuscated(videoId, directUrl)
                    } else {
                        directUrl
                    }

                return@runInterruptible Result.success(
                    YouTube.appendGvsPoToken(
                        url = resolvedDirectUrl,
                        client = client,
                        videoId = videoId,
                        authState = authState,
                    ),
                )
            }

            val cipherString =
                format.signatureCipher ?: format.cipher
                    ?: return@runInterruptible Result.failure(ParsingException("Could not find format url"))

            val params = parseQueryString(cipherString)
            val obfuscatedSignature = params["s"] ?: throw ParsingException("Could not parse cipher signature")
            val signatureParam = params["sp"]?.takeIf { it.isNotBlank() } ?: "signature"
            val urlString = params["url"] ?: throw ParsingException("Could not parse cipher url")

            val urlBuilder = URLBuilder(urlString)

            val deobfuscatedSig =
                withJavaScriptPlayerCacheRecovery {
                    YoutubeJavaScriptPlayerManager.deobfuscateSignature(videoId, obfuscatedSignature)
                }

            urlBuilder.parameters[signatureParam] = deobfuscatedSig

            val resolvedUrl = getUrlWithThrottlingParameterDeobfuscated(videoId, urlBuilder.buildString())

            Result.success(
                YouTube.appendGvsPoToken(
                    url = resolvedUrl,
                    client = client,
                    videoId = videoId,
                    authState = authState,
                ),
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    private fun getUrlWithThrottlingParameterDeobfuscated(
        videoId: String,
        url: String,
    ): String =
        withJavaScriptPlayerCacheRecovery {
            YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, url)
        }

    private inline fun <T> withJavaScriptPlayerCacheRecovery(block: () -> T): T {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("NewPipe extraction interrupted")
        try {
            return block()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            if (Thread.currentThread().isInterrupted || error is InterruptedException) throw error
            if (!error.isStalePlayerJavaScriptFailure()) {
                throw error
            }

            runCatching { YoutubeJavaScriptPlayerManager.clearAllCaches() }
            try {
                return block()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (retryFailure: Exception) {
                retryFailure.addSuppressed(error)
                throw retryFailure
            }
        }
    }

    private fun Throwable.isStalePlayerJavaScriptFailure(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (
                current is ParsingException &&
                current.message?.contains("deobfuscation function", ignoreCase = true) == true
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }
}
