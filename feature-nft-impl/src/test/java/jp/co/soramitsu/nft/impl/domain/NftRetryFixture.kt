package jp.co.soramitsu.nft.impl.domain

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendJournal
import kotlinx.coroutines.Dispatchers

/** How the retry regression test builds the interactor; the only part that differs from 05b432b9d. */
internal fun retryTestInteractor(
    accounts: AccountRepository,
    chains: ChainsRepository,
    pool: EthereumConnectionPool,
    journal: EvmSendJournal
) = NFTTransferInteractorImpl(accounts, chains, pool, journal, Dispatchers.Unconfined)
