package com.lagradost.cloudstream3.network

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import org.conscrypt.Conscrypt
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.Security
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

private const val TAG = "NetworkHelper"
private const val DOH_CACHE_TTL_MS = 5 * 60 * 1000L

private val RAW_GITHUB_REFS_REGEX =
    Regex("""^https?://raw\.githubusercontent\.com/([^/]+)/([^/]+)/refs/heads/([^/]+)/(.+)$""")
private val RAW_GITHUB_REGEX =
    Regex("""^https?://raw\.githubusercontent\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$""")

internal fun toJsDelivrMirrorUrl(url: String): String? {
    RAW_GITHUB_REFS_REGEX.matchEntire(url)?.let { m ->
        return "https://cdn.jsdelivr.net/gh/${m.groupValues[1]}/${m.groupValues[2]}@${m.groupValues[3]}/${m.groupValues[4]}"
    }
    RAW_GITHUB_REGEX.matchEntire(url)?.let { m ->
        return "https://cdn.jsdelivr.net/gh/${m.groupValues[1]}/${m.groupValues[2]}@${m.groupValues[3]}/${m.groupValues[4]}"
    }
    return null
}

@Volatile
private var sharedClient: OkHttpClient? = null

@Volatile
private var sharedDohClient: OkHttpClient? = null

@Volatile
private var sharedStreamingClient: OkHttpClient? = null

/**
 * Lightweight zero-dependency DNS resolver for Android TV & Mobile:
 * 1. In normal mode, uses system DNS first, filters sinkholed loopback/0.0.0.0 results,
 *    and prefers IPv4 ahead of IPv6 (avoids broken IPv6 hangs common on Android TVs).
 * 2. If system DNS fails (or in dohOnly mode), resolves via Cloudflare (1.1.1.1) and
 *    Google (8.8.8.8) JSON DNS-over-HTTPS over direct IP HTTPS.
 */
private class SmartFallbackDns(private val dohOnly: Boolean) : Dns {
    companion object {
        private val dohCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
        private val IP_LITERAL_REGEX = Regex("""^(\d{1,3}(\.\d{1,3}){3}|[0-9a-fA-F:]+)$""")

        private val dohBootstrapClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
        }

        private val DOH_ENDPOINTS = listOf(
            "https://1.1.1.1/dns-query?name=%s&type=A",
            "https://8.8.8.8/resolve?name=%s&type=A",
        )

        fun resolveViaDoh(hostname: String): List<InetAddress> {
            val now = System.currentTimeMillis()
            dohCache[hostname]?.let { (ts, cached) ->
                if (now - ts < DOH_CACHE_TTL_MS && cached.isNotEmpty()) {
                    return cached
                }
            }

            val encoded = URLEncoder.encode(hostname, "UTF-8")
            for (template in DOH_ENDPOINTS) {
                try {
                    val req = Request.Builder()
                        .url(template.format(encoded))
                        .header("Accept", "application/dns-json")
                        .header("User-Agent", USER_AGENT)
                        .build()

                    dohBootstrapClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val body = resp.body.string()
                        val json = JSONObject(body)
                        val answers = json.optJSONArray("Answer") ?: return@use
                        val results = ArrayList<InetAddress>(answers.length())
                        for (i in 0 until answers.length()) {
                            val ans = answers.optJSONObject(i) ?: continue
                            if (ans.optInt("type") == 1) { // A record (IPv4)
                                val ip = ans.optString("data").trim()
                                if (ip.isNotEmpty() && !isSinkholeIp(ip)) {
                                    safe { results.add(InetAddress.getByName(ip)) }
                                }
                            }
                        }
                        if (results.isNotEmpty()) {
                            dohCache[hostname] = now to results
                            return results
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "DoH lookup via ${template.substringBefore("?")} failed for $hostname: ${t.message}")
                }
            }
            return emptyList()
        }

        private fun isSinkholeIp(ip: String): Boolean {
            return ip == "0.0.0.0" || ip == "::" || ip == "::1" || ip.startsWith("127.")
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (IP_LITERAL_REGEX.matches(hostname) || hostname.equals("localhost", ignoreCase = true)) {
            return Dns.SYSTEM.lookup(hostname)
        }

        if (!dohOnly) {
            try {
                val systemAddrs = Dns.SYSTEM.lookup(hostname)
                    .filter { addr ->
                        val hostAddr = addr.hostAddress ?: return@filter true
                        !isSinkholeIp(hostAddr)
                    }
                if (systemAddrs.isNotEmpty()) {
                    // Prefer IPv4 over IPv6 to prevent broken-IPv6 stalls on Android TV boxes
                    return systemAddrs.sortedBy { if (it is Inet4Address) 0 else 1 }
                }
            } catch (_: UnknownHostException) {
                // Fall through to DoH
            }
        }

        val dohAddrs = resolveViaDoh(hostname)
        if (dohAddrs.isNotEmpty()) {
            return dohAddrs
        }

        if (dohOnly) {
            return Dns.SYSTEM.lookup(hostname)
        }
        throw UnknownHostException("Unable to resolve host \"$hostname\" via system DNS or Cloudflare/Google DoH")
    }
}

private fun isDateTimeCertError(t: Throwable): Boolean {
    var cur: Throwable? = t
    var depth = 0
    while (cur != null && depth < 10) {
        if (cur is CertificateExpiredException || cur is CertificateNotYetValidException) {
            return true
        }
        cur = cur.cause
        depth++
    }
    return false
}

