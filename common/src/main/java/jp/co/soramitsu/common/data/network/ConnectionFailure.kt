package jp.co.soramitsu.common.data.network

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * Whether a request failed before a connection could carry it, so that no server can have received it. OkHttp sends a
 * request again when a connection drops, and keeps the first failure as a suppressed one: a request that may have
 * arrived then is not one that never left, although the last attempt did not connect.
 */
internal fun Throwable.neverConnected(): Boolean =
    (this is UnknownHostException || this is ConnectException || this is NoRouteToHostException || this is SSLHandshakeException) &&
        suppressed.all { it.neverConnected() }
