package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain

/** Sends a confirmed Substrate transfer. */
fun interface SubstrateTransferSubmitter {
    @Suppress("LongParameterList")
    suspend fun submit(
        accountId: ByteArray,
        chain: Chain,
        batchAll: Boolean,
        tip: BigInteger?,
        appId: BigInteger?,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String
}

/** Sends plain transfers of the selected wallet, signed with that wallet's own key. */
class GatedSubstrateTransfers(
    private val extrinsicService: ExtrinsicService,
    /** The id of the selected wallet, which must hold the sender account on the chain. */
    private val walletOwning: suspend (Chain, ByteArray) -> Long
) : SubstrateTransferSubmitter {
    override suspend fun submit(
        accountId: ByteArray,
        chain: Chain,
        batchAll: Boolean,
        tip: BigInteger?,
        appId: BigInteger?,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String = extrinsicService.submitExtrinsicForWallet(
        chain = chain,
        accountId = accountId,
        walletId = walletOwning(chain, accountId),
        useBatchAll = batchAll,
        tip = tip,
        appId = appId,
        formExtrinsic = formExtrinsic
    ).getOrThrow()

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
