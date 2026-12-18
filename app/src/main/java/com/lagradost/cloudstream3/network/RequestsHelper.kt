package com.lagradost.cloudstream3.network

import android.content.Context
import android.os.Build
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.nicehttp.Requests
import com.lagradost.nicehttp.ignoreAllSSLErrors
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.io.File
import java.io.IOException
import java.security.Security

@Volatile
private var sharedClient: OkHttpClient? = null

fun Requests.initClient(context: Context, ignoreSSL: Boolean = false) {
    this.baseClient = buildDefaultClient(context, ignoreSSL)
}

fun buildDefaultClient(context: Context, ignoreSSL: Boolean = false): OkHttpClient {
    if (!ignoreSSL) {
        sharedClient?.let { return it }
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        safe { Security.insertProviderAt(Conscrypt.newProvider(), 1) }
    }

    val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            try {
                chain.proceed(chain.request())
            } catch (e: IOException) {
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
                directory = File(context.cacheDir, "http_cache"),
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
