package jp.co.soramitsu.wallet.impl.data.historySource

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionHistorySync
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.solana.SolanaTransactionHistorySync
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.subquery.OperationsHistoryApi
import jp.co.soramitsu.xnetworking.lib.datasources.txhistory.api.adapters.HistoryInfoRemoteLoader

class HistorySourceProvider(
    private val walletOperationsApi: OperationsHistoryApi,
    private val chainRegistry: ChainRegistry,
    private val historyInfoRemoteLoader: HistoryInfoRemoteLoader,
    private val tonRemoteSource: TonRemoteSource,
    private val bitcoinTransactionHistorySync: BitcoinTransactionHistorySync,
    private val solanaTransactionHistorySync: SolanaTransactionHistorySync,
    private val irohaToriiClient: IrohaToriiClient,
    private val accountRepository: AccountRepository? = null,
    private val wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts? = null
) {
    operator fun invoke(historyUrl: String, historyType: Chain.ExternalApi.Section.Type): HistorySource? {
        return when (historyType) {
            Chain.ExternalApi.Section.Type.SUBQUERY -> SubqueryHistorySource(walletOperationsApi, chainRegistry, historyUrl)
            Chain.ExternalApi.Section.Type.SORA -> SoraHistorySource(historyInfoRemoteLoader)
            Chain.ExternalApi.Section.Type.SUBSQUID -> SubsquidHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.GIANTSQUID -> GiantsquidHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.ETHERSCAN -> EtherscanHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.OKLINK -> OkLinkHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.BLOCKSCOUT -> BlockscoutHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.REEF -> ReefHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.KLAYTN -> KaiaScanHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.FIRE -> FireHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.VICSCAN -> VicscanHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.ZCHAINS -> ZchainsHistorySource(walletOperationsApi, historyUrl)
            Chain.ExternalApi.Section.Type.TON -> TonHistorySource(tonRemoteSource, historyUrl)
            Chain.ExternalApi.Section.Type.BITCOIN -> BitcoinHistorySource(bitcoinTransactionHistorySync, historyUrl, accountRepository, wrappedAccounts)
            Chain.ExternalApi.Section.Type.SOLANA -> SolanaHistorySource(solanaTransactionHistorySync, historyUrl)
            Chain.ExternalApi.Section.Type.IROHA -> IrohaHistorySource(irohaToriiClient, historyUrl)
            else -> null
        }
    }
}
