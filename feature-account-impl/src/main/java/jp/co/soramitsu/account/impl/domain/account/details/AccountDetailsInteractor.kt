package jp.co.soramitsu.account.impl.domain.account.details

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.interfaces.AssetNotNeedAccountUseCase
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.account.api.domain.model.hasChainAccount
import jp.co.soramitsu.account.api.domain.model.hasEthereum
import jp.co.soramitsu.account.api.domain.model.hasSubstrate
import jp.co.soramitsu.account.api.domain.model.hasTon
import jp.co.soramitsu.account.api.domain.model.supportedEcosystems
import jp.co.soramitsu.account.impl.domain.account.details.AccountInChain.From
import jp.co.soramitsu.common.data.secrets.v2.ChainAccountSecrets
import jp.co.soramitsu.common.list.GroupedList
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.model.WalletAssetKey
import jp.co.soramitsu.common.model.WalletEcosystem
import jp.co.soramitsu.common.utils.flowOf
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.coredb.dao.emptyAccountIdValue
import jp.co.soramitsu.runtime.ext.isUniversalWalletBitcoin
import jp.co.soramitsu.runtime.ext.isUniversalWalletIroha
import jp.co.soramitsu.runtime.ext.isUniversalWalletSolana
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.defaultChainSort
import jp.co.soramitsu.fearless_utils.scale.EncodableStruct
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull

