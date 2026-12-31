package jp.co.soramitsu.wallet.impl.di

import jp.co.soramitsu.account.api.domain.UniversalWalletFundsProbe
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.NetworkUniversalWalletFundsProbe
import jp.co.soramitsu.common.data.network.config.MutationAuthorizationStore
import jp.co.soramitsu.common.data.network.config.MutationCapability
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import android.content.ContentResolver
import android.util.Log
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import jp.co.soramitsu.account.api.domain.interfaces.AccountInteractor
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.impl.domain.WalletSyncService
import jp.co.soramitsu.account.impl.presentation.account.mixin.api.AccountListingMixin
import jp.co.soramitsu.account.impl.presentation.account.mixin.impl.AccountListingProvider
import jp.co.soramitsu.common.address.AddressIconGenerator
import jp.co.soramitsu.common.data.network.HttpExceptionHandler
import jp.co.soramitsu.common.data.network.NetworkApiCreator
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinBalanceSync
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinReceiveDiscovery
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinTransactionHistorySync
import jp.co.soramitsu.common.data.network.coingecko.CoingeckoApi
import jp.co.soramitsu.common.data.network.config.RemoteConfigFetcher
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSource
import jp.co.soramitsu.common.model.AssetMetadataDescriptorStore
import jp.co.soramitsu.common.data.network.solana.SolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaTransactionHistorySync
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.domain.GetAvailableFiatCurrencies
import jp.co.soramitsu.common.domain.NetworkStateService
import jp.co.soramitsu.common.domain.SelectedFiat
import jp.co.soramitsu.common.interfaces.FileProvider
import jp.co.soramitsu.common.resources.ContextManager
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.EarlierSubmissions
import jp.co.soramitsu.common.utils.QrBitmapDecoder
import jp.co.soramitsu.core.extrinsic.ExtrinsicBuilderFactory
import jp.co.soramitsu.core.extrinsic.mortality.MortalityConstructor
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.core.extrinsic.ExtrinsicSubmissionGate
import jp.co.soramitsu.core.rpc.FinalizedExtrinsicReader
import jp.co.soramitsu.core.rpc.RpcCalls
import jp.co.soramitsu.core.updater.UpdateSystem
import jp.co.soramitsu.coredb.dao.AddressBookDao
import jp.co.soramitsu.coredb.dao.AssetDao
import jp.co.soramitsu.coredb.dao.ChainDao
import jp.co.soramitsu.coredb.dao.MetaAccountDao
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.dao.PhishingDao
import jp.co.soramitsu.coredb.dao.TokenPriceDao
import jp.co.soramitsu.feature_wallet_impl.BuildConfig
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.polkaswap.api.domain.PolkaswapInteractor
import jp.co.soramitsu.runtime.di.REMOTE_STORAGE_SOURCE
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.needsRegistryConnection
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainSyncService
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.TonSyncDataRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.runtime.multiNetwork.runtime.RuntimeFilesCache
import jp.co.soramitsu.runtime.multiNetwork.tokengroups.PortfolioVisibility
import jp.co.soramitsu.runtime.storage.source.RemoteStorageSource
import jp.co.soramitsu.runtime.storage.source.StorageDataSource
import jp.co.soramitsu.wallet.api.data.BalanceLoader
import jp.co.soramitsu.wallet.api.data.cache.AssetCache
import jp.co.soramitsu.wallet.api.domain.ExistentialDepositUseCase
import jp.co.soramitsu.wallet.api.domain.ValidateTransferUseCase
import jp.co.soramitsu.wallet.api.presentation.mixin.TransferValidityChecks
import jp.co.soramitsu.wallet.api.presentation.mixin.TransferValidityChecksProvider
import jp.co.soramitsu.wallet.impl.data.buyToken.MoonPayProvider
import jp.co.soramitsu.wallet.impl.data.historySource.HistorySourceProvider
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendJournal
import jp.co.soramitsu.wallet.impl.data.network.blockchain.GatedSubstrateTransfers
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SubstrateRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.TonSendJournal
import jp.co.soramitsu.wallet.impl.data.network.blockchain.WssSubstrateSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.BalanceLoaderProvider
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.NetworkScanStateStore
import jp.co.soramitsu.wallet.impl.data.network.blockchain.updaters.BalancesUpdateSystem
import jp.co.soramitsu.wallet.impl.data.network.phishing.PhishingApi
import jp.co.soramitsu.wallet.impl.data.network.subquery.OperationsHistoryApi
import jp.co.soramitsu.wallet.impl.data.repository.AddressBookRepositoryImpl
import jp.co.soramitsu.wallet.impl.data.repository.ChainlinkPricesService
import jp.co.soramitsu.wallet.impl.data.repository.CoingeckoPricesService
import jp.co.soramitsu.wallet.impl.data.repository.CrossChainSubmissionJournal
import jp.co.soramitsu.wallet.impl.data.repository.HistoryRepository
import jp.co.soramitsu.wallet.impl.data.repository.PricesSyncService
import jp.co.soramitsu.wallet.impl.data.repository.RuntimeWalletConstants
import jp.co.soramitsu.wallet.impl.data.repository.TokenRepositoryImpl
import jp.co.soramitsu.wallet.impl.data.repository.TonPricesService
import jp.co.soramitsu.wallet.impl.data.repository.WalletRepositoryImpl
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.TransferServiceProvider
import jp.co.soramitsu.wallet.impl.data.storage.TransferCursorStorage
import jp.co.soramitsu.wallet.impl.domain.ChainInteractor
import jp.co.soramitsu.wallet.impl.domain.CurrentAccountAddressUseCase
import jp.co.soramitsu.wallet.impl.domain.QuickInputsUseCaseImpl
import jp.co.soramitsu.wallet.impl.domain.CrossChainSubmissions
import jp.co.soramitsu.wallet.impl.domain.ReviewedPolkaswapBridgeInteractor
import jp.co.soramitsu.wallet.impl.domain.ReviewedPolkaswapBridgeRuntimeAuthority
import jp.co.soramitsu.wallet.impl.domain.SendPausePolicy
import jp.co.soramitsu.wallet.impl.domain.SendPausedException
import jp.co.soramitsu.wallet.impl.domain.WalletInteractorImpl
import jp.co.soramitsu.wallet.impl.domain.XcmInteractor
import jp.co.soramitsu.wallet.impl.domain.implementations.ExistentialDepositUseCaseImpl
import jp.co.soramitsu.wallet.impl.domain.interfaces.AddressBookRepository
import jp.co.soramitsu.wallet.impl.domain.interfaces.QuickInputsUseCase
import jp.co.soramitsu.wallet.impl.domain.interfaces.TokenRepository
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletConstants
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletInteractor
import jp.co.soramitsu.wallet.impl.domain.interfaces.WalletRepository
import jp.co.soramitsu.wallet.impl.domain.model.BuyTokenRegistry
import jp.co.soramitsu.wallet.impl.domain.validation.ValidateTransferUseCaseImpl
import jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy.BuyMixin
import jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy.BuyMixinProvider
import jp.co.soramitsu.wallet.impl.presentation.send.SendSharedState
import jp.co.soramitsu.wallet.impl.presentation.transaction.filter.HistoryFiltersProvider
import jp.co.soramitsu.xcm.ExtrinsicServiceXcmSubmitter
import jp.co.soramitsu.xcm.ChainRegistryReviewedBridgeRuntimeResolver
import jp.co.soramitsu.xcm.MutationGuardedXcmTransferEngine
import jp.co.soramitsu.xcm.ReviewedBridgeRuntimeResolver
import jp.co.soramitsu.xcm.ReviewedBridgeBalanceReader
import jp.co.soramitsu.xcm.ReviewedBridgeBalanceSnapshot
import jp.co.soramitsu.xcm.ReviewedPolkaswapBridgeExecutor
import jp.co.soramitsu.xcm.ReviewedPolkaswapBridgeCatalog
import jp.co.soramitsu.xcm.ReviewedPolkaswapBridgeProviderIds
import jp.co.soramitsu.xcm.ReviewedPolkaswapBridgeRouteProvider
import jp.co.soramitsu.xcm.SubstrateXcmTransferEngine
import jp.co.soramitsu.xcm.XcmService
import jp.co.soramitsu.xcm.XcmExtrinsicSubmitter
import jp.co.soramitsu.xcm.XcmTransferEngine
import jp.co.soramitsu.xcm.domain.ApprovedXcmRouteRegistry
import jp.co.soramitsu.xcm.domain.ApprovedXcmRouteRegistryLoader
import jp.co.soramitsu.xcm.domain.CrossChainProtocol
import jp.co.soramitsu.xcm.domain.CrossChainAssetIdentity
import jp.co.soramitsu.xcm.domain.CrossChainRouteDescriptor
import jp.co.soramitsu.xcm.domain.CrossChainRouteProviderRegistry
import jp.co.soramitsu.xcm.domain.ReviewedWalletXcmRouteProvider
import jp.co.soramitsu.xcm.domain.XcmEntitiesFetcher
import jp.co.soramitsu.xnetworking.lib.datasources.chainsconfig.api.ConfigDAO
import jp.co.soramitsu.xnetworking.lib.datasources.txhistory.api.TxHistoryRepository
import jp.co.soramitsu.xnetworking.lib.datasources.txhistory.api.adapters.HistoryInfoRemoteLoader
import jp.co.soramitsu.xnetworking.lib.datasources.txhistory.impl.domain.adapters.HistoryInfoRemoteLoaderFacade
import jp.co.soramitsu.xnetworking.lib.engines.rest.api.RestClient
import javax.inject.Named
import javax.inject.Singleton
import java.math.BigInteger

