package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.universalWalletRoot
import jp.co.soramitsu.account.api.domain.model.MetaAccount
import jp.co.soramitsu.account.api.domain.model.accountId
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendPlanner
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendRequest
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendService
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSource
import jp.co.soramitsu.common.data.network.iroha.IrohaToriiClient
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSource
import jp.co.soramitsu.common.data.network.solana.SolanaBalanceSyncSendBalanceProvider
import jp.co.soramitsu.common.data.network.solana.SolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaSendRequest
import jp.co.soramitsu.common.data.network.solana.SolanaSendService
import jp.co.soramitsu.common.data.network.solana.SolanaTokenProgram
import jp.co.soramitsu.common.data.network.solana.SolanaTokenSendRequest
import jp.co.soramitsu.common.data.network.solana.SolanaTransferTransactionBuilder
import jp.co.soramitsu.common.model.UniversalWalletIndexedAssetBalance
import jp.co.soramitsu.common.model.UniversalWalletDerivationPaths
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.BitcoinKeyDerivation
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.IrohaAddressCodec.RecipientProblem
import jp.co.soramitsu.common.utils.IrohaKeyDerivation
import jp.co.soramitsu.common.utils.SolanaKeyDerivation
import jp.co.soramitsu.common.utils.requireValue
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.core.utils.toLongExact
import jp.co.soramitsu.core.utils.utilityAsset
import jp.co.soramitsu.coredb.dao.AssetDao
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.runtime.ext.accountIdOf
import jp.co.soramitsu.runtime.ext.hasNonCanonicalUniversalWalletIrohaIdentity
import jp.co.soramitsu.runtime.ext.isUniversalWalletBitcoin
import jp.co.soramitsu.runtime.ext.irohaRecipientProblem
import jp.co.soramitsu.runtime.ext.isUniversalWalletIroha
import jp.co.soramitsu.runtime.ext.isUniversalWalletSolana
import jp.co.soramitsu.runtime.ext.normalizedBitcoinAddress
import jp.co.soramitsu.runtime.ext.normalizedIrohaAddress
import jp.co.soramitsu.runtime.ext.normalizedSolanaAddress
import jp.co.soramitsu.runtime.ext.universalWalletBitcoinIndexerNetwork
import jp.co.soramitsu.runtime.ext.universalWalletIrohaNetwork
import jp.co.soramitsu.runtime.ext.universalWalletSolanaIndexerNetwork
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.TonRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.SubstrateRemoteSource
import jp.co.soramitsu.wallet.impl.domain.SendPausePolicy
import jp.co.soramitsu.wallet.impl.domain.model.SubstrateTransferParams
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import jp.co.soramitsu.wallet.impl.domain.model.amountFromPlanks
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.math.BigDecimal
import java.math.BigInteger

