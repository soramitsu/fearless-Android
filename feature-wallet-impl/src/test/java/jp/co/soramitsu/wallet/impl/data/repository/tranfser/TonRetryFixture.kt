package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.ConcurrentHashMap
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.coredb.dao.AssetDao
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TonSendJournal

/** How the retry regression test builds the service; the only part that differs from 05b432b9d. */
internal fun retryTestTonService(
    chain: Chain,
    keys: KeypairProvider,
    accounts: AccountRepository,
    remote: TonRemoteSource,
    dao: AssetDao
) = TonTransferService(chain, keys, accounts, remote, dao, TonSendJournal(tonRecordStore()))

/** Durable records kept in [values], as one process sees them. */
internal fun tonRecordStore(values: MutableMap<String, String> = ConcurrentHashMap()): Preferences = mockk {
    every { getString(any()) } answers { values[firstArg()] }
    every { replaceStringsDurably(any(), any()) } answers {
        secondArg<Set<String>>().forEach(values::remove)
        values.putAll(firstArg<Map<String, String>>())
        true
    }
}
