package jp.co.soramitsu.wallet.impl.data.network.blockchain.balance

import android.annotation.SuppressLint
import android.util.Log
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.account.api.domain.model.hasChainAccount
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinAccountBalanceSyncResult
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinBalanceSync
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.storage.envelope.WalletSecretLockedException
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess
import jp.co.soramitsu.common.model.AssetDiscoveryCoverage
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.coredb.model.AssetBalanceUpdateItem
import jp.co.soramitsu.runtime.ext.normalizedBitcoinAddress
import jp.co.soramitsu.runtime.ext.universalWalletBitcoinIndexerNetwork
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.api.data.BalanceLoader
import jp.co.soramitsu.wallet.impl.data.network.blockchain.updaters.BalanceUpdateTrigger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.CancellationException
import java.math.BigInteger

@SuppressLint("LogNotTimber")
class BitcoinBalanceLoader(
    chain: Chain,
    private val bitcoinIndexerClient: BitcoinIndexerClient,
    private val bitcoinBalanceSync: BitcoinBalanceSync? = null,
    private val accountRepository: AccountRepository? = null,
    private val scanStateStore: NetworkScanStateStore? = null,
    private val wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts? = null
) : BalanceLoader(chain) {

    private val trigger = BalanceUpdateTrigger.observe()
    private val tag = "BitcoinBalanceLoader (${chain.name})"

    override suspend fun loadBalance(metaAccounts: Set<MetaAccount>): List<AssetBalanceUpdateItem> {
        return supervisorScope {
            val balancesDeferred = metaAccounts.map { metaAccount ->
                async {
                    loadNativeBalance(metaAccount)
                }
            }

            balancesDeferred.awaitAll().filterNotNull()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun subscribeBalance(metaAccount: MetaAccount): Flow<BalanceLoaderAction> {
        return trigger.onStart { emit(null) }.flatMapLatest { triggeredChainId ->
            channelFlow {
                val specificChainTriggered = triggeredChainId != null
                val currentChainTriggered = triggeredChainId == chain.id

                if (specificChainTriggered && currentChainTriggered.not()) return@channelFlow

                coroutineScope {
                    val balance = loadNativeBalance(metaAccount) ?: return@coroutineScope
                    val asset = nativeBitcoinAsset() ?: return@coroutineScope
                    send(BalanceLoaderAction.UpdateOrInsertBalance(balance, asset))
                }
            }
        }
    }

    private suspend fun loadNativeBalance(metaAccount: MetaAccount): AssetBalanceUpdateItem? {
        if (!metaAccount.hasChainAccount(chain.id)) return null
        val asset = nativeBitcoinAsset() ?: return null
        val accountId = metaAccount.accountId(chain) ?: return null
        val address = metaAccount.address(chain)?.let(chain::normalizedBitcoinAddress) ?: return null
        val network = chain.universalWalletBitcoinIndexerNetwork() ?: return null
        val baseUrl = chain.externalApi?.history?.url

        // Wallet secrets are sealed under the PIN (4.3.2): read the root only in an unlocked session.
        // A view-only session never reads it, so it keeps the address-only balance.
        val canReadSecrets = accountRepository != null && awaitSecretAccess()
        val scan = if (canReadSecrets) {
            runCatching { BitcoinWalletScan(chain) }.getOrNull() ?: return null
        } else null
        val selection = wrappedAccounts?.read(metaAccount.id, chain.id, address)
        fun checkScan() {
            scan?.requireCurrent()
            selection?.let { wrappedAccounts?.requireCurrent(it) }
        }
        val root = try {
            scan?.root(requireNotNull(accountRepository), metaAccount.id, address)
        } catch (error: CancellationException) {
            throw error
        } catch (_: WalletSecretLockedException) {
            return null
        } catch (_: Exception) {
            // A failed root read cannot turn a previously complete balance into an address-only zero.
            scanStateStore?.scanFailed(metaAccount.id, chain.id, AssetDiscoveryCoverage.Limited, "Bitcoin root unavailable")
            return null
        }
        val coverage = if (root != null) AssetDiscoveryCoverage.Complete else AssetDiscoveryCoverage.Limited
        scanStateStore?.scanStarted(metaAccount.id, chain.id, coverage)

        val balance = try {
            if (root != null && scan != null) {
                val account = jp.co.soramitsu.common.data.network.bitcoin.BitcoinSpendableAccountScanner(bitcoinIndexerClient).scan(
                    root.mnemonic, address, scan.network, baseUrl, passphrase = root.passphrase,
                    includeWrapped = selection?.enabled == true, requireCurrent = ::checkScan
                )
                BigInteger.valueOf(account.totalSats) to BigInteger.valueOf(account.spendableSats)
            } else {
                checkScan()
                val total = bitcoinIndexerClient.address(address, network, baseUrl).validatedTotalSats(expectedAddress = address)
                checkScan()
                val coins = jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSelector().spendableUtxos(
                    jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSource(address),
                    bitcoinIndexerClient.utxos(address, network, baseUrl), network, includeUnconfirmed = false)
                val spendable = coins.fold(BigInteger.ZERO) { sum, coin -> sum + BigInteger.valueOf(coin.valueSats) }
                require(spendable <= total) { INVALID_BALANCE_PAYLOAD }
                checkScan()
                total to spendable
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            runCatching { Log.d(tag, "bitcoin balance scan failed") }
            scanStateStore?.scanFailed(
                metaAccount.id,
                chain.id,
                coverage,
                error.message ?: error::class.simpleName
            )
            null
        } ?: return null

        try {
            checkScan()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return null
        }
        scanStateStore?.scanSucceeded(metaAccount.id, chain.id, coverage)

        return AssetBalanceUpdateItem(
            metaId = metaAccount.id,
            chainId = chain.id,
            accountId = accountId,
            id = asset.id,
            freeInPlanks = balance.first,
            miscFrozenInPlanks = balance.first - balance.second,
            feeFrozenInPlanks = balance.first - balance.second
        )
    }

    /** Suspends until the PIN unlocked the session; false right away for a view-only session. */
    private suspend fun awaitSecretAccess(): Boolean {
        combine(WalletSessionLock.locked, WalletViewOnlyAccess.enabled) { locked, viewOnly -> !locked || viewOnly }
            .first { it }
        return !WalletSessionLock.isLocked()
    }

    private fun nativeBitcoinAsset(): Asset? {
        return chain.assets.firstOrNull { asset ->
            asset.isNative == true && asset.symbol.equals(BITCOIN_SYMBOL, ignoreCase = true)
        } ?: chain.assets.firstOrNull { asset ->
            asset.isUtility && asset.symbol.equals(BITCOIN_SYMBOL, ignoreCase = true)
        }
    }

    private fun BitcoinAccountBalanceSyncResult.validatedTotalSats(): BigInteger {
        require(confirmedSats >= 0 && totalSats >= 0) {
            INVALID_BALANCE_PAYLOAD
        }
        val total = BigInteger.valueOf(confirmedSats).add(BigInteger.valueOf(mempoolSats))
        require(total == BigInteger.valueOf(totalSats)) { INVALID_BALANCE_PAYLOAD }
        return total
    }

    private fun BitcoinEsploraAddress.validatedTotalSats(expectedAddress: String): BigInteger {
        require(address == expectedAddress) { INVALID_BALANCE_PAYLOAD }
        val confirmed = chainStats.validatedNetSats()
        val mempool = mempoolStats.validatedNetSats()
        require(confirmed.signum() >= 0 && confirmed.add(mempool).signum() >= 0) { INVALID_BALANCE_PAYLOAD }

        return confirmed.add(mempool)
    }

    private fun BitcoinEsploraStats.validatedNetSats(): BigInteger {
        require(
            fundedTxoCount >= 0 &&
                fundedTxoSum >= 0 &&
                spentTxoCount >= 0 &&
                spentTxoSum >= 0 &&
                txCount >= 0
        ) { INVALID_BALANCE_PAYLOAD }
        return BigInteger.valueOf(fundedTxoSum).subtract(BigInteger.valueOf(spentTxoSum))
    }

    private companion object {
        const val BITCOIN_SYMBOL = "BTC"
        const val INVALID_BALANCE_PAYLOAD = "Invalid Bitcoin balance payload"
    }
}