class TransferServiceProvider(
    private val substrateSource: SubstrateRemoteSource,
    private val ethereumRemoteSource: EthereumRemoteSource,
    private val keyPairRepository: KeypairProvider,
    private val accountRepository: AccountRepository,
    private val tonRemoteSource: TonRemoteSource,
    private val assetDao: AssetDao,
    private val bitcoinIndexerClient: BitcoinIndexerClient,
    private val solanaRpcClient: SolanaRpcClient,
    private val solanaBalanceSync: SolanaBalanceSource,
    private val irohaToriiClient: IrohaToriiClient,
    private val irohaTransferSigner: IrohaTransferSigner = UnavailableIrohaTransferSigner,
    private val sendPausePolicy: SendPausePolicy = SendPausePolicy.Unrestricted,
    private val quoteStore: NativeSendQuoteStore = NativeSendQuoteStore(),
    private val sendJournal: jp.co.soramitsu.common.data.network.send.WalletSendJournal? = null,
    private val currentChain: (suspend (String) -> Chain)? = null,
    private val wrappedAccounts: jp.co.soramitsu.wallet.impl.data.BitcoinWrappedAccounts? = null,
    /**
     * Told before a retained payment is released because it can never land, so its history row can close;
     * `verified` is false when the payment was too old for its expiry to show that nothing left the wallet.
     */
    private val onPaymentReleased: suspend (jp.co.soramitsu.common.data.network.send.PendingWalletSend, Boolean) -> Unit = { _, _ -> },
    /** The TON wallets' last messages, shared with TON Connect. */
    private val tonSendJournal: jp.co.soramitsu.wallet.impl.data.network.blockchain.TonSendJournal? = null
) {
    /**
     * [additional] calls and [batchAll] are part of the reviewed extrinsic. Only a Substrate send can carry them;
     * every other service refuses them rather than signing a transfer without them.
     */
    fun provide(
        chain: Chain,
        additional: (suspend ExtrinsicBuilder.() -> Unit)? = null,
        batchAll: Boolean = false
    ): TransferService {
        require(!chain.hasNonCanonicalUniversalWalletIrohaIdentity()) { "Non-canonical Iroha chain identity" }
        if (sendPausePolicy.isPaused(chain)) {
            return PausedTransferService { sendPausePolicy.pausedError(chain) }
        }
        val service = if (chain.isUniversalWalletBitcoin()) {
            BitcoinTransferService(
                chain = chain,
                accountRepository = accountRepository,
                client = bitcoinIndexerClient,
                quotes = quoteStore,
                executor = NativeSendExecutor(requireNotNull(sendJournal), onPaymentReleased),
                pausePolicy = sendPausePolicy,
                wrappedAccounts = wrappedAccounts
            )
        } else if (chain.isUniversalWalletSolana()) {
            SolanaTransferService(
                chain = chain,
                accountRepository = accountRepository,
                rpcClient = solanaRpcClient,
                quotes = quoteStore,
                executor = NativeSendExecutor(requireNotNull(sendJournal), onPaymentReleased),
                pausePolicy = sendPausePolicy,
                currentChain = { currentChain?.invoke(chain.id) ?: chain },
                knownTokenAccounts = { wallet, mint ->
                    chain.universalWalletSolanaIndexerNetwork()?.let { solanaBalanceSync.knownTokenAccounts(wallet, it, mint) }.orEmpty()
                }
            )
        } else if (chain.isUniversalWalletIroha()) {
            IrohaTransferService(
                chain = chain,
                accountRepository = accountRepository,
                toriiClient = irohaToriiClient,
                signer = irohaTransferSigner,
                quotes = quoteStore,
                pausePolicy = sendPausePolicy,
                currentChain = { currentChain?.invoke(chain.id) ?: chain }
            )
        } else when (chain.ecosystem) {
            Ecosystem.EthereumBased, Ecosystem.Substrate -> SubstrateTransferService(
                chain,
                substrateSource,
                additional,
                batchAll
            )
            Ecosystem.Ethereum -> EthereumTransferService(
                chain,
                ethereumRemoteSource,
                keyPairRepository
            )
            Ecosystem.Ton -> TonTransferService(chain, keyPairRepository, accountRepository, tonRemoteSource, assetDao, tonSendJournal)
            else -> throw IllegalStateException("Unsupported chain for transfers: ${chain.name}, ecosystem: ${chain.ecosystem.name}")
        }
        require(service is SubstrateTransferService || (additional == null && !batchAll)) {
            "Additional calls and batching need a Substrate transfer, not ${chain.name}"
        }
        return service
    }
}

interface TransferService {
    suspend fun getTransferFee(transfer: Transfer): BigDecimal
    /** Protocol-specific exact maximum; unsupported protocols retain their existing quick inputs. */
    suspend fun getTransferMaxAmount(transfer: Transfer): BigDecimal = throw UnsupportedOperationException()
    fun observeTransferFee(transfer: Transfer): Flow<BigDecimal>
    suspend fun transfer(transfer: Transfer): String
}

/** Only public fields may reach a fee provider. The same immutable values are used again before signing. */
data class IrohaTransferFeeRequest(
    val network: UniversalWalletRegistry.IrohaNetwork,
    val authority: String,
    val signingPublicKeyHex: String,
    val destinationAccountId: String,
    val amount: String
)

interface IrohaTransferSigner {
    suspend fun quoteNativeFee(request: IrohaTransferFeeRequest): BigDecimal =
        throw IllegalStateException("Iroha transfer fee quote is unavailable")

    suspend fun buildAndSignTransfer(request: IrohaTransferSigningRequest): IrohaSignedTransfer
}

object UnavailableIrohaTransferSigner : IrohaTransferSigner {
    override suspend fun buildAndSignTransfer(request: IrohaTransferSigningRequest): IrohaSignedTransfer {
        throw IllegalStateException("Iroha transfer signing codec is unavailable")
    }
}

