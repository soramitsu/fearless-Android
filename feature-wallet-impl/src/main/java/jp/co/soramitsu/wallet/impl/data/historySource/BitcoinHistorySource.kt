package jp.co.soramitsu.wallet.impl.data.historySource

import java.math.BigInteger
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.common.data.model.CursorPage
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionHistoryException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionHistorySync
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.fearless_utils.runtime.AccountId
import jp.co.soramitsu.runtime.ext.universalWalletBitcoinIndexerNetwork
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.BitcoinWalletScan
import jp.co.soramitsu.wallet.impl.data.network.subquery.ExplorerOnlyHistoryException
import jp.co.soramitsu.wallet.impl.domain.interfaces.TransactionFilter
import jp.co.soramitsu.wallet.impl.domain.model.Operation
import kotlin.time.DurationUnit
import kotlin.time.toDuration
import kotlinx.coroutines.CancellationException

class BitcoinHistorySource(
    private val historySync: BitcoinTransactionHistorySync,
    private val historyUrl: String,
    private val accounts: AccountRepository? = null,
    private val wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts? = null
) : HistorySource {

    override suspend fun getOperations(
        pageSize: Int,
        cursor: String?,
        filters: Set<TransactionFilter>,
        accountId: AccountId,
        chain: Chain,
        chainAsset: Asset,
        accountAddress: String
    ): CursorPage<Operation> {
        if (pageSize <= 0 || TransactionFilter.TRANSFER !in filters || !chainAsset.symbol.equals(BITCOIN_SYMBOL, ignoreCase = true)) {
            return CursorPage(null, emptyList())
        }

        return try {
            val network = requireNotNull(chain.universalWalletBitcoinIndexerNetwork())
            val scan = accounts?.let { BitcoinWalletScan(chain) }
            val page = if (scan != null) {
                // A locked history refresh must not replace a complete cached page with one address.
                scan.requireCurrent()
                val selected = accounts.getSelectedMetaAccount()
                require(selected.address(chain) == accountAddress && selected.accountId(chain).contentEquals(accountId))
                val selection = wrappedAccounts?.read(selected.id, chain.id, accountAddress)
                fun checkScan() {
                    scan.requireCurrent()
                    selection?.let { wrappedAccounts?.requireCurrent(it) }
                }
                val inventory = scan.root(accounts, selected.id, accountAddress)?.let { root ->
                    historySync.discovery.discoverAccount(
                        root.mnemonic, root.passphrase, scan.network, historyUrl,
                        includeWrapped = selection?.enabled == true, requireCurrent = ::checkScan
                    )
                }
                historySync.accountHistory(
                    accountAddress, inventory, network, historyUrl, cursor, pageSize, ::checkScan
                )
            } else if (cursor.isNullOrBlank()) {
                historySync.historyWindow(
                    address = accountAddress,
                    network = network,
                    baseUrl = historyUrl
                )
            } else {
                historySync.history(
                    address = accountAddress,
                    network = network,
                    baseUrl = historyUrl,
                    lastSeenTxid = cursor
                )
            }
            scan?.requireCurrent()
            val visibleEntries = page.entries.take(pageSize)
            val observedAt = System.currentTimeMillis()
            val operations = visibleEntries.map { entry ->
                Operation(
                    id = entry.txid,
                    address = accountAddress,
                    time = if (!entry.confirmed && entry.timestamp == 0L) observedAt else
                        entry.timestamp.toDuration(DurationUnit.SECONDS).inWholeMilliseconds,
                    chainAsset = chainAsset,
                    type = Operation.Type.Transfer(
                        hash = entry.txid,
                        myAddress = accountAddress,
                        amount = BigInteger.valueOf(entry.amountSats),
                        receiver = entry.to,
                        sender = entry.from,
                        status = if (entry.confirmed) Operation.Status.COMPLETED else Operation.Status.PENDING,
                        fee = BigInteger.valueOf(entry.feeSats)
                    )
                )
            }

            CursorPage(
                nextCursor = when {
                    BitcoinTransactionHistorySync.isAccountCursor(page.nextLastSeenTxid) -> page.nextLastSeenTxid
                    visibleEntries.isEmpty() -> null
                    visibleEntries.size < page.entries.size -> visibleEntries.last().txid
                    else -> page.nextLastSeenTxid
                },
                items = operations
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: BitcoinTransactionHistoryException) {
            CursorPage(null, emptyList())
        } catch (_: Exception) {
            // Missing or conflicting pages cannot erase cached transfers or replace their cursor.
            throw ExplorerOnlyHistoryException()
        }
    }

    private companion object {
        const val BITCOIN_SYMBOL = "BTC"
    }
}