private const val TIMEOUT_SECONDS = 60L
private const val HTTP_CACHE = "http_cache"
private const val CACHE_SIZE = 50L * 1024L * 1024L // 50 MiB

private fun jp.co.soramitsu.xcm.ReviewedBridgeRoute.toDescriptor() = CrossChainRouteDescriptor(
    originNetworkId = originChainId,
    destinationNetworkId = destinationChainId,
    asset = CrossChainAssetIdentity(originChainId, originAssetId, symbol),
    minimumAmount = minimumAmount,
    estimatedTime = estimatedTime
)

internal val reviewedSoraSubstrateBridgeDescriptors = ReviewedPolkaswapBridgeCatalog
    .executableForProvider(ReviewedPolkaswapBridgeProviderIds.SORA_SUBSTRATE)
    .map { it.toDescriptor() }

internal val reviewedLiberlandBridgeDescriptors = ReviewedPolkaswapBridgeCatalog
    .executableForProvider(ReviewedPolkaswapBridgeProviderIds.LIBERLAND)
    .map { it.toDescriptor() }

// A registry that fails to load disables XCM routes; the failure is logged so that a broken bundled registry is
// visible instead of looking like a build without routes.
internal fun selectApprovedXcmRouteRegistry(
    enabled: Boolean,
    onLoadFailure: (Exception) -> Unit = { Log.e("XcmRouteRegistry", "Approved XCM route registry did not load", it) },
    loader: () -> ApprovedXcmRouteRegistry
): ApprovedXcmRouteRegistry {
    if (!enabled) return ApprovedXcmRouteRegistry.unavailable()

    return try {
        loader()
    } catch (error: Exception) {
        onLoadFailure(error)
        ApprovedXcmRouteRegistry.unavailable()
    }
}

