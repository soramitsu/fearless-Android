@file:Suppress("EXPERIMENTAL_API_USAGE")

package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import jp.co.soramitsu.common.data.network.runtime.binding.AccountInfo
import jp.co.soramitsu.common.data.network.runtime.binding.AssetBalanceData
import jp.co.soramitsu.common.data.network.runtime.binding.AssetsAccountInfo
import jp.co.soramitsu.common.data.network.runtime.binding.EqAccountInfo
import jp.co.soramitsu.common.data.network.runtime.binding.EqOraclePricePoint
import jp.co.soramitsu.common.data.network.runtime.binding.EventRecord
import jp.co.soramitsu.common.data.network.runtime.binding.ExtrinsicStatusEvent
import jp.co.soramitsu.common.data.network.runtime.binding.OrmlTokensAccountData
import jp.co.soramitsu.common.data.network.runtime.binding.Phase
import jp.co.soramitsu.common.data.network.runtime.binding.SimpleBalanceData
import jp.co.soramitsu.common.data.network.runtime.binding.bindEquilibriumAssetRates
import jp.co.soramitsu.common.data.network.runtime.binding.bindExtrinsicStatusEventRecords
import jp.co.soramitsu.common.data.network.runtime.binding.bindOrNull
import jp.co.soramitsu.common.data.network.runtime.binding.getTyped
import jp.co.soramitsu.common.utils.Calls
import jp.co.soramitsu.common.utils.Modules
import jp.co.soramitsu.common.utils.orZero
import jp.co.soramitsu.common.utils.staking
import jp.co.soramitsu.common.utils.system
import jp.co.soramitsu.common.utils.tokens
import jp.co.soramitsu.common.utils.u64ArgumentFromStorageKey
import jp.co.soramitsu.core.extrinsic.ExtrinsicService
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.ChainAssetType
import jp.co.soramitsu.core.rpc.RpcCalls
import jp.co.soramitsu.core.rpc.calls.getBlock
import jp.co.soramitsu.core.runtime.storage.returnType
import jp.co.soramitsu.core.utils.soraAssetIdCode
import jp.co.soramitsu.runtime.ext.accountIdOf
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.bokoloCashTokenId
import jp.co.soramitsu.runtime.storage.source.StorageDataSource
import jp.co.soramitsu.runtime.storage.source.queryNonNull
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.runtime.AccountId
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import jp.co.soramitsu.fearless_utils.runtime.definitions.registry.TypeRegistry
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.composite.DictEnum
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.composite.Struct
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.fromHexOrNull
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.primitives.FixedByteArray
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.fearless_utils.runtime.metadata.module
import jp.co.soramitsu.fearless_utils.runtime.metadata.storage
import jp.co.soramitsu.fearless_utils.runtime.metadata.storageKey
import jp.co.soramitsu.wallet.api.data.cache.bindAccountInfoOrDefault
import jp.co.soramitsu.wallet.api.data.cache.bindAssetsAccountData
import jp.co.soramitsu.wallet.api.data.cache.bindEquilibriumAccountData
import jp.co.soramitsu.wallet.api.data.cache.bindOrmlTokensAccountDataOrDefault
import jp.co.soramitsu.wallet.impl.data.network.blockchain.bindings.bindTransferExtrinsic
import jp.co.soramitsu.wallet.impl.data.repository.totalBalance
import jp.co.soramitsu.wallet.impl.domain.model.CBDCTransferParams
import jp.co.soramitsu.wallet.impl.domain.model.SubstrateTransferParams
import jp.co.soramitsu.wallet.impl.domain.model.Transfer

