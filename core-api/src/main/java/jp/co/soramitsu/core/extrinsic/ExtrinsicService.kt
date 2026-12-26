package jp.co.soramitsu.core.extrinsic

import jp.co.soramitsu.core.crypto.mapCryptoTypeToEncryption
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.extrinsic.keypair_provider.GuardedKeypairProvider
import jp.co.soramitsu.core.extrinsic.keypair_provider.WalletBoundKeypairProvider
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.extrinsic.mortality.Mortality
import jp.co.soramitsu.core.extrinsic.mortality.MortalityConstructor
import jp.co.soramitsu.core.models.IChain
import jp.co.soramitsu.core.rpc.RpcCalls
import jp.co.soramitsu.core.rpc.UngatedSubmission
import jp.co.soramitsu.core.runtime.IChainRegistry
import jp.co.soramitsu.fearless_utils.encrypt.MultiChainEncryption
import jp.co.soramitsu.fearless_utils.encrypt.EncryptionType
import jp.co.soramitsu.fearless_utils.encrypt.SignatureWrapper
import jp.co.soramitsu.fearless_utils.encrypt.Signer
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.encrypt.keypair.Keypair
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.generics.Era
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.instances.AddressInstanceConstructor
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.fearless_utils.wsrpc.request.runtime.chain.RuntimeVersion
import java.math.BigInteger
import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

private val DEFAULT_TIP = BigInteger.ZERO
private val DEFAULT_FEE_ACCOUNT_ID = ByteArray(32)
private val DEFAULT_FEE_KEYPAIR = BaseKeypair(ByteArray(32) { 1 }, ByteArray(32))

/**
 * Creates extrinsic builders. A builder that signs gets its runtime and metadata hash from [signingRuntimeSource]: on a
 * network that checks the metadata hash it signs Mode::Enabled with the hash of the metadata it is built from, and
 * creation fails when that hash cannot be computed. Fee builders sign nothing and use the network's runtime.
 */
class ExtrinsicBuilderFactory(
    private val rpcCalls: RpcCalls,
    private val chainRegistry: IChainRegistry,
    private val mortalityConstructor: MortalityConstructor,
    private val signingRuntimeSource: SigningRuntimeSource
) {
    /**
     * Resolve public runtime data without reading a key or signing a fee placeholder. A mutation is always mortal:
     * when no mortal era can be built this fails instead of signing an immortal transaction, which a node that
     * accepted it could include at any later time.
     *
     * @throws MetadataHashUnavailableException when the network checks the metadata hash and it cannot be computed
     */
    suspend fun createForAuthorizedSubmit(
        chain: IChain, accountId: ByteArray, keypairProvider: KeypairProvider, tip: BigInteger?, appId: BigInteger?
    ): AuthorizedExtrinsicBuilder {
        val cryptoType = keypairProvider.getCryptoTypeFor(chain, accountId)
        val mortality = mortalityConstructor.construct(chain)
        check(mortality.era is Era.Mortal) { "A mortal transaction era is unavailable" }
        val runtimeVersion = rpcCalls.getRuntimeVersion(chain.id)
        val signing = signingRuntimeSource.signingRuntime(chain, runtimeVersion)
        val nonce = rpcCalls.getAccountNonce(chain, accountId)
        val builder = create(
            chain, accountId, DEFAULT_FEE_KEYPAIR, mapCryptoTypeToEncryption(cryptoType),
            nonce, mortality, tip, appId,
            SigningContext(signing.runtime, runtimeVersion, signing.metadataHashToSign())
        )
        return AuthorizedExtrinsicBuilder(builder, mortality.validity, nonce)
    }

    suspend fun createForFee(chain: IChain): ExtrinsicBuilder {
        return create(
            chain = chain,
            accountId = DEFAULT_FEE_ACCOUNT_ID,
            keypair = DEFAULT_FEE_KEYPAIR,
            encryption = EncryptionType.ED25519,
            nonce = BigInteger.ZERO,
            mortality = mortalityConstructor.construct(chain),
            tip = null,
            appId = null
        )
    }

    suspend fun createForFee(
        chain: IChain,
        accountId: ByteArray,
        keypairProvider: KeypairProvider,
        tip: BigInteger?,
        appId: BigInteger?
    ): ExtrinsicBuilder {
        val cryptoType = keypairProvider.getCryptoTypeFor(chain, accountId)

        return create(
            chain = chain,
            accountId = accountId,
            keypair = DEFAULT_FEE_KEYPAIR,
            encryption = mapCryptoTypeToEncryption(cryptoType),
            nonce = rpcCalls.getAccountNonce(chain, accountId),
            mortality = mortalityConstructor.construct(chain),
            tip = tip,
            appId = appId
        )
    }

    private suspend fun create(
        chain: IChain,
        accountId: ByteArray,
        keypair: Keypair,
        encryption: EncryptionType,
        nonce: BigInteger,
        mortality: Mortality,
        tip: BigInteger?,
        appId: BigInteger?,
        signing: SigningContext? = null
    ): ExtrinsicBuilder {
        // Fee builders sign a placeholder only: they use the network runtime and Mode::Disabled, whose encoded size
        // is the same as Mode::Enabled's.
        val runtime = signing?.runtime ?: chainRegistry.getRuntime(chain.id)

        return ExtrinsicBuilder(
            runtime = runtime,
            keypair = keypair,
            nonce = nonce,
            runtimeVersion = signing?.runtimeVersion ?: rpcCalls.getRuntimeVersion(chain.id),
            genesisHash = chain.id.fromHex(),
            multiChainEncryption = MultiChainEncryption.Substrate(encryption),
            accountIdentifier = AddressInstanceConstructor.constructInstance(runtime.typeRegistry, accountId),
            blockHash = mortality.blockHash,
            era = mortality.era,
            tip = tip ?: DEFAULT_TIP,
            appId = appId,
            metadataHash = signing?.metadataHash
        )
    }

    private class SigningContext(val runtime: RuntimeSnapshot, val runtimeVersion: RuntimeVersion, val metadataHash: ByteArray?)
}