@InstallIn(SingletonComponent::class)
@Module
class WalletFeatureModule {

    @Provides
    fun provideHistoryApi(networkApiCreator: NetworkApiCreator): OperationsHistoryApi {
        return networkApiCreator.create(OperationsHistoryApi::class.java, followRedirects = false)
    }

    @Provides
    fun provideRemoteConfigFetcher(networkApiCreator: NetworkApiCreator): RemoteConfigFetcher {
        return networkApiCreator.create(RemoteConfigFetcher::class.java)
    }

    @Provides
    fun provideAssetCache(
        assetDao: AssetDao,
        selectedFiat: SelectedFiat
    ): AssetCache {
        return AssetCache( assetDao, selectedFiat)
    }

    @Provides
    fun providePhishingApi(networkApiCreator: NetworkApiCreator): PhishingApi {
        return networkApiCreator.create(PhishingApi::class.java)
    }

    @Provides
    @Singleton
    fun provideHistoryFiltersProvider() = HistoryFiltersProvider()

    @Provides
    fun provideSubstrateSource(
        rpcCalls: RpcCalls,
        @Named(REMOTE_STORAGE_SOURCE) remoteStorageSource: StorageDataSource,
        extrinsicService: ExtrinsicService,
        accountRepository: AccountRepository
    ): SubstrateRemoteSource = WssSubstrateSource(
        rpcCalls,
        remoteStorageSource,
        extrinsicService,
        GatedSubstrateTransfers(extrinsicService, GatedSubstrateTransfers.selectedWallet(accountRepository))
    )

    @Provides
    fun provideEthereumRemoteSource(ethereumConnectionPool: EthereumConnectionPool, journal: EvmSendJournal): EthereumRemoteSource =
        EthereumRemoteSource(ethereumConnectionPool, journal)

    @Provides
    fun provideTokenRepository(
        tokenPriceDao: TokenPriceDao,
        selectedFiat: SelectedFiat,
        portfolioVisibility: PortfolioVisibility
    ): TokenRepository = TokenRepositoryImpl(
        tokenPriceDao,
        selectedFiat,
        portfolioVisibility
    )

    @Provides
    fun provideCursorStorage(preferences: Preferences) = TransferCursorStorage(preferences)

    @Provides
    @Singleton
    fun provideWalletRepository(
        substrateSource: SubstrateRemoteSource,
        ethereumRemoteSource: EthereumRemoteSource,
        operationsDao: OperationDao,
        httpExceptionHandler: HttpExceptionHandler,
        phishingApi: PhishingApi,
        phishingDao: PhishingDao,
        walletConstants: WalletConstants,
        assetDao: AssetDao,
        coingeckoApi: CoingeckoApi,
        chainRegistry: ChainRegistry,
        remoteConfigFetcher: RemoteConfigFetcher,
        accountRepository: AccountRepository,
        chainsRepository: ChainsRepository,
        extrinsicService: ExtrinsicService,
        @Named(REMOTE_STORAGE_SOURCE)
        remoteStorageSource: StorageDataSource,
        pricesSyncService: PricesSyncService,
        transferServiceProvider: TransferServiceProvider,
        tonRemoteSource: TonRemoteSource,
        portfolioVisibility: PortfolioVisibility,
        currentAccountAssetReader: jp.co.soramitsu.wallet.impl.data.repository.CurrentAccountAssetReader
    ): WalletRepository = WalletRepositoryImpl(
        substrateSource,
        ethereumRemoteSource,
        operationsDao,
        httpExceptionHandler,
        phishingApi,
        assetDao,
        walletConstants,
        phishingDao,
        coingeckoApi,
        chainRegistry,
        remoteConfigFetcher,
        accountRepository,
        chainsRepository,
        extrinsicService,
        remoteStorageSource,
        pricesSyncService,
        transferServiceProvider,
        tonRemoteSource,
        portfolioVisibility,
        currentAccountAssetReader
    )

    @Provides
    @Singleton
    fun provideWalletSyncService(
        metaAccountDao: MetaAccountDao,
        chainsRepository: ChainsRepository,
        chainRegistry: ChainRegistry,
        remoteStorageSource: RemoteStorageSource,
        assetDao: AssetDao,
        balanceLoaderProvider: BalanceLoader.Provider
    ): WalletSyncService {
        return WalletSyncService(
            metaAccountDao,
            chainsRepository,
            chainRegistry,
            remoteStorageSource,
            assetDao,
            balanceLoaderProvider
        )
    }

