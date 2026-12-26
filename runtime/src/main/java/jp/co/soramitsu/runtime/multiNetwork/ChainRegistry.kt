package jp.co.soramitsu.runtime.multiNetwork

import jp.co.soramitsu.runtime.ext.isUniversalWalletBitcoin
import jp.co.soramitsu.runtime.ext.isUniversalWalletIroha
import jp.co.soramitsu.runtime.ext.isUniversalWalletSolana

import android.util.Log
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.common.domain.NetworkStateService
import jp.co.soramitsu.common.utils.diffed
import jp.co.soramitsu.common.utils.failure
import jp.co.soramitsu.common.utils.mapList
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.IChain
import jp.co.soramitsu.core.runtime.ChainConnection
import jp.co.soramitsu.core.runtime.IChainRegistry
import jp.co.soramitsu.coredb.dao.AssetReadOnlyCache
import jp.co.soramitsu.coredb.dao.ChainDao
import jp.co.soramitsu.coredb.model.chain.ChainNodeLocal
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainSyncService
import jp.co.soramitsu.runtime.assethub.AssetHubStaking
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.mapChainLocalToChainOrNull
import jp.co.soramitsu.runtime.multiNetwork.chain.mapNodeLocalToNode
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.NodeId
import jp.co.soramitsu.runtime.multiNetwork.configurator.ChainEnvironmentConfiguratorProvider
import jp.co.soramitsu.runtime.multiNetwork.connection.ConnectionPool
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.runtime.multiNetwork.runtime.RuntimeProvider
import jp.co.soramitsu.runtime.multiNetwork.runtime.RuntimeProviderPool
import jp.co.soramitsu.runtime.multiNetwork.runtime.RuntimeSubscriptionPool
import jp.co.soramitsu.runtime.multiNetwork.runtime.RuntimeSyncService
import jp.co.soramitsu.runtime.multiNetwork.tokengroups.PortfolioVisibility
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/**
 * Holds the active runtime provider and connection for a chain.
 */
data class ChainService(
    val runtimeProvider: RuntimeProvider,
    val connection: ChainConnection
)

/**
 * Selects connection/runtime work from current user needs and supported live features only.
 * Historical crowdloan flags are deliberately absent and cannot activate a network.
 *
 * [chainIdsNeedingSync] are the chains holding an explicitly shown or a funded asset, so every
 * balance the portfolio shows or reports keeps a live subscription, and the chains a user is
 * receiving on (ChainRegistry.watchForDeposits). A ranked testnet is not popular:
 * it syncs through such an asset, or because a live feature offers it (Westend is a staking network).
 */
internal fun selectChainsForBackgroundSync(
    chains: List<Chain>,
    chainIdsNeedingSync: Set<ChainId>,
    isTestnet: (Chain) -> Boolean = Chain::isTestNet
): List<Chain> {
    val popularChains = chains.filter { it.rank != null && !isTestnet(it) }
    val enabledChains = chains.filter { it.id in chainIdsNeedingSync }
    val chainsWithStaking = chains.filter { chain ->
        chain.assets.any { asset ->
            asset.staking == Asset.StakingType.PARACHAIN ||
                asset.staking == Asset.StakingType.RELAYCHAIN ||
                asset.supportStakingPool
        }
    }
    val requiredIdentityChainIds = chains.mapNotNull(Chain::identityChain).toSet()
    val identityHolders = chains.filter { it.id in requiredIdentityChainIds }
    // Hub staking reads its era clock (Babe and Session) from the relay chain.
    val stakingClockIds = chainsWithStaking.mapNotNull { AssetHubStaking.relay(it.id) }.toSet()
    val stakingClocks = chains.filter { it.id in stakingClockIds }

    return (popularChains + enabledChains + chainsWithStaking + identityHolders + stakingClocks)
        .distinctBy(Chain::id)
        .filter { it.nodes.isNotEmpty() || it.isUniversalWalletBitcoin() || it.isUniversalWalletIroha() }
}