/** A builder for a mortal mutation, the blocks its transaction can be included in and its nonce, when they are known. */
class AuthorizedExtrinsicBuilder(val builder: ExtrinsicBuilder, val validity: ExtrinsicValidity?, val nonce: BigInteger? = null)

/**
 * Every extrinsic the app sends goes through [gate], so whichever operation it is, it is recorded before it is
 * broadcast and refused while an earlier one of the account is unresolved. All of them are mortal and written to the
 * node at most once. There is no other way to submit: a new operation is covered by using this class.
 */
class ExtrinsicService(
    private val rpcCalls: RpcCalls,
    private val keypairProvider: KeypairProvider,
    private val extrinsicBuilderFactory: ExtrinsicBuilderFactory,
    private val gate: ExtrinsicSubmissionGate
) {
    fun createSignature(
        encryption: EncryptionType,
        keypair: Keypair,
        message: String
    ): String {
        val signatureWrapper = Signer.sign(
            MultiChainEncryption.Substrate(encryption),
            message.fromHex(),
            keypair
        )

        val bytes = byteArrayOf(1) + signatureWrapper.signature

        return bytes.toHexString(withPrefix = true)
    }

    /** Submits an operation the user confirmed, signed by the wallet in use that owns [accountId]. */
    suspend fun submitExtrinsic(
        chain: IChain,
        accountId: ByteArray,
        useBatchAll: Boolean = false,
        tip: BigInteger? = null,
        appId: BigInteger? = null,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): Result<String> = runCatching {
        submitOnce(chain, accountId, ::pinnedIntent, useBatchAll, tip, appId, null, formExtrinsic)
    }

    /** [submitExtrinsic], signed only by the wallet [walletId]. */
    suspend fun submitExtrinsicForWallet(
        chain: IChain,
        accountId: ByteArray,
        walletId: Long,
        useBatchAll: Boolean = false,
        tip: BigInteger? = null,
        appId: BigInteger? = null,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): Result<String> = runCatching {
        forWallet(walletId).submitOnce(chain, accountId, ::pinnedIntent, useBatchAll, tip, appId, null, formExtrinsic)
    }

    /** Does not decrypt key material; used only to present local Substrate action availability. */
    suspend fun hasLocalSubstrateKey(chain: IChain, accountId: ByteArray): Boolean =
        (keypairProvider as? GuardedKeypairProvider)?.hasLocalSubstrateKey(chain, accountId) == true

    /** Keep reviewed wallet identity through public metadata, guarded key lookup and submission. */
    suspend fun submitAuthorizedExtrinsicForWallet(
        chain: IChain,
        accountId: ByteArray,
        walletId: Long,
        authorize: (String) -> MutationExecutionGuard,
        useBatchAll: Boolean = false,
        tip: BigInteger? = null,
        appId: BigInteger? = null,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): Result<String> = runCatching {
        forWallet(walletId).submitOnce(chain, accountId, authorize, useBatchAll, tip, appId, null, formExtrinsic)
    }

    /** Wallet-bound submission whose [tracking] keeps a record of the feature's own next to the account's. */
    suspend fun submitTrackedExtrinsicForWallet(
        chain: IChain,
        accountId: ByteArray,
        walletId: Long,
        authorize: (String) -> MutationExecutionGuard,
        tracking: ExtrinsicSubmissionTracking,
        useBatchAll: Boolean = false,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): Result<String> = runCatching {
        forWallet(walletId).submitOnce(chain, accountId, authorize, useBatchAll, null, null, tracking, formExtrinsic)
    }

    /** New feature path: freeze intent, acquire lease, then authorize key read, sign and true send. */
    suspend fun submitAuthorizedExtrinsic(
        chain: IChain,
        accountId: ByteArray,
        authorize: (String) -> MutationExecutionGuard,
        useBatchAll: Boolean = false,
        tip: BigInteger? = null,
        appId: BigInteger? = null,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): Result<String> = runCatching {
        submitOnce(chain, accountId, authorize, useBatchAll, tip, appId, null, formExtrinsic)
    }

    /** See [ExtrinsicSubmissionGate.settled]. */
    suspend fun settled(chain: IChain, accountId: ByteArray, transactionHash: String, executed: Boolean) =
        gate.settled(chain.id, accountId, transactionHash, executed)

    private fun forWallet(walletId: Long): ExtrinsicService {
        val provider = (keypairProvider as? WalletBoundKeypairProvider)
            ?: error("This signing provider does not support wallet-bound mutations")
        return ExtrinsicService(rpcCalls, provider.forWallet(walletId), extrinsicBuilderFactory, gate)
    }

    /** The user's confirmation is the authority, so the lease only pins the intent that is signed. */
    private fun pinnedIntent(intent: String) = object : MutationExecutionGuard {
        override fun <T> runIfAuthorized(intentSha256: String, operation: () -> T): T {
            check(intentSha256 == intent) { "The confirmed transaction changed" }
            return operation()
        }
    }

    /** The one path to the node. The nonce is read inside the gate, once an earlier extrinsic is settled. */
    private suspend fun submitOnce(
        chain: IChain,
        accountId: ByteArray,
        authorize: (String) -> MutationExecutionGuard,
        useBatchAll: Boolean,
        tip: BigInteger?,
        appId: BigInteger?,
        featureTracking: ExtrinsicSubmissionTracking?,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String {
        val account = accountId.copyOf()
        return gate.submit(chain.id, account.copyOf()) { accountTracking ->
            val tracking = if (featureTracking == null) accountTracking else CombinedTracking(accountTracking, featureTracking)
            signAndSend(chain, account, authorize, useBatchAll, tip, appId, tracking, formExtrinsic)
        }
    }

    @OptIn(UngatedSubmission::class)
    private suspend fun signAndSend(
        chain: IChain,
        account: ByteArray,
        authorize: (String) -> MutationExecutionGuard,
        useBatchAll: Boolean,
        tip: BigInteger?,
        appId: BigInteger?,
        tracking: ExtrinsicSubmissionTracking,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String {
        val chainId = chain.id
        val provider = keypairProvider as? GuardedKeypairProvider
            ?: error("This signing provider does not support authorized mutations")
        val authorized = extrinsicBuilderFactory.createForAuthorizedSubmit(chain, account, provider, tip, appId)
        val builder = authorized.builder
        builder.formExtrinsic()
        val prepared = builder.prepareSigning(useBatchAll)
        val intent = mutationIntentSha256(chainId, account, prepared.intentBytes())
        val lease = authorize(intent)
        lease.check(intent)
        val key = provider.getAuthorizedKeypairFor(chain, account, lease, intent)
        lease.check(intent)
        val signed = prepared.sign(key) { encryption, message, signingKey ->
            // Freeze/hash payload and initialize providers before the final sample.
            val primitive = Signer.prepareSigning(encryption, message, signingKey)
            primitive.sign { sign -> lease.runIfAuthorized(intent, sign) }
        }
        try {
            authorized.validity?.let(tracking::validity)
            authorized.nonce?.let(tracking::nonce)
            val retainedGuard = tracking.guard(signed, intent, lease)
            val expectedHash = signed.fromHex().blake2b256().toHexString(withPrefix = true)
            val response = rpcCalls.submitAuthorizedExtrinsic(chainId, signed, retainedGuard, intent)
            require(response == expectedHash) { "Node acknowledgement does not match the retained transaction" }
            tracking.acknowledged(expectedHash)
            return expectedHash
        } finally {
            tracking.finished()
        }
    }

    /**
     * The account's record and the feature's own, for the same signed extrinsic. The account's is written first and
     * wraps the lease, so the bytes go out only when both are kept; both always learn that the attempt finished.
     */
    private class CombinedTracking(
        private val account: ExtrinsicSubmissionTracking,
        private val feature: ExtrinsicSubmissionTracking
    ) : ExtrinsicSubmissionTracking {
        override fun validity(window: ExtrinsicValidity) {
            account.validity(window)
            feature.validity(window)
        }

        override fun nonce(value: BigInteger) {
            account.nonce(value)
            feature.nonce(value)
        }

        override fun guard(signedExtrinsic: String, intent: String, authority: MutationExecutionGuard): MutationExecutionGuard =
            feature.guard(signedExtrinsic, intent, account.guard(signedExtrinsic, intent, authority))

        override fun acknowledged(transactionHash: String) {
            account.acknowledged(transactionHash)
            feature.acknowledged(transactionHash)
        }

        override fun finished() {
            try {
                account.finished()
            } finally {
                feature.finished()
            }
        }
    }

    /** Public-only fee preparation uses the same reviewed wallet namespace as submission. */
    suspend fun estimateFeeForWallet(
        chain: IChain,
        accountId: ByteArray,
        walletId: Long,
        useBatchAll: Boolean = false,
        tip: BigInteger? = null,
        appId: BigInteger? = null,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): BigInteger {
        return forWallet(walletId).estimateFee(chain, accountId, useBatchAll, tip, appId, formExtrinsic)
    }

    suspend fun estimateFee(
        chain: IChain,
        useBatchAll: Boolean = false,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): BigInteger {
        val extrinsic = buildFeeExtrinsic(chain, useBatchAll, formExtrinsic)
        return rpcCalls.estimateExtrinsicFee(chain.id, extrinsic)
    }

    suspend fun estimateFee(
        chain: IChain,
        accountId: ByteArray,
        useBatchAll: Boolean = false,
        tip: BigInteger? = null,
        appId: BigInteger? = null,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): BigInteger {
        val extrinsic = buildFeeExtrinsic(chain, accountId, useBatchAll, tip, appId, formExtrinsic)
        return rpcCalls.estimateExtrinsicFee(chain.id, extrinsic)
    }

    private suspend fun buildFeeExtrinsic(
        chain: IChain,
        useBatchAll: Boolean,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String {
        val builder = extrinsicBuilderFactory.createForFee(chain)
        builder.formExtrinsic()

        return builder.buildFeePlaceholder(useBatchAll)
    }

    private suspend fun buildFeeExtrinsic(
        chain: IChain,
        accountId: ByteArray,
        useBatchAll: Boolean,
        tip: BigInteger?,
        appId: BigInteger?,
        formExtrinsic: suspend ExtrinsicBuilder.() -> Unit
    ): String {
        val builder = extrinsicBuilderFactory.createForFee(
            chain = chain,
            accountId = accountId,
            keypairProvider = keypairProvider,
            tip = tip,
            appId = appId
        )
        builder.formExtrinsic()

        return builder.buildFeePlaceholder(useBatchAll)
    }

    /** Fee RPCs need the signed envelope's shape, not an authorized signature or private key. */
    private fun ExtrinsicBuilder.buildFeePlaceholder(useBatchAll: Boolean): String =
        prepareSigning(useBatchAll).sign(DEFAULT_FEE_KEYPAIR) { encryption, _, _ ->
            val type = when (encryption) {
                is MultiChainEncryption.Substrate -> encryption.encryptionType
                MultiChainEncryption.Ethereum -> EncryptionType.ECDSA
            }
            when (type) {
                EncryptionType.ED25519 -> SignatureWrapper.Ed25519(ByteArray(64))
                EncryptionType.SR25519 -> SignatureWrapper.Sr25519(ByteArray(64))
                EncryptionType.ECDSA -> SignatureWrapper.Ecdsa(ByteArray(1), ByteArray(32), ByteArray(32))
            }
        }
}

/** Length-framed context binds the frozen SCALE bytes to the exact network and sender. */
internal fun mutationIntentSha256(chainId: String, accountId: ByteArray, prepared: ByteArray): String {
    val bytes = ByteArrayOutputStream().also { buffer ->
        DataOutputStream(buffer).use { output ->
            output.writeUTF("FearlessWallet-MutationIntent-v1")
            output.writeUTF(chainId)
            output.writeInt(accountId.size)
            output.write(accountId)
            output.writeInt(prepared.size)
            output.write(prepared)
        }
    }.toByteArray()
    return MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(withPrefix = false)
}