    @Provides
    @Singleton
    fun provideHistoryRepository(
        historySourceProvider: HistorySourceProvider,
        operationsDao: OperationDao,
        cursorStorage: TransferCursorStorage,
        currentAccountAddress: CurrentAccountAddressUseCase
    ) = HistoryRepository(
        historySourceProvider,
        operationsDao,
        cursorStorage,
        currentAccountAddress
    )

    @Provides
    fun provideHistorySourceProvider(
        walletOperationsHistoryApi: OperationsHistoryApi,
        chainRegistry: ChainRegistry,
        historyInfoRemoteLoader: HistoryInfoRemoteLoader,
        tonRemoteSource: TonRemoteSource,
        bitcoinTransactionHistorySync: BitcoinTransactionHistorySync,
        solanaTransactionHistorySync: SolanaTransactionHistorySync,
        irohaToriiClient: IrohaToriiClient,
        accountRepository: AccountRepository,
        wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts
    ) = HistorySourceProvider(
        walletOperationsHistoryApi,
        chainRegistry,
        historyInfoRemoteLoader,
        tonRemoteSource,
        bitcoinTransactionHistorySync,
        solanaTransactionHistorySync,
        irohaToriiClient,
        accountRepository,
        wrappedAccounts
    )

    @Provides
    fun provideHistoryInfoRemoteLoader(
        configDao: ConfigDAO,
        restClient: RestClient,
    ): HistoryInfoRemoteLoader {
        return HistoryInfoRemoteLoaderFacade(
            configDAO = configDao,
            restClient = restClient,
        )
    }

    @Provides
    @Singleton
    fun provideWalletInteractor(
        walletRepository: WalletRepository,
        addressBookRepository: AddressBookRepository,
        accountRepository: AccountRepository,
        historyRepository: HistoryRepository,
        chainRegistry: ChainRegistry,
        fileProvider: FileProvider,
        preferences: Preferences,
        selectedFiat: SelectedFiat,
        xcmEntitiesFetcher: XcmEntitiesFetcher,
        chainsRepository: ChainsRepository,
        networkStateService: NetworkStateService,
        tokenRepository: TokenRepository,
        tonRemoteSource: TonRemoteSource
    ): WalletInteractor = WalletInteractorImpl(
        walletRepository,
        addressBookRepository,
        accountRepository,
        historyRepository,
        chainRegistry,
        fileProvider,
        preferences,
        selectedFiat,
        xcmEntitiesFetcher,
        chainsRepository,
        networkStateService,
        tokenRepository,
        tonRemoteSource = tonRemoteSource
    )

    @Provides
    fun provideQuickInputsUseCase(
        walletRepository: WalletRepository,
        accountRepository: AccountRepository,
        chainsRepository: ChainsRepository,
        walletConstants: WalletConstants,
        existentialDepositUseCase: ExistentialDepositUseCase,
        xcmInteractor: XcmInteractor,
        polkaswapInteractor: PolkaswapInteractor
    ): QuickInputsUseCase {
        return QuickInputsUseCaseImpl(
            walletRepository,
            accountRepository,
            chainsRepository,
            walletConstants,
            existentialDepositUseCase,
            xcmInteractor,
            polkaswapInteractor
        )
    }

    @Provides
    fun provideXcmInteractor(
        walletInteractor: WalletInteractor,
        chainRegistry: ChainRegistry,
        xcmEntitiesFetcher: XcmEntitiesFetcher,
        accountInteractor: AccountInteractor,
        runtimeFilesCache: RuntimeFilesCache,
        xcmService: XcmService,
        productFeatureToggleStore: ProductFeatureToggleStore,
        routeProviderRegistry: CrossChainRouteProviderRegistry,
        signingKeypairProvider: KeypairProvider,
        crossChainSubmissions: CrossChainSubmissions
    ): XcmInteractor {
        return XcmInteractor(
            walletInteractor,
            chainRegistry,
            xcmEntitiesFetcher,
            accountInteractor,
            runtimeFilesCache,
            xcmService,
            productFeatureToggleStore,
            routeProviderRegistry,
            signingKeypairProvider,
            crossChainSubmissions
        )
    }

    @Provides
    @Singleton
    fun provideCrossChainSubmissionJournal(preferences: Preferences) = CrossChainSubmissionJournal(preferences)

    /** Sends an earlier version kept per wallet still hold their account. */
    @Provides
    fun provideEarlierSubmissions(journal: CrossChainSubmissionJournal): EarlierSubmissions = journal

    @Provides
    @Singleton
    fun provideCrossChainSubmissions(
        journal: CrossChainSubmissionJournal,
        rpcCalls: RpcCalls,
        submissionGate: ExtrinsicSubmissionGate
    ): CrossChainSubmissions = CrossChainSubmissions(
        journal,
        FinalizedExtrinsicReader(rpcCalls),
        submissionGate
    )

    @Provides
    @Singleton
    fun provideXcmTransferEngine(
        xcmExtrinsicSubmitter: XcmExtrinsicSubmitter,
        productFeatureToggleStore: ProductFeatureToggleStore
    ): XcmTransferEngine {
        return MutationGuardedXcmTransferEngine(
            delegate = SubstrateXcmTransferEngine(xcmExtrinsicSubmitter),
            transfersEnabled = BuildConfig.ENABLE_PRODUCTION_XCM_TRANSFERS,
            mutationsEnabled = { productFeatureToggleStore.xcmMutationsEnabled }
        )
    }

