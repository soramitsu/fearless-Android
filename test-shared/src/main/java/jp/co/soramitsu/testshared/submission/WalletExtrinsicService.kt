@file:OptIn(UngatedSubmission::class)

package jp.co.soramitsu.testshared.submission

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.AccountHoldJournal
import jp.co.soramitsu.common.submission.AccountSubmissionGate
import jp.co.soramitsu.common.submission.EarlierSubmissions
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionGate
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionTracking
import jp.co.soramitsu.core.extrinsic.MutationExecutionGuard
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.core.rpc.RpcCalls
import jp.co.soramitsu.core.rpc.UngatedSubmission
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences

/** The app's submission path to [node]: the real service and gate, with the records in [preferences]. */
fun walletExtrinsicService(
    node: ExtrinsicNode,
    preferences: Preferences = InMemoryKeyringPreferences(),
    earlier: EarlierSubmissions = EarlierSubmissions { emptyList() }
): ExtrinsicService = ExtrinsicService(
    rpcCalls = mockk<RpcCalls> {
        coEvery { estimateExtrinsicFee(any(), any()) } returns ExtrinsicNode.FEE
        coEvery { submitAuthorizedExtrinsic(any(), any(), any(), any()) } coAnswers {
            node.connect()
            arg<MutationExecutionGuard>(2).runSubmissionIfAuthorized(arg(3)) { node.receive(secondArg()) }
        }
    },
    keypairProvider = node.keys,
    extrinsicBuilderFactory = node.builders,
    gate = accountSubmissionGate(node, preferences, earlier)
)

/** The app's gate, reading the finalized state from [node] and its records from [preferences]. */
fun accountSubmissionGate(
    node: ExtrinsicNode,
    preferences: Preferences = InMemoryKeyringPreferences(),
    earlier: EarlierSubmissions = EarlierSubmissions { emptyList() }
) = AccountSubmissionGate(AccountHoldJournal(preferences), node.finality(), earlier, submissionMessages())

/** The finalized head and the account's nonce in it, as the node reports them now. */
fun ExtrinsicNode.finality(): FinalizedExtrinsicReader = mockk {
    coEvery { finalizedNonce(any(), any()) } answers {
        val account = secondArg<ByteArray>().toHexString(withPrefix = false)
        FinalizedExtrinsicReader.FinalizedNonce(finalizedHead, this@finality.finalizedNonce(account))
    }
    coEvery { search(any(), any(), any(), any(), any()) } answers {
        FinalizedExtrinsicReader.SearchResult(mockk<FinalizedExtrinsicReader.Inclusion>().takeIf { secondArg<String>() in finalizedBytes }, null, 1)
    }
}

/** The texts of the outcomes, told apart by the constants of [ExtrinsicNode]. */
fun submissionMessages(): ResourceManager = mockk {
    every { getString(R.string.send_prior_unresolved) } returns ExtrinsicNode.UNRESOLVED
    every { getString(R.string.success_message_transaction_sent) } returns ExtrinsicNode.SENT
    every { getString(R.string.send_solana_prior_unverified) } returns ExtrinsicNode.unverified("").trimEnd()
    every { getString(R.string.send_prior_went_through, *anyVararg()) } answers {
        ExtrinsicNode.wentThrough(secondArg<Array<Any>>().single().toString())
    }
    every { getString(R.string.signing_transaction_unconfirmed, *anyVararg()) } answers {
        ExtrinsicNode.unconfirmed(secondArg<Array<Any>>().single().toString())
    }
}

/** Admits everything and records nothing, for tests whose subject is not the account's record. */
object PassThroughSubmissionGate : ExtrinsicSubmissionGate {
    private val untracked = object : ExtrinsicSubmissionTracking {
        override fun guard(signedExtrinsic: String, intent: String, authority: MutationExecutionGuard) = authority
        override fun acknowledged(transactionHash: String) = Unit
        override fun finished() = Unit
    }

    override suspend fun submit(chainId: String, accountId: ByteArray, send: suspend (ExtrinsicSubmissionTracking) -> String) =
        send(untracked)

    override suspend fun settled(chainId: String, accountId: ByteArray, transactionHash: String, executed: Boolean) = Unit
}