class AccountDetailsInteractor(
    private val accountRepository: AccountRepository,
    private val chainRegistry: ChainRegistry,
    private val assetNotNeedAccountUseCase: AssetNotNeedAccountUseCase
) {

    suspend fun getMetaAccount(metaId: Long): MetaAccount {
        return accountRepository.getMetaAccount(metaId)
    }

    fun lightMetaAccountFlow(metaId: Long) =
        accountRepository.lightMetaAccountFlow(metaId)

    suspend fun hasReplacedAccounts(metaId: Long, type: WalletEcosystem): Boolean {
        val wallet = getMetaAccount(metaId)
        return wallet.chainAccounts.values.mapNotNull { it.chain }.any {
            if (it.isEthereumChain) {
                type == WalletEcosystem.Ethereum
            } else {
                type == WalletEcosystem.Substrate
            }
        }
    }

    fun getChainProjectionsFlow(metaId: Long): Flow<GroupedList<From, AccountInChain>> {
        return combine(
            flowOf { getMetaAccount(metaId) },
            flowOf { chainRegistry.getChains() }.map { it.sortedWith(chainSort()) },
            assetNotNeedAccountUseCase.getAssetsMarkedNotNeedFlow(metaId)
        ) { metaAccount, chains, assetsMarkedNotNeed ->
            chains.flatMap { chain ->
                chain.assets.map { chainAsset ->
                    val markedNotNeed = assetsMarkedNotNeed.contains(
                        WalletAssetKey(metaId, chain.id, emptyAccountIdValue, chainAsset.id)
                    )
                    createAccountInChain(metaAccount, chain, markedNotNeed)
                }
            }
                .distinctBy { it.from to it.chain.id to it.projection?.address }
                .groupBy(AccountInChain::from)
                .toSortedMap(compareBy { it.name })
        }
    }

    fun getChainProjectionsFlow(metaId: Long, type: WalletEcosystem): Flow<GroupedList<From, AccountInChain>> {
        return combine(
            flowOf { getMetaAccount(metaId) },
            flowOf { chainRegistry.getChains() }//.map { it.sortedWith(chainSort()) },
        ) { metaAccount, chains ->
            val offlineAccount = offlineNexusAccount(metaAccount)?.takeIf {
                type == WalletEcosystem.Iroha && chains.none { chain -> chain.isMinamotoDefinition() }
            }
            val chainAccounts = chains.filter { chain ->
                chain.walletEcosystem() == type &&
                    (chain.id.lowercase() !in UniversalWalletRegistry.nexus.chainIds || chain.hasMinamotoAccount(metaAccount))
            }.map { chain ->
                createAccountInChain(metaAccount, chain, false)
            }.filter {
                it.hasAccount
            }
            (chainAccounts + listOfNotNull(offlineAccount)).groupBy(AccountInChain::from)
                .toSortedMap(compareBy { it.name })
        }
    }

    fun getChainAccountsSummaryFlow(metaId: Long): Flow<List<Pair<WalletEcosystem, Int>>> {
        return combine(
            flowOf { getMetaAccount(metaId) },
            flowOf { chainRegistry.getChains() }
        ) { metaAccount, chains ->
            val needsOfflineNexus = chains.none { it.isMinamotoDefinition() } && offlineNexusAccount(metaAccount) != null
            val grouped = chains.filterNot { chain ->
                chain.id.lowercase() in UniversalWalletRegistry.nexus.chainIds && !chain.hasMinamotoAccount(metaAccount)
            }.filter { chain ->
                when (chain.walletEcosystem()) {
                    WalletEcosystem.Substrate -> metaAccount.hasSubstrate
                    WalletEcosystem.Ethereum -> metaAccount.hasEthereum
                    WalletEcosystem.Ton -> metaAccount.hasTon
                    WalletEcosystem.Bitcoin,
                    WalletEcosystem.Solana,
                    WalletEcosystem.Iroha -> false
                } || metaAccount.hasChainAccount(chain.id)
            }.groupBy { chain ->
                chain.walletEcosystem()
            }
            Triple(metaAccount, grouped, needsOfflineNexus)
        }.mapNotNull { (metaAccount, grouped, needsOfflineNexus) ->
            val supported = metaAccount.supportedEcosystems()
            val summary = WALLET_ECOSYSTEM_SORT_ORDER.mapNotNull { ecosystem ->
                val count = grouped[ecosystem].orEmpty().size +
                    if (ecosystem == WalletEcosystem.Iroha && needsOfflineNexus) 1 else 0
                when {
                    ecosystem in supported -> ecosystem to count
                    count > 0 -> ecosystem to count
                    else -> null
                }
            }

            summary.takeIf { it.isNotEmpty() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun hasChainsWithNoAccount() = accountRepository.selectedMetaAccountFlow()
        .flatMapLatest { metaAccount ->
            combine(
                flowOf { chainRegistry.getChains() }.map { chains ->
                    chains.filter { chain ->
                        if (metaAccount.supportedEcosystems().contains(WalletEcosystem.Ton)) {
                            chain.ecosystem == Ecosystem.Ton
                        } else {
                            true
                        }
                    }
                }.map { it.sortedWith(chainSort()) },
                assetNotNeedAccountUseCase.getAssetsMarkedNotNeedFlow(metaAccount.id)
            ) { chains, assetsMarkedNotNeed ->
                chains.any { chain ->
                    chain.assets.any { chainAsset ->
                        val markedNotNeed = assetsMarkedNotNeed.contains(
                            WalletAssetKey(metaAccount.id, chain.id, emptyAccountIdValue, chainAsset.id)
                        )
                        val hasAccount = !chain.isEthereumBased || metaAccount.ethereumPublicKey != null || metaAccount.hasChainAccount(chain.id)
                        hasAccount.not() && markedNotNeed.not()
                    }
                }
            }
        }

    private fun createAccountInChain(metaAccount: MetaAccount, chain: Chain, markedNotNeed: Boolean): AccountInChain {
        val address = metaAccount.address(chain)
        val accountId = metaAccount.accountId(chain)

        val projection = when {
            address == null || accountId == null -> null
            else -> AccountInChain.Projection(address, accountId)
        }
        // Stored per network, but derived from the wallet's own phrase, which restores them.
        val isDerived = chain.isUniversalWalletBitcoin() || chain.isUniversalWalletSolana() || chain.isUniversalWalletIroha()
        val hasAccount = if (isDerived) {
            metaAccount.hasChainAccount(chain.id) && projection != null
        } else {
            !chain.isEthereumBased || metaAccount.ethereumPublicKey != null || metaAccount.hasChainAccount(chain.id)
        }
        return AccountInChain(
            chain = chain,
            projection = projection,
            from = when {
                metaAccount.hasChainAccount(chain.id) -> if (isDerived) From.META_ACCOUNT else From.CHAIN_ACCOUNT
                !hasAccount && !markedNotNeed -> From.ACCOUNT_WO_ADDRESS
                else -> From.META_ACCOUNT
            },
            name = null,
            hasAccount = hasAccount,
            markedAsNotNeed = markedNotNeed
        )
    }

    suspend fun getChainAccountSecret(metaId: Long, chainId: ChainId): EncodableStruct<ChainAccountSecrets>? {
        return accountRepository.getChainAccountSecrets(metaId, chainId)
    }

    private fun Chain.isMinamotoDefinition(): Boolean =
        id in UniversalWalletRegistry.nexus.chainIds && externalApi?.history?.type == Chain.ExternalApi.Section.Type.IROHA &&
            externalApi?.history?.url == UniversalWalletRegistry.nexus.toriiBaseUrl &&
            UniversalWalletRegistry.nexus.nativeAsset.id in assetsById

    // Once the catalog has Minamoto, only show an enrolled, internally consistent Minamoto key.
    private fun Chain.hasMinamotoAccount(wallet: MetaAccount): Boolean =
        isMinamotoDefinition() && wallet.hasChainAccount(id) && offlineNexusAccount(wallet) != null

    private fun chainSort() = compareBy<Chain> { it.id.defaultChainSort() }
        .thenBy { it.name }

    private fun Chain.walletEcosystem(): WalletEcosystem {
        return when {
            isUniversalWalletBitcoin() -> WalletEcosystem.Bitcoin
            isUniversalWalletSolana() -> WalletEcosystem.Solana
            isUniversalWalletIroha() -> WalletEcosystem.Iroha
            ecosystem == Ecosystem.Ton -> WalletEcosystem.Ton
            ecosystem == Ecosystem.Ethereum || ecosystem == Ecosystem.EthereumBased -> WalletEcosystem.Ethereum
            else -> WalletEcosystem.Substrate
        }
    }

    private companion object {
        val WALLET_ECOSYSTEM_SORT_ORDER = listOf(
            WalletEcosystem.Substrate,
            WalletEcosystem.Ethereum,
            WalletEcosystem.Ton,
            WalletEcosystem.Bitcoin,
            WalletEcosystem.Solana,
            WalletEcosystem.Iroha
        )
    }
}