    @Provides
    @Singleton
    fun provideXcmExtrinsicSubmitter(
        rpcCalls: RpcCalls,
        extrinsicBuilderFactory: ExtrinsicBuilderFactory,
        mortalityConstructor: MortalityConstructor,
        submissionGate: ExtrinsicSubmissionGate,
        authorization: MutationAuthorizationStore
    ): XcmExtrinsicSubmitter = ExtrinsicServiceXcmSubmitter(
        rpcCalls = rpcCalls,
        extrinsicBuilderFactory = extrinsicBuilderFactory,
        submissionGate = submissionGate,
        mortalityConstructor = mortalityConstructor,
        authorize = { intent ->
            check(BuildConfig.ENABLE_PRODUCTION_XCM_TRANSFERS) { "Cross-chain transfers are disabled in this release" }
            authorization.acquire(MutationCapability.XCM, intent)
        }
    )

    @Provides
    @Singleton
    fun provideReviewedBridgeBalanceReader(
        balanceLoaderProvider: BalanceLoader.Provider,
        walletInteractor: WalletInteractor,
        chainRegistry: ChainRegistry
    ): ReviewedBridgeBalanceReader = ReviewedBridgeBalanceReader { origin, transferAsset, feeAsset, accountId ->
        val selected = walletInteractor.getSelectedMetaAccount()
        val loader = balanceLoaderProvider.invoke(origin)
        // Read like discovery: a network background sync does not keep is connected for this read only.
        val updates = if (origin.needsRegistryConnection()) {
            chainRegistry.withDiscoveryConnection(origin) { loader.loadBalance(setOf(selected)) }
        } else {
            loader.loadBalance(setOf(selected))
        }

        fun transferable(assetId: String): BigInteger {
            val matches = updates.filter {
                it.chainId == origin.id && it.id == assetId && it.accountId.contentEquals(accountId)
            }
            require(matches.size == 1) { "cross_chain_fresh_balance_unavailable" }
            val balance = matches.single()
            if (balance.status != null && !balance.status.equals("Liquid", ignoreCase = true)) {
                return BigInteger.ZERO
            }
            val free = balance.freeInPlanks ?: BigInteger.ZERO
            val locked = maxOf(
                balance.miscFrozenInPlanks ?: BigInteger.ZERO,
                balance.feeFrozenInPlanks ?: BigInteger.ZERO
            )
            return maxOf(BigInteger.ZERO, free - locked)
        }

        ReviewedBridgeBalanceSnapshot(
            originChainId = origin.id,
            accountId = accountId,
            transferAssetId = transferAsset.id,
            transferAssetBalance = transferable(transferAsset.id),
            feeAssetId = feeAsset.id,
            feeAssetBalance = transferable(feeAsset.id),
            observedAtMillis = System.currentTimeMillis()
        )
    }

    @Provides
    @Singleton
    fun provideReviewedPolkaswapBridgeExecutor(
        reviewedBridgeRuntimeResolver: ReviewedBridgeRuntimeResolver,
        reviewedBridgeBalanceReader: ReviewedBridgeBalanceReader,
        rpcCalls: RpcCalls,
        extrinsicBuilderFactory: ExtrinsicBuilderFactory,
        mortalityConstructor: MortalityConstructor,
        submissionGate: ExtrinsicSubmissionGate,
        authorization: MutationAuthorizationStore,
        productFeatureToggleStore: ProductFeatureToggleStore
    ): ReviewedPolkaswapBridgeExecutor = ReviewedPolkaswapBridgeExecutor(
        runtimeResolver = reviewedBridgeRuntimeResolver,
        balanceReader = reviewedBridgeBalanceReader,
        submitter = ExtrinsicServiceXcmSubmitter(rpcCalls, extrinsicBuilderFactory, submissionGate, mortalityConstructor) { intent ->
            check(BuildConfig.ENABLE_PRODUCTION_BRIDGE_TRANSFERS) { "Bridge transfers are disabled in this release" }
            authorization.acquire(MutationCapability.POLKASWAP_BRIDGE, intent)
        },
        mutationsEnabled = {
            BuildConfig.ENABLE_PRODUCTION_BRIDGE_TRANSFERS && productFeatureToggleStore.polkaswapBridgeMutationsEnabled
        }
    )

    @Provides
    @Singleton
    fun provideReviewedPolkaswapBridgeInteractor(
        executor: ReviewedPolkaswapBridgeExecutor,
        chainRegistry: ChainRegistry,
        accountInteractor: AccountInteractor,
        signingKeypairProvider: KeypairProvider,
        crossChainSubmissions: CrossChainSubmissions
    ): ReviewedPolkaswapBridgeInteractor = ReviewedPolkaswapBridgeInteractor(
        executor,
        chainRegistry,
        accountInteractor,
        signingKeypairProvider,
        crossChainSubmissions
    )

    @Provides
    @Singleton
    fun provideXcmService(
        xcmEntitiesFetcher: XcmEntitiesFetcher,
        xcmTransferEngine: XcmTransferEngine
    ): XcmService {
        return XcmService(xcmEntitiesFetcher, xcmTransferEngine)
    }

