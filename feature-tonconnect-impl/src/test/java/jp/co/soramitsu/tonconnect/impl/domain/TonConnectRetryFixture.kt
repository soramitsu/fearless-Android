package jp.co.soramitsu.tonconnect.impl.domain

import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.tonconnect.impl.data.TonConnectBridgeEventLedger
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TonSendJournal
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/** How the retry regression test builds the interactor; the only part that differs from 05b432b9d. */
internal fun retryTestTonConnectInteractor(
    chains: ChainsRepository,
    accounts: AccountRepository,
    keypairs: KeypairProvider,
    remote: TonRemoteSource,
    journal: TonSendJournal = TonSendJournal(tonConnectRecordStore()),
    now: () -> Long
) = TonConnectInteractorImpl(
    chains, accounts, keypairs, mockk(), mockk(relaxed = true), remote, keypairs, OkHttpClient(), OkHttpClient(),
    TonConnectBridgeEventLedger(mockk(relaxed = true)), currentTimeMillis = now, sendJournal = journal
)

/** Durable records kept in [values], as one process sees them. */
internal fun tonConnectRecordStore(values: MutableMap<String, String> = ConcurrentHashMap()): Preferences = mockk {
    every { getString(any()) } answers { values[firstArg()] }
    every { replaceStringsDurably(any(), any()) } answers {
        secondArg<Set<String>>().forEach(values::remove)
        values.putAll(firstArg<Map<String, String>>())
        true
    }
}
