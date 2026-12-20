package jp.co.soramitsu.walletconnect.impl.presentation

import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.math.BigInteger

/** What signing a request produced: a response to send, or a transaction still to broadcast. */
internal sealed interface SignedRequest {
    class Response(val result: String) : SignedRequest

    /** Before submission the signed bytes may be retried. Once submitted, only their status may be checked. */
    class Transaction(
        val chainId: String,
        val signedTransaction: String,
        val journalEntry: WalletConnectBroadcastJournal.Entry? = null,
        val signedNonce: BigInteger? = null,
        /** The sender's EVM send gate entry, recorded with the hash before the node sees the bytes. */
        val gate: EvmGateTicket? = null
    ) : SignedRequest {
        @Volatile
        var needsLookup = false
    }
}

/** Who sends, and the digest of what: the sender's one gate record names it. */
internal data class EvmGateTicket(val sender: String, val intent: String)

/**
 * Remembers, for the process lifetime, what was signed for each WalletConnect request. When the
 * response to the dApp fails and the user retries, the same answer is sent again: a request is
 * never signed twice and an `eth_sendTransaction` is never broadcast again with a fresh nonce.
 */
internal class WalletConnectSignedRequests {
    private val mutex = Mutex()
    private val signed = HashMap<RequestId, Record>()

    /** A reopened preview of an already signed request must show exactly the original fees. */
    suspend fun reviewedTransaction(request: WalletConnectRequest): PreparedEvmTransaction? = mutex.withLock {
        val record = signed[RequestId(request.topic, request.request.id)] ?: return@withLock null
        requireRequest(record.content == RequestContent(request)) { "The request id was already used" }
        record.review
    }

    suspend fun responseFor(
        request: WalletConnectRequest,
        review: PreparedEvmTransaction? = null,
        sign: suspend () -> SignedRequest,
        broadcast: suspend (SignedRequest.Transaction) -> String
    ): String = mutex.withLock {
        val id = RequestId(request.topic, request.request.id)
        val content = RequestContent(request)
        val recorded = signed[id]
        // One id is signed for once: a dApp reusing it for other content is refused, never signed again.
        requireRequest(recorded == null || recorded.content == content) { "The request id was already used" }
        requireRequest(recorded == null || recorded.review === review) { "Review the previously signed transaction again" }
        val entry = recorded?.signed ?: sign().also {
            review?.signed = it
            signed[id] = Record(content, it, review)
        }
        when (entry) {
            is SignedRequest.Response -> entry.result
            is SignedRequest.Transaction -> broadcast(entry).also { hash ->
                val response = SignedRequest.Response(hash)
                review?.signed = response
                signed[id] = Record(content, response, review)
            }
        }
    }

    private data class RequestId(val topic: String, val id: Long)

    private data class RequestContent(val chainId: String?, val method: String, val params: String) {
        constructor(request: WalletConnectRequest) : this(
            chainId = request.chainId,
            method = request.request.method,
            params = request.request.params
        )
    }

    private class Record(val content: RequestContent, val signed: SignedRequest, val review: PreparedEvmTransaction?)

    companion object {
        /** Shared by every interactor: Hilt creates one per screen, a retry may come from a new one. */
        val processWide = WalletConnectSignedRequests()
    }
}
