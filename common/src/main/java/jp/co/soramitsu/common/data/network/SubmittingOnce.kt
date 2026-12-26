package jp.co.soramitsu.common.data.network

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.RequestBody

/**
 * This client for requests that submit something signed: each body goes to a server once, and the caller hears what
 * became of that one request. On its own, OkHttp sends a body again when a pooled connection drops before the answer,
 * for a 408, a 421 and a 503 that asks for it, and for a 307 or 308 redirect. The app then sees only the last answer:
 * a refusal of the copy (429, 400, "insufficient funds") would release a payment that the first request had delivered.
 *
 * An address that takes no connection has received nothing, so the next one of the same host is still tried, which
 * `retryOnConnectionFailure(false)` would prevent. The connections are shared with this client.
 */
fun OkHttpClient.submittingOnce(): OkHttpClient = newBuilder()
    .followRedirects(false)
    .followSslRedirects(false)
    // Below Retrofit, whose own wrapper of a body does not pass isOneShot on.
    .addInterceptor { chain ->
        val request = chain.request()
        chain.proceed(request.body?.let { request.newBuilder().method(request.method, OneShotBody(it)).build() } ?: request)
    }
    .build()

/** Sends every request with a body [submittingOnce], and the others as this client does. */
fun OkHttpClient.bodiesSubmittedOnce(): Call.Factory {
    val once = submittingOnce()
    return Call.Factory { request -> (if (request.body == null) this else once).newCall(request) }
}

private class OneShotBody(private val body: RequestBody) : RequestBody() {
    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()
    override fun writeTo(sink: okio.BufferedSink) = body.writeTo(sink)
    override fun isOneShot() = true
}
