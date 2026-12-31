package jp.co.soramitsu.wallet.impl.domain.validation

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.common.utils.TON_BASE_FORWARD_AMOUNT
import jp.co.soramitsu.core.utils.utilityAsset
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.wallet.api.domain.TransferValidationResult
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletRepository
import jp.co.soramitsu.wallet.impl.domain.model.Asset
import jp.co.soramitsu.wallet.impl.domain.model.planksFromAmount
import java.math.BigInteger

class TonValidationChecksProvider(
    private val chainsRepository: ChainsRepository,
    private val accountRepository: AccountRepository,
    private val walletRepository: WalletRepository
) : ValidationChecksProvider {

    override suspend fun provide(
        amountInPlanks: BigInteger,
        asset: Asset,
        destinationAddress: String,
        fee: BigInteger
    ): Map<TransferValidationResult, Boolean> {
        val transferable = asset.transferableInPlanks
            ?: return mapOf(TransferValidationResult.BalanceUnavailable to true)
        val chainId = asset.token.configuration.chainId
        val chain = chainsRepository.getChain(chainId)

        val metaAccount = accountRepository.getSelectedMetaAccount()

        val accountId = metaAccount.accountId(chain)!!

        val utilityAsset = chain.utilityAsset?.let {
            walletRepository.getAsset(
                metaAccount.id,
                accountId,
                it,
                chain.minSupportedVersion
            )
        }

        val utilityAssetBalance = utilityAsset?.transferableInPlanks
            ?: return mapOf(TransferValidationResult.BalanceUnavailable to true)

        val throwInsufficientBalanceError = if (asset.token.configuration.isUtility) {
            amountInPlanks + fee > transferable
        } else {
            amountInPlanks > transferable
        }
        // A jetton transfer carries Toncoin for its own processing, on top of the network fee. A Toncoin payment needs no
        // more than its amount and fee, which the check above already covers.
        val requiredUtility = if (asset.token.configuration.isUtility) {
            fee
        } else {
            fee + utilityAsset.token.configuration.planksFromAmount(TON_BASE_FORWARD_AMOUNT)
        }

        return mapOf(
            TransferValidationResult.InsufficientBalance to throwInsufficientBalanceError,
            TransferValidationResult.InsufficientUtilityAssetBalance to (requiredUtility > utilityAssetBalance)
        )
    }
}