    @Provides
    fun provideExistentialDepositUseCase(
        chainRegistry: ChainRegistry,
        rpcCalls: RpcCalls,
        @Named(REMOTE_STORAGE_SOURCE)
        remoteStorageSource: StorageDataSource
    ): ExistentialDepositUseCase =
        ExistentialDepositUseCaseImpl(chainRegistry, rpcCalls, remoteStorageSource)

    @Provides
    fun provideValidateTransferUseCase(
        existentialDepositUseCase: ExistentialDepositUseCase,
        walletConstants: WalletConstants,
        chainsRepository: ChainsRepository,
        accountRepository: AccountRepository,
        walletRepository: WalletRepository,
        polkaswapInteractor: PolkaswapInteractor
    ): ValidateTransferUseCase = ValidateTransferUseCaseImpl(
        existentialDepositUseCase,
        walletConstants,
        chainsRepository,
        accountRepository,
        walletRepository,
        polkaswapInteractor
    )

    @Provides
    fun provideChainInteractor(
        chainDao: ChainDao,
        xcmEntitiesFetcher: XcmEntitiesFetcher,
        routeProviderRegistry: CrossChainRouteProviderRegistry
    ): ChainInteractor = ChainInteractor(chainDao, xcmEntitiesFetcher, routeProviderRegistry)

    @Provides
    @Singleton
    fun provideApprovedXcmRouteRegistry(
        contextManager: ContextManager
    ): ApprovedXcmRouteRegistry {
        // This immutable registry also supplies read-only route discovery and fee quotes.
        // Submission permission is enforced separately by the guarded transfer engine.
        return selectApprovedXcmRouteRegistry(enabled = true) {
            val context = contextManager.getContext()
            val bundledChains = context.assets.open("local_chains.json")
                .bufferedReader()
                .use { it.readText() }
            val approvedRoutes = context.assets.open("approved_xcm_routes.tsv")
                .bufferedReader()
                .use { it.readText() }
            ApprovedXcmRouteRegistryLoader.load(bundledChains, approvedRoutes)
        }
    }

    @Provides
    @Singleton
    fun provideXcmEntitiesFetcher(
        chainSyncService: ChainSyncService,
        approvedRoutes: ApprovedXcmRouteRegistry
    ): XcmEntitiesFetcher {
        return XcmEntitiesFetcher(chainSyncService, approvedRoutes)
    }

    @Provides
    @Singleton
    fun provideCrossChainRouteProviderRegistry(
        xcmEntitiesFetcher: XcmEntitiesFetcher,
        reviewedBridgeRuntimeResolver: ReviewedBridgeRuntimeResolver,
        productFeatureToggleStore: ProductFeatureToggleStore,
        resourceManager: ResourceManager
    ): CrossChainRouteProviderRegistry {
        return CrossChainRouteProviderRegistry(
            listOf(
                ReviewedWalletXcmRouteProvider(
                    entitiesFetcher = xcmEntitiesFetcher,
                    actionsEnabled = {
                        BuildConfig.ENABLE_PRODUCTION_XCM_TRANSFERS &&
                            productFeatureToggleStore.xcmMutationsEnabled
                    },
                    actionsDisabledReason = crossChainPausedReason(resourceManager)
                ),
                ReviewedPolkaswapBridgeRouteProvider(
                    providerId = ReviewedPolkaswapBridgeProviderIds.SORA_EVM,
                    protocol = CrossChainProtocol.PolkaswapSoraEvm,
                    runtimeResolver = reviewedBridgeRuntimeResolver,
                    actionsEnabled = { false },
                    actionsDisabledReason = crossChainPausedReason(resourceManager)
                ),
                ReviewedPolkaswapBridgeRouteProvider(
                    providerId = ReviewedPolkaswapBridgeProviderIds.SORA_SUBSTRATE,
                    protocol = CrossChainProtocol.PolkaswapSoraSubstrate,
                    runtimeResolver = reviewedBridgeRuntimeResolver,
                    actionsEnabled = {
                        BuildConfig.ENABLE_PRODUCTION_BRIDGE_TRANSFERS && productFeatureToggleStore.polkaswapBridgeMutationsEnabled
                    },
                    actionsDisabledReason = crossChainPausedReason(resourceManager)
                ),
                ReviewedPolkaswapBridgeRouteProvider(
                    providerId = ReviewedPolkaswapBridgeProviderIds.LIBERLAND,
                    protocol = CrossChainProtocol.Liberland,
                    runtimeResolver = reviewedBridgeRuntimeResolver,
                    actionsEnabled = {
                        BuildConfig.ENABLE_PRODUCTION_BRIDGE_TRANSFERS && productFeatureToggleStore.polkaswapBridgeMutationsEnabled
                    },
                    actionsDisabledReason = crossChainPausedReason(resourceManager)
                )
            )
        )
    }

    @Provides
    @Singleton
    fun provideReviewedPolkaswapBridgeRuntimeAuthority(
        chainRegistry: ChainRegistry,
        rpcCalls: RpcCalls,
        @Named(REMOTE_STORAGE_SOURCE) remoteStorageSource: StorageDataSource
    ): ReviewedPolkaswapBridgeRuntimeAuthority = ReviewedPolkaswapBridgeRuntimeAuthority(
        chainRegistry = chainRegistry,
        remoteStorage = remoteStorageSource,
        rpcCalls = rpcCalls
    )