/**
 * Whether reading this chain's balances needs a registry connection: a Substrate runtime or an EVM
 * client. Bitcoin, Solana and Iroha are read over their own HTTP clients, even where the catalog
 * stores them as Substrate with a node, and TON needs no registry connection either.
 */
fun Chain.needsRegistryConnection(): Boolean =
    nodes.isNotEmpty() &&
        ecosystem in REGISTRY_CONNECTION_ECOSYSTEMS &&
        !isUniversalWalletBitcoin() && !isUniversalWalletSolana() && !isUniversalWalletIroha()

private val REGISTRY_CONNECTION_ECOSYSTEMS = setOf(Ecosystem.Substrate, Ecosystem.Ethereum, Ecosystem.EthereumBased)

/**
 * Central registry coordinating chain runtimes, connections, and sync lifecycle.
 *
 * Responsibilities:
 * - Tracks the set of chains to keep in-sync (based on DB + enabled assets).
 * - Creates/removes runtime providers and websocket/EVM connections.
 * - Exposes flows for currently synced chains and nodes.
 * - Acknowledges explicit durable node commands through the shared database writer lane.
 */
class ChainRegistry @Inject constructor(
    private val runtimeProviderPool: RuntimeProviderPool,
    private val connectionPool: ConnectionPool,
    private val runtimeSubscriptionPool: RuntimeSubscriptionPool,
    private val chainDao: ChainDao,
    private val chainSyncService: ChainSyncService,
    private val runtimeSyncService: RuntimeSyncService,
    private val networkStateService: NetworkStateService,
    private val ethereumConnectionPool: EthereumConnectionPool,
    assetsCache: AssetReadOnlyCache,
    private val chainsRepository: ChainsRepository,
    private val chainEnvironmentConfiguratorProvider: ChainEnvironmentConfiguratorProvider,
    private val portfolioVisibility: PortfolioVisibility,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default
) : IChainRegistry {

    // Background scope for registry work; uses Default dispatcher + supervisor for isolation
    val scope = CoroutineScope(dispatcher + SupervisorJob())

    val syncedChains = MutableStateFlow<List<Chain>>(emptyList())

    // A known empty catalog must be observable, while subscribers still wait for
    // the first completed database snapshot rather than a synthetic initial value.
    private val observedCatalog = MutableStateFlow<List<Chain>?>(null)

    val currentChains = observedCatalog
        .filterNotNull()
        .distinctUntilChanged()
        .shareIn(scope, SharingStarted.Eagerly, replay = 1)

    // Chains a user is receiving on and how many watches hold each (see watchForDeposits).
    private val depositWatches = mutableMapOf<ChainId, Int>()
    private val depositWatchedChainIds = MutableStateFlow<Set<ChainId>>(emptySet())

    private val chainIdsNeedingSyncFlow = assetsCache.observeChainIdsNeedingSync()
        .onStart { emit(emptySet()) }
        .combine(depositWatchedChainIds) { needingSync, watched -> needingSync + watched }

    // Determines chains that should be actively synced based on popularity, shown or funded assets,
    // and presence of staking or identity requirements.
    private val chainsToSync = chainDao.joinChainInfoFlow()
        .map { chains -> chains.mapNotNull(::mapChainLocalToChainOrNull) }
        .combine(chainIdsNeedingSyncFlow) { chains, chainIdsNeedingSync ->
            selectChainsForBackgroundSync(
                chains = chains,
                chainIdsNeedingSync = chainIdsNeedingSync,
                isTestnet = portfolioVisibility::isTestnet
            )
        }
        .diffed()
        .flowOn(dispatcher)

    private val syncStarted = AtomicBoolean()

    // Who may disconnect a chain. The background-sync selection and every discovery lease are read
    // and changed under this lock, and so are the stops they decide (see withDiscoveryConnection).
    private val ownership = Mutex()

    // The chains the latest background-sync selection keeps; null until the first selection.
    private val selectedChainIds = MutableStateFlow<Set<ChainId>?>(null)

    // Discovery reads and retries in progress, by chain. Guarded by [ownership].
    private val discoveryLeases = mutableMapOf<ChainId, DiscoveryLease>()

    private val setupLocks = ConcurrentHashMap<ChainId, Mutex>()

    private class DiscoveryLease {
        var holders = 0

        // Disconnect when the last read ends unless the selection keeps the chain then: set when a
        // read connected it, or when the selection dropped it during a read.
        var stopOnRelease = false
    }

    // Note: call `syncUp()` to start observing/maintaining chain connections.

    /**
     * Starts observing DB changes and (re)configuring connections and runtimes accordingly.
     */
    fun syncUp() {
        if (!syncStarted.compareAndSet(false, true)) return
        try {
            chainsToSync.onEach { (removed, addedOrModified, all) ->
            coroutineScope {
                val addedIds = addedOrModified.map(Chain::id).toSet()
                val removedTrue = removed.filterNot { it.id in addedIds } // skip chains that are just updated

                // A discovery read never loses a connection this selection keeps, and a chain the
                // selection drops while a read uses it is disconnected when that read ends.
                ownership.withLock {
                    selectedChainIds.value = all.mapTo(HashSet(), Chain::id)
                    removedTrue.forEach { chain ->
                        val lease = discoveryLeases[chain.id]
                        if (lease != null) lease.stopOnRelease = true else stopChain(chain)
                    }
                }

                val syncDeferred = addedOrModified.map { chain ->
                    async {
                        try {
                            setupChain(chain)
                            networkStateService.notifyChainSyncSuccess(chain.id)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            networkStateService.notifyChainSyncProblem(chain.id)
                            Log.e("ChainRegistry", "Chain setup failed: ${error.javaClass.simpleName}")
                        }
                    }
                }

                syncDeferred.awaitAll()
                coroutineContext.job.invokeOnCompletion {
                    val errorMessage = it?.let { error -> "with error: ${error.javaClass.simpleName}" } ?: ""
                    Log.d("ChainRegistry", "chains sync completed $errorMessage")
                }
            }
            this@ChainRegistry.syncedChains.emit(all)
            observedCatalog.value = all

        }
                .launchIn(scope)
                .invokeOnCompletion { syncStarted.set(false) }
        } catch (error: Exception) {
            syncStarted.set(false)
            throw error
        }
    }

    /**
     * Stops and removes all resources for the given chain (EVM or Substrate).
     */
    fun stopChain(chain: Chain) {
        val chainId = chain.id
        if (chain.isEthereumChain) {
            ethereumConnectionPool.stop(chainId)
            return
        }
        runtimeProviderPool.removeRuntimeProvider(chainId)
        runtimeSubscriptionPool.removeSubscription(chainId)
        runtimeSyncService.unregisterChain(chainId)
        connectionPool.removeConnection(chainId)
    }

    /**
     * Applies environment-specific configuration and establishes connections/runtime providers.
     * Calls for one chain run one at a time: a concurrent second call would supersede the first
     * one's connection command, which then fails as "Runtime configuration was superseded".
     */
    suspend fun setupChain(chain: Chain) {
        setupLocks.getOrPut(chain.id) { Mutex() }.withLock {
            chainEnvironmentConfiguratorProvider.provide(chain).configure(chain)
        }
    }

    /**
     * Runs [block] while [chain] is connected, for a discovery read of a chain background sync may
     * not keep.
     *
     * A chain the current selection keeps stays the registry's: it is read on the registry's
     * connection and left connected. Any other chain is connected for the read and disconnected
     * when the read ends, unless the selection took it over meanwhile, as it does once the read
     * stores a funded balance. While the read runs, a selection change cannot disconnect the chain.
     */
    suspend fun <T> withDiscoveryConnection(chain: Chain, block: suspend () -> T): T =
        withLeasedConnection(chain, reconnect = false, block)

    /**
     * Sets [chain] up again for a user's retry and runs [block] while it is connected. A chain the
     * selection keeps stays connected, as before. Any other chain is held like a discovery read:
     * disconnected when [block] ends unless the selection took it over meanwhile, so a retry never
     * leaves a connection nobody owns.
     */
    suspend fun <T> withRetriedConnection(chain: Chain, block: suspend () -> T): T =
        withLeasedConnection(chain, reconnect = true, block)

    private suspend fun <T> withLeasedConnection(chain: Chain, reconnect: Boolean, block: suspend () -> T): T {
        val lease = ownership.withLock {
            discoveryLeases.getOrPut(chain.id) { DiscoveryLease() }.also { it.holders++ }
        }
        try {
            val selected = selectedChainIds.value?.contains(chain.id) == true
            if (reconnect || (!selected && !checkChainSyncedUp(chain))) {
                if (!selected) ownership.withLock { lease.stopOnRelease = true }
                setupChain(chain)
            }
            return block()
        } finally {
            withContext(NonCancellable) {
                ownership.withLock {
                    lease.holders--
                    if (lease.holders == 0) {
                        discoveryLeases.remove(chain.id)
                        if (lease.stopOnRelease && selectedChainIds.value?.contains(chain.id) != true) {
                            stopChain(chain)
                        }
                    }
                }
            }
        }
    }

    /**
     * Keeps [chainId] in background sync while the caller waits here (the Receive screen shows the
     * network's address) and for [lingerMillis] after, so a first deposit on a network background
     * sync does not otherwise keep is stored as it arrives, not at the next discovery sweep. A stored
     * deposit makes the network funded, and background sync keeps it; without one the network leaves
     * the selection when the watch ends and is disconnected like any network the selection drops.
     */
    suspend fun watchForDeposits(chainId: ChainId, lingerMillis: Long = DEPOSIT_WATCH_LINGER_MILLIS): Nothing {
        changeDepositWatch(chainId, delta = 1)
        try {
            awaitCancellation()
        } finally {
            scope.launch {
                try {
                    delay(lingerMillis)
                } finally {
                    changeDepositWatch(chainId, delta = -1)
                }
            }
        }
    }

    private fun changeDepositWatch(chainId: ChainId, delta: Int) = synchronized(depositWatches) {
        val count = depositWatches.getOrDefault(chainId, 0) + delta
        if (count > 0) depositWatches[chainId] = count else depositWatches.remove(chainId)
        depositWatchedChainIds.value = depositWatches.keys.toSet()
    }

    /** Waits at most [timeoutMillis] for background sync to keep [chainId]; true once it does. */
    suspend fun awaitBackgroundSync(chainId: ChainId, timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) {
            selectedChainIds.first { selected -> selected?.contains(chainId) == true }
        } != null

    /**
     * Verifies whether a chain currently has an active connection and (for Substrate) a runtime.
     */
    suspend fun checkChainSyncedUp(chain: Chain): Boolean {
        if (chain.isEthereumChain) {
            return ethereumConnectionPool.getOrNull(chain.id) != null
        }
        val runtime = runtimeProviderPool.getRuntimeProviderOrNull(chain.id)?.getOrNull()

        return connectionPool.getConnectionOrNull(chain.id) != null && runtime != null
    }

    suspend fun getAsset(chainId: ChainId, chainAssetId: String): Asset? {
        return getChain(chainId).assetsById[chainAssetId]
    }

    override suspend fun getChain(chainId: ChainId): Chain {
        return chainsRepository.getChain(chainId)
    }

    override suspend fun getChains(): List<Chain> {
        return chainsRepository.getChains()
    }

    fun nodesFlow(chainId: String) = chainDao.nodesFlow(chainId)
        .mapList(::mapNodeLocalToNode)

    /** Admit synchronously at the user-action boundary, before probes or queued work. */
    fun admitNodeMutation(chainId: ChainId): NodeMutation = NodeMutation(
        chainId,
        chainDao.endpointMutationLane,
        chainDao.endpointMutationLane.admit(listOf(chainId))
    )

    suspend fun switchNode(id: NodeId) = switchNode(admitNodeMutation(id.chainId), id)

    /** Acknowledges the durable selection; runtime convergence follows the database snapshot. */
    suspend fun switchNode(mutation: NodeMutation, id: NodeId) {
        mutation.requireCurrent(id.chainId, chainDao.endpointMutationLane)
        withContext(dispatcher) {
            chainDao.selectNode(mutation.operation, id.chainId, id.nodeUrl)
        }
    }

    suspend fun addNode(chainId: ChainId, nodeName: String, nodeUrl: String) =
        addNode(admitNodeMutation(chainId), chainId, nodeName, nodeUrl)

    suspend fun addNode(mutation: NodeMutation, chainId: ChainId, nodeName: String, nodeUrl: String) {
        mutation.requireCurrent(chainId, chainDao.endpointMutationLane)
        chainDao.insertChainNode(
            mutation.operation,
            ChainNodeLocal(chainId, nodeUrl, nodeName, isActive = false, isDefault = false)
        )
    }

    suspend fun deleteNode(id: NodeId) = deleteNode(admitNodeMutation(id.chainId), id)

    suspend fun deleteNode(mutation: NodeMutation, id: NodeId) {
        mutation.requireCurrent(id.chainId, chainDao.endpointMutationLane)
        chainDao.deleteNode(mutation.operation, id.chainId, id.nodeUrl)
    }

    suspend fun getNode(id: NodeId) = mapNodeLocalToNode(chainDao.getNode(id.chainId, id.nodeUrl))

    suspend fun updateNode(id: NodeId, name: String, url: String) =
        updateNode(admitNodeMutation(id.chainId), id, name, url)

    suspend fun updateNode(mutation: NodeMutation, id: NodeId, name: String, url: String) {
        mutation.requireCurrent(id.chainId, chainDao.endpointMutationLane)
        check(chainDao.updateNode(mutation.operation, id.chainId, id.nodeUrl, name, url) == 1) {
            "Node is no longer available"
        }
    }

    suspend fun getRemoteRuntimeVersion(chainId: ChainId): Int? {
        return chainDao.runtimeInfo(chainId)?.remoteVersion
    }

    suspend fun chainWithAsset(
        chainId: ChainId,
        assetId: String
    ): Pair<Chain, Asset> {
        val chain = getChain(chainId)

        return chain to chain.assetsById.getValue(assetId)
    }

    override fun getConnection(chainId: String) = connectionPool.getConnectionOrThrow(chainId)

    suspend fun awaitConnection(chainId: ChainId) = connectionPool.awaitConnection(chainId)
    @Deprecated(
        "Since we have ethereum chains, which don't have runtime, we must use the function with nullable return value",
        ReplaceWith("getRuntimeOrNull(chainId)")
    )
    override suspend fun getRuntime(chainId: ChainId): RuntimeSnapshot {
        return awaitRuntimeProvider(chainId).get()
    }

    suspend fun getRuntimeOrNull(chainId: ChainId): RuntimeSnapshot? {
        return getRuntimeProviderOrNull(chainId)?.getOrNull()
    }

    suspend fun awaitRuntimeProvider(chainId: String): RuntimeProvider {
        return runtimeProviderPool.awaitRuntimeProvider(chainId)
    }

    fun getRuntimeProviderOrNull(chainId: String): RuntimeProvider? {
        return runtimeProviderPool.getRuntimeProviderOrNull(chainId)
    }

    fun getEthereumConnectionOrNull(chainId: String) = ethereumConnectionPool.getOrNull(chainId)
    suspend fun awaitEthereumConnection(chainId: String) = ethereumConnectionPool.await(chainId)

    suspend fun getService(chainId: ChainId): ChainService {
        return ChainService(
            runtimeProvider = awaitRuntimeProvider(chainId),
            connection = getConnection(chainId)
        )
    }

    companion object {
        /** How long a network stays in background sync after the screen that showed its address closes. */
        const val DEPOSIT_WATCH_LINGER_MILLIS = 30L * 60L * 1_000L
    }
}