data class IrohaTransferSigningRequest(
    val amount: String,
    val assetDefinitionId: String,
    val authority: String,
    val chainId: String,
    val derivationPath: String,
    val destinationAccountId: String,
    val mnemonicOrSeed: String,
    val network: String,
    val signingPublicKeyHex: String,
    val sourceAccountId: String,
    val sourceAssetId: String,
    val transactionMetadata: IrohaTransferMetadata = IrohaTransferMetadata.empty(),
    /** The BIP39 passphrase under which [mnemonicOrSeed] derives [signingPublicKeyHex]. */
    val passphrase: String = "",
    val approvedMaxFee: String? = null,
    val networkId: String? = null
) {
    override fun toString(): String = "IrohaTransferSigningRequest(redacted)"
}

class IrohaSignedTransfer(
    val signedTransaction: ByteArray,
    val transactionHashHex: String? = null
)

class IrohaTransferService(
    private val chain: Chain,
    private val accountRepository: AccountRepository,
    private val toriiClient: IrohaToriiClient,
    private val signer: IrohaTransferSigner,
    private val quotes: NativeSendQuoteStore = NativeSendQuoteStore(),
    pausePolicy: SendPausePolicy = SendPausePolicy.Unrestricted,
    currentChain: suspend () -> Chain = { chain }
) : TransferService {
    private val guard = NativeSendAccountGuard(chain, accountRepository, pausePolicy, currentChain = currentChain)

    override suspend fun getTransferFee(transfer: Transfer): BigDecimal {
        val request = publicRequest(transfer).second
        val id = transfer.quoteId
        if (signer !is TairaPaymentSigner || id == null) return quote(request)
        val binding = guard.bind(transfer)
        return quotes.getOrCreate(id, binding) {
            val amount = quote(request)
            guard.requireCurrent(binding)
            NativeSendQuoteStore.Quote.Iroha(binding, NativeSendReview(transfer.amount, amount), request)
        }.review.totalFee
    }

    override suspend fun getTransferMaxAmount(transfer: Transfer): BigDecimal {
        if (signer !is TairaPaymentSigner) throw unsupported("Iroha transfer fee quote is unavailable")
        val binding = guard.bind(transfer)
        val request = publicRequest(transfer).second
        val available = spendableXor(request, requireNotNull(request.network.toriiBaseUrl))
        var proposed = available
        repeat(4) {
            if (proposed.signum() <= 0) throw NativeSendException(NativeSendException.Code.QUOTE_EXPIRED)
            val fee = quote(request.copy(amount = proposed.stripTrailingZeros().toPlainString()))
            val updated = available - fee
            if (updated.compareTo(proposed) == 0) {
                guard.requireCurrent(binding)
                return updated
            }
            proposed = updated
        }
        throw NativeSendException(NativeSendException.Code.QUOTE_EXPIRED)
    }

    private suspend fun quote(request: IrohaTransferFeeRequest): BigDecimal {
        val fee = signer.quoteNativeFee(request).stripTrailingZeros()
        if (fee.signum() <= 0 || fee.scale() > request.network.nativeAsset.decimals) {
            throw unsupported("Invalid Iroha fee quote")
        }
        return fee
    }

    override fun observeTransferFee(transfer: Transfer): Flow<BigDecimal> {
        return flow { emit(getTransferFee(transfer)) }
    }

    override suspend fun transfer(transfer: Transfer): String {
        if (signer is TairaPaymentSigner) return transferReviewed(transfer, signer)
        val approved = transfer.estimateFee ?: throw unsupported("Iroha fee review is required")
        if (approved.compareTo(getTransferFee(transfer)) != 0) throw unsupported("Iroha fee changed")
        val context = resolveContext(transfer)
        return signAndSubmit(context.copy(signingRequest = context.signingRequest.copy(approvedMaxFee = approved.toPlainString())))
    }

    private suspend fun transferReviewed(transfer: Transfer, signer: TairaPaymentSigner): String {
        val binding = guard.bind(transfer)
        val id = transfer.quoteId ?: throw NativeSendException(NativeSendException.Code.REVIEW_REQUIRED)
        val reviewed = quotes.requireQuote(id, binding) as? NativeSendQuoteStore.Quote.Iroha
            ?: throw NativeSendException(NativeSendException.Code.REVIEW_REQUIRED)
        val approved = reviewed.review.networkFee
        val request = publicRequest(transfer).second
        if (request != reviewed.payment || transfer.amount.compareTo(reviewed.review.amount) != 0 ||
            transfer.estimateFee?.compareTo(approved) != 0 || transfer.additionalParams != null) {
            throw NativeSendException(NativeSendException.Code.REVIEW_REQUIRED)
        }
        val origin = requireNotNull(request.network.toriiBaseUrl)
        val settlement = IrohaTransactionSettlement(toriiClient)
        // Names the ledger's balances and the account, not their formats: a payment left open before the network changes
        // its addresses still holds the next one.
        val account = requireNotNull(IrohaAddressCodec.committedAddress(request.authority))
        return signer.journal.execute(
            scope = "iroha:${request.network.balancesOrigin}:$account",
            id = id,
            fingerprint = binding.fingerprint,
            current = { guard.requireCurrent(binding) },
            prepare = {
                if (quote(request).compareTo(approved) != 0) throw NativeSendException(NativeSendException.Code.QUOTE_EXPIRED)
                guard.requireCurrent(binding)
                val balance = spendableXor(request, origin)
                val cost = request.amount.toBigDecimal() + approved
                if (cost > balance || transfer.sendMax && balance.compareTo(cost) != 0) {
                    throw NativeSendException(NativeSendException.Code.QUOTE_EXPIRED)
                }
                val root = guard.root(binding)
                guard.requireCurrent(binding)
                val signing = signingRequest(request, root.mnemonic, root.passphrase).copy(approvedMaxFee = approved.toPlainString())
                signer.buildAndSignTransfer(signing)
            },
            submit = { settlement.submitAndWait(origin, it) },
            reconcile = { settlement.awaitState(origin, it) }
        )
    }

    /** Only a global balance of the pinned definition can pay both the transfer and its fee. */
    private suspend fun spendableXor(request: IrohaTransferFeeRequest, origin: String): BigDecimal {
        val network = request.network
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var amount: BigDecimal? = null
        do {
            val page = toriiClient.accountAssets(request.authority, origin, 500, cursor, network)
            for (row in page.items) {
                if (row.asset != network.nativeAsset.id || row.scope != "global") continue
                require(row.accountId == request.authority && amount == null && XOR_AMOUNT.matches(row.quantity))
                amount = row.quantity.toBigDecimal()
            }
            cursor = page.nextCursor ?: break
            require(seen.add(cursor) && seen.size < 100)
        } while (true)
        return amount ?: throw NativeSendException(NativeSendException.Code.QUOTE_EXPIRED)
    }

    /**
     * Operator-only funded-smoke seam. Production DI remains fail closed because it supplies
     * [UnavailableIrohaTransferSigner]; this method does not alter any release enablement flag.
     */
    suspend fun transferWalletSmokeEvidence(
        transfer: Transfer,
        untrustedMetadata: Map<*, *>
    ): String {
        // Snapshot and validate operator input before account, key, signer, or Torii work.
        val validatedMetadata = IrohaTransferMetadata.walletSmoke(untrustedMetadata)
        val evidenceNetwork = chain.universalWalletIrohaNetwork()
        if (evidenceNetwork != UniversalWalletRegistry.nexus) {
            throw unsupported("Iroha wallet-smoke evidence requires SORA Nexus")
        }
        val evidenceToriiBaseUrl = chain.externalApi?.history
            ?.takeIf { it.type == Chain.ExternalApi.Section.Type.IROHA }
            ?.url
            ?.takeIf(String::isNotBlank)
            ?: evidenceNetwork.toriiBaseUrl
            ?: throw unsupported("Canonical SORA Nexus Minamoto endpoint is unavailable")
        val canonicalMinamoto = UniversalWalletRegistry.nexus.toriiBaseUrl
            ?: throw unsupported("Canonical SORA Nexus Minamoto endpoint is unavailable")
        if (evidenceToriiBaseUrl != canonicalMinamoto) {
            throw unsupported("Iroha wallet-smoke evidence requires canonical SORA Nexus Minamoto")
        }

        val context = resolveContext(transfer)
        if (
            context.signingRequest.network != IrohaTransferMetadata.NEXUS_NETWORK ||
            context.signingRequest.chainId != IrohaTransferMetadata.NEXUS_CHAIN_ID
        ) {
            throw unsupported("Iroha wallet-smoke evidence requires SORA Nexus")
        }
        if (context.toriiBaseUrl != canonicalMinamoto) {
            throw unsupported("Iroha wallet-smoke evidence requires canonical SORA Nexus Minamoto")
        }

        val evidenceContext = context.copy(
            signingRequest = context.signingRequest.withValidatedWalletSmokeMetadata(
                validatedMetadata
            )
        )
        return signAndSubmit(evidenceContext)
    }

    private suspend fun signAndSubmit(context: IrohaTransferContext): String {
        val signedTransfer = signer.buildAndSignTransfer(context.signingRequest)
        if (signedTransfer.signedTransaction.isEmpty()) {
            throw unsupported("Iroha transfer signer returned an empty transaction for ${chain.name}")
        }

        return IrohaTransactionSettlement(toriiClient).submitAndWait(context.toriiBaseUrl, signedTransfer)
    }

    private suspend fun publicRequest(transfer: Transfer): Pair<Long, IrohaTransferFeeRequest> {
        val network = chain.universalWalletIrohaNetwork()
            ?: throw unsupported("Iroha network is not configured for ${chain.name}")
        val toriiBaseUrl = chain.externalApi?.history
            ?.takeIf { it.type == Chain.ExternalApi.Section.Type.IROHA }
            ?.url
            ?.takeIf(String::isNotBlank)
            ?: network.toriiBaseUrl
            ?: throw unsupported("Iroha Torii endpoint is not configured for ${chain.name}")
        val metaAccount = accountRepository.getSelectedMetaAccount()
        val sourceAddress = metaAccount.address(chain)?.let(chain::normalizedIrohaAddress)
            ?: throw unsupported("Selected wallet has no Iroha account for ${chain.name}")
        // An address of data model 5 does not contain its key, so the key comes from the wallet and must make the address.
        val sourcePublicKeyHex = metaAccount.accountId(chain)?.toHexString(withPrefix = false)
            ?.takeIf { IrohaAddressCodec.accountHasKey(sourceAddress, it, network.chainDiscriminant) }
            ?: throw unsupported("Selected wallet has no Iroha key for ${chain.name}")
        val senderAddress = chain.normalizedIrohaAddress(transfer.sender)
            ?: throw unsupported("Iroha sender address is invalid for ${chain.name}")

        if (senderAddress != sourceAddress) {
            throw unsupported("Iroha sender does not match selected wallet for ${chain.name}")
        }

        // An address of the network's other format is refused, never converted: only its owner can say which account
        // they use now.
        val problem = chain.irohaRecipientProblem(transfer.recipient)
        val destinationAddress = chain.normalizedIrohaAddress(transfer.recipient)?.takeIf { problem == null }
            ?: throw unsupported("Iroha recipient address is ${(problem ?: RecipientProblem.INVALID).name.lowercase()} for ${chain.name}")
        val amount = transfer.amount.stripTrailingZeros().toPlainString().normalizeIrohaTransferAmount()
        val asset = transfer.chainAsset
        if (toriiBaseUrl != network.toriiBaseUrl || asset.id != network.nativeAsset.id ||
            asset.chainId != chain.id || asset.isNative != true || asset.precision != network.nativeAsset.decimals ||
            transfer.amount.stripTrailingZeros().scale() > asset.precision || sourceAddress == destinationAddress) {
            throw unsupported("Iroha asset definition id is invalid for ${chain.name}")
        }
        return metaAccount.id to IrohaTransferFeeRequest(network, sourceAddress, sourcePublicKeyHex, destinationAddress, amount)
    }

    private suspend fun resolveContext(transfer: Transfer): IrohaTransferContext {
        val (metaId, request) = publicRequest(transfer)
        if (signer === UnavailableIrohaTransferSigner) throw unsupported("Iroha transfer signing codec is unavailable")
        val network = request.network
        val sourceAddress = request.authority
        val root = accountRepository.universalWalletRoot(metaId)
            ?: throw unsupported("Iroha transfers require mnemonic root material for ${chain.name}")
        // A password wallet's account derives with its passphrase, or without it for an old address.
        val derivedAddresses = root.passphraseCandidates.map { passphrase ->
            passphrase to runCatching {
                val address = IrohaKeyDerivation.deriveAddress(
                    mnemonic = root.mnemonic,
                    passphrase = passphrase,
                    chainDiscriminant = network.chainDiscriminant
                )
                address.account.privateKey.fill(0)
                address.account.chainCode.fill(0)
                address.i105
            }.getOrNull()
        }
        if (derivedAddresses.all { it.second == null }) {
            throw unsupported("Iroha mnemonic root material is invalid for ${chain.name}")
        }
        val passphrase = derivedAddresses.firstOrNull { it.second == sourceAddress }?.first
            ?: throw unsupported("Iroha mnemonic does not match selected wallet for ${chain.name}")

        return IrohaTransferContext(
            toriiBaseUrl = requireNotNull(network.toriiBaseUrl),
            signingRequest = signingRequest(request, root.mnemonic, passphrase)
        )
    }

    private fun signingRequest(request: IrohaTransferFeeRequest, mnemonic: String, passphrase: String) =
        IrohaTransferSigningRequest(
            networkId = request.network.networkId,
            amount = request.amount,
            assetDefinitionId = request.network.nativeAsset.id,
            authority = request.authority,
            chainId = request.network.chainId,
            derivationPath = UniversalWalletDerivationPaths.IROHA_DEFAULT,
            destinationAccountId = request.destinationAccountId,
            mnemonicOrSeed = mnemonic,
            network = request.network.irohaTransferNetworkKey(),
            signingPublicKeyHex = request.signingPublicKeyHex,
            sourceAccountId = request.authority,
            sourceAssetId = "${request.network.nativeAsset.id}#${request.authority}",
            passphrase = passphrase
        )

    private fun String.normalizeIrohaTransferAmount(): String {
        if (!IROHA_AMOUNT_PATTERN.matches(this)) {
            throw unsupported("Iroha transfer amount is invalid for ${chain.name}")
        }

        val parts = split('.')
        val whole = parts[0].toBigInteger()
        val fraction = parts.getOrNull(1).orEmpty()
        if (whole == BigInteger.ZERO && fraction.all { it == '0' }) {
            throw unsupported("Iroha transfer amount must be greater than zero for ${chain.name}")
        }

        return this
    }

    private fun UniversalWalletRegistry.IrohaNetwork.irohaTransferNetworkKey(): String {
        return when (this) {
            UniversalWalletRegistry.taira -> "taira"
            UniversalWalletRegistry.nexus -> "nexus"
            else -> id
        }
    }

    private fun unsupported(message: String): IllegalStateException {
        return IllegalStateException(message)
    }

    private data class IrohaTransferContext(
        val toriiBaseUrl: String,
        val signingRequest: IrohaTransferSigningRequest
    )

    private companion object {
        val XOR_AMOUNT = Regex("(?:0|[1-9][0-9]{0,153})(?:[.][0-9]{1,9})?")
        val IROHA_AMOUNT_PATTERN = Regex("(?:0|[1-9]\\d*)(?:\\.\\d{1,28})?")
    }
}