class WssSubstrateSource(
    private val rpcCalls: RpcCalls,
    private val remoteStorageSource: StorageDataSource,
    private val extrinsicService: ExtrinsicService,
    /** Sends a transfer once and keeps it until its outcome is known; without it the transfer is sent untracked. */
    private val transferSubmitter: SubstrateTransferSubmitter? = null
) : SubstrateRemoteSource {

    override suspend fun getAccountFreeBalance(chainAsset: Asset, accountId: AccountId): BigInteger {
        return when (val info = getAccountInfo(chainAsset, accountId)) {
            is OrmlTokensAccountData -> info.free
            is AccountInfo -> info.data.free
            is EqAccountInfo -> info.data.balances[chainAsset.currency].orZero()
            is AssetsAccountInfo -> info.balance
            else -> BigInteger.ZERO
        }
    }

    override suspend fun getAccountSpendableBalance(chainAsset: Asset, accountId: AccountId): BigInteger =
        getAccountInfo(chainAsset, accountId).spendableBalance(chainAsset.currency)

    override suspend fun getTotalBalance(chainAsset: Asset, accountId: AccountId): BigInteger {
        return when (val info = getAccountInfo(chainAsset, accountId)) {
            is OrmlTokensAccountData -> info.totalBalance
            is AccountInfo -> info.totalBalance
            is EqAccountInfo -> info.data.balances[chainAsset.currency].orZero()
            is AssetsAccountInfo -> info.balance
            else -> BigInteger.ZERO
        }
    }

    // typeExtra, like the balance loader. SORA XOR is typed soraAsset in the registry but lives in System.Account;
    // Tokens.Accounts holds no XOR entry, so reading by the registry type (as 4.2.0 did here) reported zero XOR.
    @Suppress("IMPLICIT_CAST_TO_ANY")
    private suspend fun getAccountInfo(chainAsset: Asset, accountId: AccountId) = when (chainAsset.typeExtra) {
        null, ChainAssetType.Normal,
        ChainAssetType.SoraUtilityAsset -> {
            getDefaultAccountInfo(chainAsset.chainId, accountId)
        }

        ChainAssetType.OrmlChain,
        ChainAssetType.OrmlAsset,
        ChainAssetType.ForeignAsset,
        ChainAssetType.StableAssetPoolToken,
        ChainAssetType.LiquidCrowdloan,
        ChainAssetType.VToken,
        ChainAssetType.VSToken,
        ChainAssetType.SoraAsset,
        ChainAssetType.AssetId,
        ChainAssetType.Token2,
        ChainAssetType.Xcm,
        ChainAssetType.Stable -> {
            getOrmlTokensAccountData(chainAsset, accountId)
        }

        ChainAssetType.Equilibrium -> {
            getEquilibriumAccountInfo(chainAsset, accountId)
        }

        ChainAssetType.Assets -> {
            getAssetsAccountInfo(chainAsset, accountId)
        }

        else -> null
    }

    private suspend fun getDefaultAccountInfo(
        chainId: ChainId,
        accountId: AccountId
    ): AccountInfo {
        return remoteStorageSource.query(
            chainId = chainId,
            keyBuilder = {
                it.metadata.system().storage("Account").storageKey(it, accountId)
            },
            binding = { scale, runtime ->
                bindAccountInfoOrDefault(scale, runtime)
            }
        )
    }

    override suspend fun getEquilibriumAccountInfo(
        asset: Asset,
        accountId: AccountId
    ): EqAccountInfo? {
        return remoteStorageSource.query(
            chainId = asset.chainId,
            keyBuilder = {
                it.metadata.system().storage("Account").storageKey(it, accountId)
            },
            binding = { scale, runtime ->
                bindEquilibriumAccountData(scale, runtime)
            }
        )
    }

    override suspend fun getAssetsAccountInfo(
        asset: Asset,
        accountId: AccountId
    ): AssetsAccountInfo? {
        return remoteStorageSource.query(
            chainId = asset.chainId,
            keyBuilder = {
                it.metadata.module(Modules.ASSETS).storage("Account").storageKey(it, asset.currency, accountId)
            },
            binding = { scale, runtime ->
                bindAssetsAccountData(scale, runtime)
            }
        )
    }

    override suspend fun getEquilibriumAssetRates(asset: Asset): Map<BigInteger, EqOraclePricePoint?> {
        return remoteStorageSource.queryByPrefix(
            chainId = asset.chainId,
            prefixKeyBuilder = { it.metadata.module(Modules.ORACLE).storage("PricePoints").storageKey(it) },
            keyExtractor = { it.u64ArgumentFromStorageKey() },
            binding = { scale, runtime, _ ->
                bindEquilibriumAssetRates(scale, runtime)
            }
        )
    }

    private suspend fun getOrmlTokensAccountData(asset: Asset, accountId: AccountId): OrmlTokensAccountData {
        return remoteStorageSource.query(
            chainId = asset.chainId,
            keyBuilder = {
                it.metadata.tokens().storage("Accounts").storageKey(it, accountId, asset.currency)
            },
            binding = { scale, runtime ->
                bindOrmlTokensAccountDataOrDefault(scale, runtime)
            }
        )
    }

    override suspend fun getTransferFee(
        chain: Chain,
        transfer: Transfer,
        additional: (suspend ExtrinsicBuilder.() -> Unit)?,
        batchAll: Boolean
    ): BigInteger {
        val transferParams = transfer.additionalParams as? SubstrateTransferParams
        val accountId = chain.accountIdOf(transfer.sender)

        return extrinsicService.estimateFee(
            chain = chain,
            accountId = accountId,
            useBatchAll = batchAll,
            tip = transferParams?.tipInPlanks,
            appId = transferParams?.appId,
            formExtrinsic = {
                transfer(chain, transfer, this.runtime.typeRegistry)
                additional?.invoke(this)
            }
        )
    }

    override suspend fun performTransfer(
        accountId: AccountId,
        chain: Chain,
        transfer: Transfer,
        additional: (suspend ExtrinsicBuilder.() -> Unit)?,
        batchAll: Boolean
    ): String {
        val transferParams = requireNotNull(transfer.additionalParams as? SubstrateTransferParams)
        val formExtrinsic: suspend ExtrinsicBuilder.() -> Unit = {
            transfer(chain, transfer, this.runtime.typeRegistry)
            additional?.invoke(this)
        }
        transferSubmitter?.let { submitter ->
            return submitter.submit(accountId, chain, transfer, batchAll, transferParams.tipInPlanks, transferParams.appId, formExtrinsic)
        }

        return extrinsicService.submitExtrinsic(
            chain = chain,
            accountId = accountId,
            useBatchAll = batchAll,
            tip = transferParams.tipInPlanks,
            appId = transferParams.appId,
            formExtrinsic = formExtrinsic
        ).getOrThrow()
    }

    override suspend fun fetchAccountTransfersInBlock(
        chainId: ChainId,
        blockHash: String,
        accountId: ByteArray
    ): Result<List<TransferExtrinsicWithStatus>> = runCatching {
        val block = rpcCalls.getBlock(chainId, blockHash)

        val extrinsics = remoteStorageSource.queryNonNull(
            chainId = chainId,
            keyBuilder = { it.metadata.system().storage("Events").storageKey() },
            binding = { scale, runtime ->
                val statuses = bindExtrinsicStatusEventRecords(scale, runtime)
                    .filter { it.phase is Phase.ApplyExtrinsic }
                    .associateBy { (it.phase as Phase.ApplyExtrinsic).extrinsicId.toInt() }

                buildExtrinsics(runtime, statuses, block.block.extrinsics)
            },
            at = blockHash
        )

        extrinsics.filter { transferWithStatus ->
            val extrinsic = transferWithStatus.extrinsic

            extrinsic.senderId.contentEquals(accountId) || extrinsic.recipientId.contentEquals(accountId)
        }
    }

    override suspend fun getControllerAccount(chainId: ChainId, currentAccountId: AccountId): AccountId? {
        return remoteStorageSource.query(
            chainId = chainId,
            keyBuilder = { runtime -> runtime.metadata.staking().storage("Bonded").storageKey(runtime, currentAccountId) },
            binding = { scale, _ -> scale?.fromHex() }
        )
    }

    override suspend fun getStashAccount(chainId: ChainId, currentAccountId: AccountId): AccountId? {
        return remoteStorageSource.query(
            chainId = chainId,
            keyBuilder = { runtime -> runtime.metadata.staking().storage("Ledger").storageKey(runtime, currentAccountId) },
            binding = { scale, runtime ->
                scale ?: return@query null
                val type = runtime.metadata.staking().storage("Ledger").returnType()
                val dynamicInstance = type.fromHexOrNull(runtime, scale) ?: return@query null

                (dynamicInstance as? Struct.Instance)?.getTyped("stash") ?: return@query null
            }
        )
    }

    private fun buildExtrinsics(
        runtime: RuntimeSnapshot,
        statuses: Map<Int, EventRecord<ExtrinsicStatusEvent>>,
        extrinsicsRaw: List<String>
    ): List<TransferExtrinsicWithStatus> {
        return extrinsicsRaw.mapIndexed { index, extrinsicScale ->
            val transferExtrinsic = bindOrNull { bindTransferExtrinsic(extrinsicScale, runtime) }

            transferExtrinsic?.let {
                val status = statuses[index]?.event

                TransferExtrinsicWithStatus(transferExtrinsic, status)
            }
        }.filterNotNull()
    }

    private fun ExtrinsicBuilder.transfer(chain: Chain, transfer: Transfer, typeRegistry: TypeRegistry): ExtrinsicBuilder {
        val accountId = chain.accountIdOf(transfer.recipient)

        if (transfer.chainAsset.currencyId == bokoloCashTokenId) {
            return xorlessTransfer(accountId, transfer)
        }

        val useDefaultTransfer =
            transfer.chainAsset.currency == null || transfer.chainAsset.typeExtra == null || transfer.chainAsset.typeExtra == ChainAssetType.Normal

        if (useDefaultTransfer) {
            val chainCanTransferAllowDeath = this.runtime.metadata.module(Modules.BALANCES).calls?.contains(Calls.BALANCES_TRANSFER_ALLOW_DEATH) ?: false
            return if (chainCanTransferAllowDeath) {
                defaultTransferAllowDeath(accountId, transfer, typeRegistry)
            } else {
                defaultTransfer(accountId, transfer, typeRegistry)
            }
        }
        return when (transfer.chainAsset.typeExtra) {
            ChainAssetType.OrmlChain -> ormlChainTransfer(accountId, transfer)

            ChainAssetType.SoraAsset,
            ChainAssetType.SoraUtilityAsset -> soraAssetTransfer(accountId, transfer)

            ChainAssetType.OrmlAsset,
            ChainAssetType.ForeignAsset,
            ChainAssetType.StableAssetPoolToken,
            ChainAssetType.LiquidCrowdloan,
            ChainAssetType.VToken,
            ChainAssetType.VSToken,
            ChainAssetType.Token2,
            ChainAssetType.AssetId,
            ChainAssetType.Xcm,
            ChainAssetType.Stable -> ormlAssetTransfer(accountId, transfer, typeRegistry)

            ChainAssetType.Equilibrium -> equilibriumAssetTransfer(accountId, transfer)

            ChainAssetType.Assets -> assetsAssetTransfer(accountId, transfer)

            ChainAssetType.Unknown -> error("Token ${transfer.chainAsset.symbol} not supported, chain ${chain.name}")
            else -> error("Token ${transfer.chainAsset.symbol} not supported, chain ${chain.name}")
        }
    }

    private fun ExtrinsicBuilder.equilibriumAssetTransfer(
        accountId: AccountId,
        transfer: Transfer
    ): ExtrinsicBuilder = call(
        moduleName = Modules.EQBALANCES,
        callName = "transfer",
        arguments = mapOf(
            "asset" to transfer.chainAsset.currency,
            "to" to accountId,
            "value" to transfer.amountInPlanks
        )
    )

    private fun ExtrinsicBuilder.assetsAssetTransfer(
        accountId: AccountId,
        transfer: Transfer
    ): ExtrinsicBuilder = call(
        moduleName = Modules.ASSETS,
        callName = "transfer",
        arguments = mapOf(
            "id" to transfer.chainAsset.currency,
            "target" to DictEnum.Entry("Id", accountId),
            "amount" to transfer.amountInPlanks
        )
    )

    private fun ExtrinsicBuilder.ormlAssetTransfer(
        accountId: AccountId,
        transfer: Transfer,
        typeRegistry: TypeRegistry
    ): ExtrinsicBuilder {
        @Suppress("IMPLICIT_CAST_TO_ANY")
        val dest = when (typeRegistry["Address"]) {
            is FixedByteArray -> accountId // asset type 'assetId'
            else -> DictEnum.Entry(
                name = "Id",
                value = accountId
            )
        }

        return call(
            moduleName = Modules.CURRENCIES,
            callName = "transfer",
            arguments = mapOf(
                "dest" to dest,
                "currency_id" to transfer.chainAsset.currency,
                "amount" to transfer.amountInPlanks
            )
        )
    }

    private fun ExtrinsicBuilder.soraAssetTransfer(
        accountId: AccountId,
        transfer: Transfer
    ) = call(
        moduleName = Modules.ASSETS,
        callName = "transfer",
        arguments = mapOf(
            "asset_id" to transfer.chainAsset.currency,
            "to" to accountId,
            "amount" to transfer.amountInPlanks
        )
    )

    private fun ExtrinsicBuilder.ormlChainTransfer(
        accountId: AccountId,
        transfer: Transfer
    ) = call(
        moduleName = Modules.TOKENS,
        callName = "transfer",
        arguments = mapOf(
            "dest" to accountId,
            "currency_id" to transfer.chainAsset.currency,
            "amount" to transfer.amountInPlanks
        )
    )
    private fun ExtrinsicBuilder.xorlessTransfer(
        recipientAccountId: AccountId,
        transfer: Transfer
    ): ExtrinsicBuilder {
        val cbdcParams = requireNotNull(transfer.additionalParams as? CBDCTransferParams) { "Wrong transfer params type for CBDC transfer" }
        val call = call(
            moduleName = "LiquidityProxy",
            callName = "xorless_transfer",
            arguments = mapOf(
                "dex_id" to BigInteger.ZERO,
                "asset_id" to Struct.Instance(mapOf("code" to soraAssetIdCode(transfer.chainAsset.currencyId))),
                "receiver" to recipientAccountId,
                "amount" to transfer.amountInPlanks,

                "desired_xor_amount" to transfer.estimateFeeInPlanks.orZero(),
                "max_amount_in" to cbdcParams.maxAmountInPlanks.orZero(),

                "selected_source_types" to emptyList<DictEnum.Entry<Any?>>(),
                "filter_mode" to DictEnum.Entry(
                    name = "Disabled",
                    value = null
                ),
                "additional_data" to cbdcParams.comment?.toByteArray()
            )
        )
        return call
    }

    private fun ExtrinsicBuilder.defaultTransfer(
        accountId: AccountId,
        transfer: Transfer,
        typeRegistry: TypeRegistry
    ): ExtrinsicBuilder {
        @Suppress("IMPLICIT_CAST_TO_ANY")
        val dest = when (typeRegistry["Address"]) { // this logic was added to support Moonbeam/Moonriver chains; todo separate assets in json like orml
            is FixedByteArray -> accountId
            else -> DictEnum.Entry(
                name = "Id",
                value = accountId
            )
        }
        return call(
            moduleName = Modules.BALANCES,
            callName = "transfer",
            arguments = mapOf(
                "dest" to dest,
                "value" to transfer.amountInPlanks
            )
        )
    }

    private fun ExtrinsicBuilder.defaultTransferAllowDeath(
        accountId: AccountId,
        transfer: Transfer,
        typeRegistry: TypeRegistry
    ): ExtrinsicBuilder {
        @Suppress("IMPLICIT_CAST_TO_ANY")
        val dest = when (typeRegistry["Address"]) { // this logic was added to support Moonbeam/Moonriver chains; todo separate assets in json like orml
            is FixedByteArray -> accountId
            else -> DictEnum.Entry(
                name = "Id",
                value = accountId
            )
        }
        return call(
            moduleName = Modules.BALANCES,
            callName = Calls.BALANCES_TRANSFER_ALLOW_DEATH,
            arguments = mapOf(
                "dest" to dest,
                "value" to transfer.amountInPlanks
            )
        )
    }
}

internal fun AssetBalanceData?.spendableBalance(currency: Any?): BigInteger {
    val amount = when (this) {
        is OrmlTokensAccountData -> free - frozen
        is AccountInfo -> data.free - data.miscFrozen.max(data.feeFrozen)
        is EqAccountInfo -> (currency as? BigInteger)?.let(data.balances::get).orZero() - data.lock
        is AssetsAccountInfo -> if (status == FROZEN_ASSET_STATUS) BigInteger.ZERO else balance
        is SimpleBalanceData -> balance
        else -> BigInteger.ZERO
    }

    return amount.max(BigInteger.ZERO)
}

private const val FROZEN_ASSET_STATUS = "Frozen"