    @Provides
    @Singleton
    fun provideReviewedBridgeRuntimeResolver(
        chainRegistry: ChainRegistry,
        authority: ReviewedPolkaswapBridgeRuntimeAuthority
    ): ReviewedBridgeRuntimeResolver = ChainRegistryReviewedBridgeRuntimeResolver(
        chainRegistry = chainRegistry,
        runtimeIdentityResolver = authority,
        registrationAuthority = authority,
        runtimeMinimumResolver = authority::destinationMinimum
    )

    /**
     * Only providers whose page opens for this app are registered. A release policy script pins this list, so a change
     * has to be reviewed and pinned again.
     *
     * - `RampProvider`: Ramp rejects the app's host token ("Invalid host API key"). With a working token, register
     *   `RampProvider(host = BuildConfig.RAMP_HOST, apiToken = BuildConfig.RAMP_TOKEN)`.
     * - `CoinbaseProvider`: Coinbase's page refuses to start without a `sessionToken`, which only a server that holds
     *   the Coinbase credentials can request. Register it when Fearless has one and the link carries its token.
     * - `MoonPayProvider` is registered only when the build has its publishable key. MoonPay's link cannot be built
     *   without one, and the app closed when it tried. A build without the key offers no Buy, as for any provider that
     *   is not registered. While MoonPay is the only entry, the check covers the whole list.
     */
    @Provides
    fun provideBuyTokenIntegration(): BuyTokenRegistry {
        return BuyTokenRegistry(
            availableProviders = listOf(
                MoonPayProvider(
                    host = BuildConfig.MOONPAY_HOST,
                    publicKey = BuildConfig.MOONPAY_PUBLIC_KEY
                )
            ).takeIf { BuildConfig.MOONPAY_PUBLIC_KEY.isNotBlank() }.orEmpty()
        )
    }

    @Provides
    fun provideBuyMixin(
        buyTokenRegistry: BuyTokenRegistry,
        chainRegistry: ChainRegistry
    ): BuyMixin.Presentation = BuyMixinProvider(buyTokenRegistry, chainRegistry)

    @Provides
    fun provideTransferChecks(): TransferValidityChecks.Presentation =
        TransferValidityChecksProvider()

    @Provides
    @Singleton
    @Named("BalancesUpdateSystem")
    fun provideFeatureUpdaters(
        chainRegistry: ChainRegistry,
        metaAccountDao: MetaAccountDao,
        balanceLoaderProvider: BalanceLoader.Provider,
        assetDao: AssetDao
    ): UpdateSystem = BalancesUpdateSystem(
        chainRegistry,
        metaAccountDao,
        balanceLoaderProvider,
        assetDao
    )

    @Provides
    @Singleton
    fun provideBalanceLoaderProvider(
        chainRegistry: ChainRegistry,
        remoteStorageSource: RemoteStorageSource,
        ethereumRemoteSource: EthereumRemoteSource,
        substrateSource: SubstrateRemoteSource,
        operationDao: OperationDao,
        tonRemoteSource: TonRemoteSource,
        chainsRepository: ChainsRepository,
        tonSyncDataRepository: TonSyncDataRepository,
        bitcoinIndexerClient: BitcoinIndexerClient,
        solanaBalanceSync: SolanaBalanceSource,
        irohaToriiClient: IrohaToriiClient,
        chainDao: ChainDao,
        networkScanStateStore: NetworkScanStateStore,
        accountRepository: AccountRepository,
        metadataDescriptorStore: AssetMetadataDescriptorStore,
        wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts,
        assetDao: AssetDao
    ): BalanceLoader.Provider {
        return BalanceLoaderProvider(
            chainRegistry,
            remoteStorageSource,
            ethereumRemoteSource,
            substrateSource,
            operationDao,
            tonRemoteSource,
            chainsRepository,
            tonSyncDataRepository,
            bitcoinIndexerClient,
            solanaBalanceSync,
            irohaToriiClient,
            chainDao,
            networkScanStateStore,
            BitcoinBalanceSync(BitcoinReceiveDiscovery(bitcoinIndexerClient)),
            accountRepository,
            metadataDescriptorStore,
            wrappedAccounts,
            assetDao
        )
    }

    @Provides
    @Singleton
    fun provideUniversalWalletFundsProbe(
        chainsRepository: ChainsRepository,
        bitcoinIndexerClient: BitcoinIndexerClient,
        solanaBalanceSource: SolanaBalanceSource,
        tonRemoteSource: TonRemoteSource,
        irohaToriiClient: IrohaToriiClient,
        wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts
    ): UniversalWalletFundsProbe = NetworkUniversalWalletFundsProbe(
        chainsRepository,
        bitcoinIndexerClient,
        solanaBalanceSource,
        tonRemoteSource,
        irohaToriiClient,
        wrappedAccounts = wrappedAccounts
    )

    @Provides
    fun provideWalletConstants(
        chainRegistry: ChainRegistry
    ): WalletConstants = RuntimeWalletConstants(chainRegistry)

    @Provides
    fun provideAccountAddressUseCase(
        accountRepository: AccountRepository,
        chainsRepository: ChainsRepository
    ) =
        CurrentAccountAddressUseCase(accountRepository, chainsRepository)

    @Provides
    @Singleton
    fun provideSendSharedState() = SendSharedState()

    @Provides
    fun provideQrCodeDecoder(contentResolver: ContentResolver): QrBitmapDecoder {
        return QrBitmapDecoder(contentResolver)
    }

