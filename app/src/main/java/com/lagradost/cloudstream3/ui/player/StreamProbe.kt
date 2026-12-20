package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * Quick reachability check for one stream link: one GET with a short deadline that reads only the
 * first bytes. It lets the player tell a dead mirror (403, 404, web page, unknown host) in a couple
 * of seconds instead of waiting for ExoPlayer's retries and the buffering watchdog.
 */
object StreamProbe {
    private const val PROBE_TIMEOUT_MS = 5_000L
    private const val PEEK_BYTES = 4_096

    enum class Kind { OK, RESTRICTED, GONE, SERVER_ERROR, BAD_RESPONSE, UNREACHABLE, TIMEOUT }

    data class Result(val kind: Kind, val httpCode: Int? = null) {
        val ok: Boolean get() = kind == Kind.OK

        /** Will not start working by retrying; a slow (TIMEOUT) link is not counted as dead. */
        val isDead: Boolean get() = kind != Kind.OK && kind != Kind.TIMEOUT

        /** Short label for the source picker. */
        val label: String
            get() = when (kind) {
                Kind.OK -> "✓"
                Kind.RESTRICTED -> "✗ restricted${httpCode?.let { " ($it)" } ?: ""}"
                Kind.GONE -> "✗ removed${httpCode?.let { " ($it)" } ?: ""}"
                Kind.SERVER_ERROR -> "✗ server error${httpCode?.let { " ($it)" } ?: ""}"
                Kind.BAD_RESPONSE -> "✗ not a stream"
                Kind.UNREACHABLE -> "✗ offline"
                Kind.TIMEOUT -> "… slow"
            }
    }

    fun buildClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun probe(client: OkHttpClient, link: ExtractorLink, userAgent: String): Result =
        withContext(Dispatchers.IO) {
            try {
                val builder = Request.Builder().url(link.url).header("User-Agent", userAgent)
                link.getAllHeaders().forEach { (key, value) ->
                    if (!key.equals("user-agent", ignoreCase = true)) builder.header(key, value)
                }
                if (link.type != ExtractorLinkType.M3U8 && link.type != ExtractorLinkType.DASH) {
                    builder.header("Range", "bytes=0-${PEEK_BYTES - 1}")
                }
                client.newCall(builder.build()).execute().use { response ->
                    val code = response.code
                    when {
                        code == 401 || code == 403 || code == 451 -> return@withContext Result(Kind.RESTRICTED, code)
                        code == 404 || code == 410 -> return@withContext Result(Kind.GONE, code)
                        code >= 500 -> return@withContext Result(Kind.SERVER_ERROR, code)
                        code !in 200..299 -> return@withContext Result(Kind.BAD_RESPONSE, code)
                    }
                    val head = ByteArray(PEEK_BYTES)
                    var read = 0
                    response.body.byteStream().use { input ->
                        while (read < head.size) {
                            val n = input.read(head, read, head.size - read)
                            if (n <= 0) break
                            read += n
                        }
                    }
                    val text = String(head, 0, read, Charsets.ISO_8859_1).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
                    val looksLikePage = text.startsWith("<!doctype", ignoreCase = true) ||
                            text.startsWith("<html", ignoreCase = true)
                    val valid = when (link.type) {
                        ExtractorLinkType.M3U8 -> text.startsWith("#EXTM3U")
                        ExtractorLinkType.DASH -> text.contains("<MPD", ignoreCase = true)
                        else -> read > 0 && !looksLikePage
                    }
                    if (valid) Result(Kind.OK, code) else Result(Kind.BAD_RESPONSE, code)
                }
            } catch (t: Throwable) {
                classify(t)
            }
        }

    private fun classify(t: Throwable): Result {
        val chain = generateSequence(t) { it.cause }.take(8).toList()
        return when {
            chain.any { it is UnknownHostException || it is ConnectException || it is SSLException } ->
                Result(Kind.UNREACHABLE)

            chain.any { it is InterruptedIOException } -> Result(Kind.TIMEOUT)
            else -> Result(Kind.UNREACHABLE)
        }
    }
}
