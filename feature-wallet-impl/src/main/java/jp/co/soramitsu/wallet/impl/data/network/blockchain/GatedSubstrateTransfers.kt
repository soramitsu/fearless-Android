package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionJournal
import jp.co.soramitsu.wallet.impl.domain.CrossChainSubmissions
import jp.co.soramitsu.wallet.impl.domain.model.Transfer

/** Sends a confirmed Substrate transfer. */
fun interface SubstrateTransferSubmitter {
    @Suppress("LongParameterList")
    suspend fun submit(
        accountId: ByteArray,
        chain: Chain,
        transfer: Transfer,
        batchAll: Boolean,
        tip: BigInteger?,
        appId: BigInteger?,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String
}

/**
 * Plain transfers of the selected wallet go through the sender's one-unresolved-send record, signed with the wallet's
 * own key and sent once: the record keeps the bytes, nonce and validity window until the outcome is known.
 */
class GatedSubstrateTransfers(
    private val submissions: CrossChainSubmissions,
    private val extrinsicService: ExtrinsicService,
    /** The id of the selected wallet, which must hold the sender account on the chain. */
    private val walletOwning: suspend (Chain, ByteArray) -> Long
) : SubstrateTransferSubmitter {
    override suspend fun submit(
        accountId: ByteArray,
        chain: Chain,
        transfer: Transfer,
        batchAll: Boolean,
        tip: BigInteger?,
        appId: BigInteger?,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String {
        val walletId = walletOwning(chain, accountId)
        val details = CrossChainSubmissionJournal.Details(
            destinationChainId = chain.id,
            assetId = transfer.chainAsset.id,
            symbol = transfer.chainAsset.symbol,
            precision = transfer.chainAsset.precision,
            recipient = transfer.recipient,
            amountInPlanks = transfer.amountInPlanks
        )
        return submissions.sendTransfer(submissions.scope(walletId, chain, accountId), details) { tracking ->
            extrinsicService.submitTrackedTransferForWallet(
                chain = chain,
                accountId = accountId,
                walletId = walletId,
                tracking = tracking,
                useBatchAll = batchAll,
                tip = tip,
                appId = appId,
                formExtrinsic = formExtrinsic
            ).getOrThrow()
        }
    }

    companion object {
        /** The selected wallet, when it still holds the reviewed sender account. */
        fun selectedWallet(accounts: AccountRepository): suspend (Chain, ByteArray) -> Long = { chain, accountId ->
            val wallet = accounts.getSelectedMetaAccount()
            check(wallet.accountId(chain)?.contentEquals(accountId) == true) {
                "The selected wallet changed after the transfer was reviewed"
            }
            wallet.id
        }
    }
}