    @Provides
    @Singleton
    fun provideAddressBookRepository(
        addressBookDao: AddressBookDao
    ): AddressBookRepository = AddressBookRepositoryImpl(addressBookDao)

    @Provides
    fun provideAccountListingMixin(
        interactor: AccountInteractor,
        addressIconGenerator: AddressIconGenerator
    ): AccountListingMixin = AccountListingProvider(interactor, addressIconGenerator)

    @Provides
    @Singleton
    fun provideCoingeckoPricesService(
        coingeckoApi: CoingeckoApi,
        chainsRepository: ChainsRepository
    ): CoingeckoPricesService {
        return CoingeckoPricesService(
            coingeckoApi,
            chainsRepository
        )
    }

    @Provides
    @Singleton
    fun provideChainlinkPricesService(
        ethereumSource: EthereumRemoteSource,
        chainsRepository: ChainsRepository
    ): ChainlinkPricesService {
        return ChainlinkPricesService(ethereumSource, chainsRepository)
    }

    @Provides
    @Singleton
    fun provideTonPricesService(
        tonSyncDataRepository: TonSyncDataRepository,
        chainsRepository: ChainsRepository,
        accountRepository: AccountRepository
    ): TonPricesService {
        return TonPricesService(
            tonSyncDataRepository,
            chainsRepository,
            accountRepository
        )
    }

    @Provides
    @Singleton
    fun providePricesSyncService(
        tokenPriceDao: TokenPriceDao,
        coingeckoPricesService: CoingeckoPricesService,
        chainlinkPricesService: ChainlinkPricesService,
        tonPricesService: TonPricesService,
        selectedFiat: SelectedFiat,
        availableFiatCurrencies: GetAvailableFiatCurrencies,
    ): PricesSyncService {
        return PricesSyncService(
            tokenPriceDao,
            coingeckoPricesService,
            chainlinkPricesService,
            tonPricesService,
            selectedFiat,
            availableFiatCurrencies
        )
    }

    @Provides
    @Singleton
    fun provideTransferServiceProvider(
        substrateSource: SubstrateRemoteSource,
        ethereumRemoteSource: EthereumRemoteSource,
        keyPairRepository: KeypairProvider,
        accountRepository: AccountRepository,
        tonRemoteSource: TonRemoteSource,
        assetDao: AssetDao,
        bitcoinIndexerClient: BitcoinIndexerClient,
        solanaRpcClient: SolanaRpcClient,
        solanaBalanceSync: SolanaBalanceSource,
        irohaToriiClient: IrohaToriiClient,
        sendPausePolicy: SendPausePolicy,
        quoteStore: jp.co.soramitsu.wallet.impl.data.repository.tranfser.NativeSendQuoteStore,
        preferences: jp.co.soramitsu.common.data.storage.Preferences,
        chainRegistry: ChainRegistry,
        operationDao: OperationDao,
        wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts,
        tonSendJournal: TonSendJournal
    ): TransferServiceProvider {
        return TransferServiceProvider(
            substrateSource,
            ethereumRemoteSource,
            keyPairRepository,
            accountRepository,
            tonRemoteSource,
            assetDao,
            bitcoinIndexerClient,
            solanaRpcClient,
            solanaBalanceSync,
            irohaToriiClient,
            sendPausePolicy = sendPausePolicy,
            quoteStore = quoteStore,
            sendJournal = jp.co.soramitsu.common.data.network.send.WalletSendJournal(preferences),
            currentChain = { chainRegistry.getChain(it) },
            wrappedAccounts = wrappedAccounts,
            onPaymentReleased = { payment, verified ->
                // The pending row from this app is closed: failed when the payment provably never reached the chain,
                // unknown when it was too old for its expiry to prove that.
                val reviewed = payment.reviewed
                if (reviewed != null) {
                    operationDao.getOperation(payment.transactionId)?.takeIf {
                        it.source == jp.co.soramitsu.coredb.model.OperationLocal.Source.APP && it.chainId == reviewed.chainId &&
                            it.address == reviewed.sender && it.status == jp.co.soramitsu.coredb.model.OperationLocal.Status.PENDING
                    }?.let {
                        operationDao.insert(it.copy(status = if (verified) jp.co.soramitsu.coredb.model.OperationLocal.Status.FAILED
                            else jp.co.soramitsu.coredb.model.OperationLocal.Status.UNKNOWN))
                    }
                }
            },
            tonSendJournal = tonSendJournal
        )
    }

    @Provides
    @Singleton
    fun provideSendPausePolicy(
        productFeatureToggleStore: ProductFeatureToggleStore,
        resourceManager: ResourceManager
    ): SendPausePolicy = SendPausePolicy(
        bitcoinSendEnabled = { productFeatureToggleStore.bitcoinSendEnabled },
        solanaSendEnabled = { productFeatureToggleStore.solanaSendEnabled },
        pausedErrorFactory = { chain ->
            SendPausedException(
                title = resourceManager.getString(R.string.paused_send_title),
                message = resourceManager.getString(R.string.paused_send_message, chain.name)
            )
        }
    )
}

/** One user-facing reason for every cross-chain provider (XCM, SORA bridges, Liberland) while paused. */
internal fun crossChainPausedReason(resourceManager: ResourceManager): () -> String = {
    resourceManager.getString(R.string.paused_cross_chain_message)
}
