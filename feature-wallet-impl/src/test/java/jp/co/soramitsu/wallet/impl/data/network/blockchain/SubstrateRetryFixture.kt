package jp.co.soramitsu.wallet.impl.data.network.blockchain

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.ConcurrentHashMap
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionJournal
import jp.co.soramitsu.wallet.impl.domain.CrossChainSubmissions

/** How the retry regression test builds the source; the only part that differs from 05b432b9d. */
internal fun retryTestSubstrateSource(chain: Chain, node: FakeSubstrateNode): WssSubstrateSource {
    val extrinsicService = mockk<ExtrinsicService>()
    coEvery {
        extrinsicService.submitTrackedTransferForWallet(chain, any(), any(), any(), any(), any(), any(), any())
    } coAnswers { node.submitTracked(arg(3)) }
    val transfers = GatedSubstrateTransfers(
        CrossChainSubmissions(CrossChainSubmissionJournal(substrateRecordStore()), node.finality()),
        extrinsicService
    ) { _, _ -> 1L }
    return WssSubstrateSource(mockk(), mockk(), extrinsicService, transfers)
}

/** Durable records kept in [values], as one process sees them. */
internal fun substrateRecordStore(values: MutableMap<String, String> = ConcurrentHashMap()): Preferences = mockk {
    every { durableStorageIdentity } returns values
    every { getString(any()) } answers { values[firstArg()] }
    every { replaceStringsDurably(any(), any()) } answers {
        secondArg<Set<String>>().forEach(values::remove)
        values.putAll(firstArg<Map<String, String>>())
        true
    }
}

/** The finalized head and the sender's nonce in it, as the node reports them now. */
internal fun FakeSubstrateNode.finality(): FinalizedExtrinsicReader = mockk {
    coEvery { anchor(any()) } answers {
        FinalizedExtrinsicReader.Anchor("0x" + firstArg<String>().removePrefix("0x"), finalizedHead, "0x" + "bb".repeat(32))
    }
    coEvery { accountNonceAt(any(), any()) } answers { finalizedNonce }
}

/** Signs and sends once as ExtrinsicService does: window and nonce, durable bytes, one admitted output. */
internal fun FakeSubstrateNode.submitTracked(tracking: ExtrinsicSubmissionTracking): Result<String> = runCatching {
    try {
        tracking.validity(ExtrinsicValidity(finalizedHead, MORTAL_PERIOD))
        tracking.nonce(nextNonce)
        val signed = sign()
        val guard = tracking.guard(signed, INTENT, AllowAll)
        val hash = guard.runSubmissionIfAuthorized(INTENT) { submit(signed) }
        tracking.acknowledged(hash)
        hash
    } finally {
        tracking.finished()
    }
}

internal const val MORTAL_PERIOD = 64
private val INTENT = "aa".repeat(32)

private object AllowAll : MutationExecutionGuard {
    override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T = operation()
}