class SubstrateTransferService(
    private val chain: Chain,
    private val substrateSource: SubstrateRemoteSource,
    /** Reviewed calls signed in the same extrinsic as the transfer, in fee and send alike. */
    private val additional: (suspend ExtrinsicBuilder.() -> Unit)? = null,
    private val batchAll: Boolean = false
) : TransferService {
    override suspend fun getTransferFee(transfer: Transfer): BigDecimal {
        val transferFee = substrateSource.getTransferFee(chain, transfer, additional, batchAll)
        return chain.utilityAsset?.amountFromPlanks(transferFee)
            ?: throw IllegalStateException("cannot calculate substrate fee ${chain.name}, fee: $transferFee")
    }

    override fun observeTransferFee(transfer: Transfer): Flow<BigDecimal> {
        return flow { emit(getTransferFee(transfer)) }
    }

    override suspend fun transfer(transfer: Transfer): String {
        require(transfer.additionalParams is SubstrateTransferParams) { "Wrong additional params type for substrate transfer" }

        // EthereumBased chains such as Moonbeam use 20-byte hex accounts, which an SS58 decode rejects.
        val accountId = chain.accountIdOf(transfer.sender)
        return substrateSource.performTransfer(
            accountId,
            chain,
            transfer,
            additional,
            batchAll
        )
    }
}

class EthereumTransferService(
    private val chain: Chain,
    private val ethereumRemoteSource: EthereumRemoteSource,
    private val keyPairRepository: KeypairProvider,
) : TransferService {
    override suspend fun getTransferFee(transfer: Transfer): BigDecimal {
        return observeTransferFee(transfer).first()
    }

    override fun observeTransferFee(transfer: Transfer): Flow<BigDecimal> {
        return ethereumRemoteSource.listenGas(transfer, chain).map {
            chain.utilityAsset?.amountFromPlanks(it)
                ?: throw IllegalStateException("cannot calculate ethereum fee ${chain.name}, fee: $it")
        }
    }

    override suspend fun transfer(transfer: Transfer): String {
        val accountId = transfer.sender.fromHex()
        // The provider decodes a new keypair for every read, so these bytes are ours to wipe on every exit.
        val privateKey = keyPairRepository.getKeypairFor(chain, accountId).privateKey
        try {
            return ethereumRemoteSource.performTransfer(chain, transfer, privateKey)
                .requireValue() // handle error
        } finally {
            privateKey.fill(0)
        }
    }
}
