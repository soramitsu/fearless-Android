package jp.co.soramitsu.walletconnect.impl.presentation

import io.mockk.mockk
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendJournal

/** How the retry regression test builds an interactor after a restart; the only part that differs from 05b432b9d. */
@Suppress("LongParameterList")
internal fun retryTestInteractor(
    chainsRepository: ChainsRepository,
    ethereumSource: EthereumRemoteSource,
    accountRepository: AccountRepository,
    keypairProvider: KeypairProvider,
    featureToggles: ProductFeatureToggleStore,
    sessionClient: WalletConnectSessionClient,
    pool: EthereumConnectionPool,
    requestStorage: Preferences,
    gateStorage: Preferences
): WalletConnectInteractorImpl {
    val gate = EvmSendJournal(gateStorage, pool, mockk(relaxed = true)).also { it.receiptRetryMillis = 0 }
    return WalletConnectInteractorImpl(
        chainsRepository = chainsRepository,
        ethereumSource = ethereumSource,
        accountRepository = accountRepository,
        keypairProvider = keypairProvider,
        runtimeSource = { null },
        broadcastJournal = WalletConnectBroadcastJournal(requestStorage, pool).also { it.receiptRetryMillis = 0 },
        transactionSender = PoolEvmTransactionSender(pool, gate),
        featureToggles = featureToggles,
        sessionClient = sessionClient,
        signedRequests = WalletConnectSignedRequests(),
        evmGate = gate
    )
}