private fun buildDohRetryClient(context: Context, ignoreSSL: Boolean): OkHttpClient {
    if (!ignoreSSL) {
        sharedDohClient?.let { return it }
    }
    val client = OkHttpClient.Builder()
        .dns(SmartFallbackDns(dohOnly = true))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .apply {
            if (ignoreSSL) ignoreAllSSLErrors()
        }
        .cache(
            Cache(
                directory = File(context.cacheDir, "http_cache_doh"),
                maxSize = 5L * 1024L * 1024L
            )
        )
        .build()

    if (!ignoreSSL) {
        sharedDohClient = client
    }
    return client
}

fun Requests.initClient(context: Context, ignoreSSL: Boolean = false) {
    this.baseClient = buildDefaultClient(context, ignoreSSL)
}

/**
 * Dedicated low-overhead OkHttpClient for live video streaming (.ts / .m3u8 / .mpd segments):
 * - cache(null): eliminates flash disk I/O thrashing on Android TVs
 * - larger keep-alive ConnectionPool (8 sockets, 2 min) for instant consecutive chunk reuse
 * - retryOnConnectionFailure(true) + SmartFallbackDns & DoH/jsDelivr resilience
 */
fun buildStreamingClient(context: Context): OkHttpClient {
    sharedStreamingClient?.let { return it }
    val base = buildDefaultClient(context, ignoreSSL = false)
    val client = base.newBuilder()
        .cache(null)
        .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    sharedStreamingClient = client
    return client
}

fun buildDefaultClient(context: Context, ignoreSSL: Boolean = false): OkHttpClient {
    if (!ignoreSSL) {
        sharedClient?.let { return it }
    }
    // Always register Conscrypt TLS provider so older Android TVs get modern TLS 1.3 & ciphers
    safe { Security.insertProviderAt(Conscrypt.newProvider(), 1) }

    val appContext = context.applicationContext
    val client = OkHttpClient.Builder()
        .dns(SmartFallbackDns(dohOnly = false))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request()
            val mirrorUrl = if (request.method.equals("GET", ignoreCase = true) &&
                request.url.host.equals("raw.githubusercontent.com", ignoreCase = true)
            ) {
                toJsDelivrMirrorUrl(request.url.toString())
            } else {
                null
            }

            try {
                val response = chain.proceed(request)
                // If ISP proxy/firewall returned a block status on raw.githubusercontent.com, try jsDelivr mirror
                if (mirrorUrl != null && response.code in setOf(403, 451, 502, 503, 504)) {
                    try {
                        Log.w(TAG, "raw.githubusercontent.com returned HTTP ${response.code}, trying jsDelivr mirror")
                        val mirrorResp = buildDohRetryClient(appContext, ignoreSSL)
                            .newCall(request.newBuilder().url(mirrorUrl).build())
                            .execute()
                        if (mirrorResp.isSuccessful) {
                            response.close()
                            return@addInterceptor mirrorResp
                        } else {
                            mirrorResp.close()
                        }
                    } catch (_: Throwable) {
                        // Keep original response
                    }
                }
                response
            } catch (e: IOException) {
                val isClockError = e is SSLException && isDateTimeCertError(e)
                val shouldRetryWithDoh = when (e) {
                    is UnknownHostException,
                    is ConnectException,
                    is SocketTimeoutException -> true
                    is SSLException -> !isClockError
                    else -> false
                }
                if (shouldRetryWithDoh && request.url.scheme == "https") {
                    val dohClient = buildDohRetryClient(appContext, ignoreSSL)
                    // 1. Retry original URL via Cloudflare/Google DoH (bypasses ISP DNS block/hijack)
                    try {
                        Log.w(TAG, "Retrying ${request.url.host} via Cloudflare/Google DoH after: ${e.message}")
                        return@addInterceptor dohClient
                            .newCall(request.newBuilder().build())
                            .execute()
                    } catch (dohErr: Throwable) {
                        Log.w(TAG, "DoH retry failed for ${request.url.host}: ${dohErr.message}")
                    }
                    // 2. If raw.githubusercontent.com is IP/SNI-blocked, retry via jsDelivr CDN mirror over DoH
                    if (mirrorUrl != null) {
                        try {
                            Log.w(TAG, "Falling back to jsDelivr CDN mirror: $mirrorUrl")
                            return@addInterceptor dohClient
                                .newCall(request.newBuilder().url(mirrorUrl).build())
                                .execute()
                        } catch (mirrorErr: Throwable) {
                            Log.w(TAG, "jsDelivr mirror fallback failed: ${mirrorErr.message}")
                        }
                    }
                }
                throw e
            } catch (t: Throwable) {
                throw IOException(t)
            }
        }
        .followRedirects(true)
        .followSslRedirects(true)
        .apply {
            if (ignoreSSL) {
                ignoreAllSSLErrors()
            }
        }
        .cache(
            Cache(
                directory = File(appContext.cacheDir, "http_cache"),
                maxSize = 15L * 1024L * 1024L // 15 MiB
            )
        )
        .build()

    if (!ignoreSSL) {
        sharedClient = client
    }
    return client
}

private val DEFAULT_HEADERS = mapOf("user-agent" to USER_AGENT)

fun getHeaders(
    headers: Map<String, String>,
    cookie: Map<String, String>
): Headers {
    val cookieMap =
        if (cookie.isNotEmpty()) mapOf(
            "Cookie" to cookie.entries.joinToString(" ") {
                "${it.key}=${it.value};"
            }) else mapOf()
    return (DEFAULT_HEADERS + headers + cookieMap).toHeaders()
}
