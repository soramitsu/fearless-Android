package jp.co.soramitsu.walletconnect.impl.presentation

import co.jp.soramitsu.walletconnect.domain.WalletConnectEvmReview
import co.jp.soramitsu.walletconnect.domain.WalletConnectInteractor
import co.jp.soramitsu.walletconnect.model.WalletConnectProposal
import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import co.jp.soramitsu.walletconnect.model.WalletConnectSession
import co.jp.soramitsu.walletconnect.model.WalletConnectSessionNamespace
import co.jp.soramitsu.walletconnect.model.WalletConnectVerifyContext
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.account.api.domain.model.address
import jp.co.soramitsu.common.data.network.config.ProductFeatureToggleStore
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.common.utils.mapValuesNotNull
import jp.co.soramitsu.core.crypto.mapCryptoTypeToEncryption
import jp.co.soramitsu.core.extrinsic.SigningRuntime
import jp.co.soramitsu.core.extrinsic.keypair_provider.KeypairProvider
import jp.co.soramitsu.core.models.ChainId
import jp.co.soramitsu.core.models.CryptoType
import jp.co.soramitsu.fearless_utils.encrypt.MultiChainEncryption
import jp.co.soramitsu.fearless_utils.encrypt.SignatureWrapper
import jp.co.soramitsu.fearless_utils.encrypt.Signer
import jp.co.soramitsu.fearless_utils.encrypt.keypair.Keypair
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.fearless_utils.wsrpc.request.runtime.chain.RuntimeVersion
import jp.co.soramitsu.runtime.ext.accountIdOf
import jp.co.soramitsu.runtime.multiNetwork.chain.ChainsRepository
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EthereumRemoteSource
import jp.co.soramitsu.wallet.impl.data.network.blockchain.EvmSendJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.Keys
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.Sign
import org.web3j.crypto.StructuredDataEncoder
import org.web3j.crypto.transaction.type.Transaction1559
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.util.concurrent.CancellationException

@Suppress("LargeClass")
class WalletConnectInteractorImpl internal constructor(
    private val chainsRepository: ChainsRepository,
    private val ethereumSource: EthereumRemoteSource,
    private val accountRepository: AccountRepository,
    private val keypairProvider: KeypairProvider,
    runtimeSource: PolkadotRuntimeSource,
    /** The runtime and metadata hash this wallet computed itself, for payloads that commit to a metadata hash. */
    signingRuntimeOf: suspend (Chain, RuntimeVersion) -> SigningRuntime = noSigningRuntime,
    private val transactionSender: EvmTransactionSender,
    private val broadcastJournal: WalletConnectBroadcastJournal,
    private val featureToggles: ProductFeatureToggleStore,
    private val sessionClient: WalletConnectSessionClient,
    private val signedRequests: WalletConnectSignedRequests = WalletConnectSignedRequests.processWide,
    private val scope: CoroutineScope = WalletConnectCalls.scope,
    /** The wallet's per-sender EVM send gate, shared with wallet and NFT sends. */
    private val evmGate: EvmSendJournal? = null
) : WalletConnectInteractor {

    private val polkadotRuntimes = PolkadotSigningRuntimes(runtimeSource, signingRuntimeOf)

    @Suppress("MagicNumber")
    val Chain.caip2id: String
        get() {
            val namespace = if (isEthereumChain) Caip2Namespace.EIP155 else Caip2Namespace.POLKADOT
            val chainId = id.substring(0, Integer.min(id.length, 32))
            return namespace.value + ":" + chainId
        }

    private val WalletConnectRequest.signedMessage: String
        get() = request.message ?: rejectRequest("The request params are malformed")

    private val WalletConnectRequest.eip155ChainId: BigInteger
        get() = chainId?.removePrefix("${Caip2Namespace.EIP155.value}:")?.toBigIntegerOrNull()
            ?: rejectRequest("The request names no eip155 chain")

    override suspend fun getChains(): List<Chain> = chainsRepository.getChains()

    override suspend fun checkChainsSupported(proposal: WalletConnectProposal): Result<Boolean> {
        val chains = getChains()

        val proposalRequiredChains = proposal.requiredNamespaces.flatMap { it.value.chains.orEmpty() }
        val supportedChains = chains.filter {
            it.caip2id in proposalRequiredChains
        }
        val isSupported = supportedChains.size >= proposalRequiredChains.size
        return Result.success(isSupported)
    }

    override suspend fun approveSession(
        proposal: WalletConnectProposal,
        selectedWalletIds: Set<Long>,
        selectedOptionalChainIds: Set<String>,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        val namespaces = try {
            sessionNamespaces(proposal, selectedWalletIds, selectedOptionalChainIds)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onError(error)
            return
        }
        callWalletConnect(onSuccess, onError) { sessionClient.approveSession(proposal, namespaces) }
    }

    // The accounts of the selected wallets on the chains the user approved, with only the methods this
    // wallet can sign: a session never promises a method the wallet would refuse.
    private suspend fun sessionNamespaces(
        proposal: WalletConnectProposal,
        selectedWalletIds: Set<Long>,
        selectedOptionalChainIds: Set<String>
    ): Map<String, WalletConnectSessionNamespace> {
        val chains = getChains()
        val allMetaAccounts = withContext(Dispatchers.IO) { accountRepository.allMetaAccounts() }

        val requiredSessionNamespaces = proposal.requiredNamespaces.mapValues { proposal ->
            val requiredNamespaceChains = chains.filter { chain ->
                chain.caip2id in proposal.value.chains.orEmpty()
            }

            val requiredAccounts = selectedWalletIds.flatMap { walletId ->
                requiredNamespaceChains.mapNotNull { chain ->
                    allMetaAccounts.firstOrNull { it.id == walletId }?.address(chain)?.let { address ->
                        chain.caip2id + ":" + address
                    }
                }
            }

            WalletConnectSessionNamespace(
                chains = proposal.value.chains,
                accounts = requiredAccounts,
                events = proposal.value.events,
                methods = proposal.value.methods
            )
        }

        val optionalSessionNamespaces = if (selectedOptionalChainIds.isEmpty()) {
            mapOf()
        } else {
            proposal.optionalNamespaces.mapValuesNotNull { optional ->
                val optionalNamespaceSelectedChains = chains.filter { chain ->
                    chain.caip2id in optional.value.chains.orEmpty() && chain.caip2id in selectedOptionalChainIds
                }

                if (optionalNamespaceSelectedChains.isEmpty()) return@mapValuesNotNull null

                val optionalAccounts = selectedWalletIds.flatMap { walletId ->
                    optionalNamespaceSelectedChains.mapNotNull { chain ->
                        allMetaAccounts.firstOrNull { it.id == walletId }?.address(chain)?.let { address ->
                            chain.caip2id + ":" + address
                        }
                    }
                }

                val sessionChains = optionalNamespaceSelectedChains.map { it.caip2id }

                WalletConnectSessionNamespace(
                    chains = sessionChains,
                    accounts = optionalAccounts,
                    events = optional.value.events,
                    methods = optional.value.methods
                )
            }
        }

        val merged = requiredSessionNamespaces.mapValues { required ->
            val optional = optionalSessionNamespaces[required.key]

            WalletConnectSessionNamespace(
                chains = (required.value.chains.orEmpty() + optional?.chains.orEmpty()).distinct(),
                accounts = (required.value.accounts + optional?.accounts.orEmpty()).distinct(),
                events = (required.value.events + optional?.events.orEmpty()).distinct(),
                methods = (required.value.methods + optional?.methods.orEmpty()).distinct()
            )
        } + optionalSessionNamespaces.filter { it.key !in requiredSessionNamespaces.keys }
        return merged.mapValues { (namespace, session) ->
            session.copy(methods = session.methods.filter { it in signableMethods(namespace) })
        }
    }

    override fun rejectSession(
        proposal: WalletConnectProposal,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        scope.launch {
            callWalletConnect(onSuccess, onError) {
                sessionClient.rejectSession(proposal, USER_REJECTED_CODE, "User rejected.")
            }
        }
    }

    override fun silentRejectSession(
        proposal: WalletConnectProposal,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        scope.launch {
            callWalletConnect(onSuccess, onError) {
                sessionClient.rejectSession(proposal, UNSUPPORTED_CHAINS_CODE, "Blockchain not supported by wallet")
            }
        }
    }

    override suspend fun prepareEvmTransaction(chain: Chain, request: WalletConnectRequest): WalletConnectEvmReview {
        val method = request.request.method
        requireRequest(
            chain.isEthereumChain &&
                (method == WalletConnectMethod.EthereumSendTransaction.method || method == WalletConnectMethod.EthereumSignTransaction.method)
        ) { "Not an EVM transaction" }
        if (featureToggles.pausesDappSigning(method)) throw DappSigningPausedException()
        requireRequest(!getVerifyContext(request.topic, request.request.id).isFlaggedAsScam) {
            "WalletConnect Verify reports the dApp as a scam"
        }
        val sender = approvedAccountId(chain, request.topic, request)
        signedRequests.reviewedTransaction(request)?.let { return it }

        val transaction = WalletConnectEvmTransaction.parse(request.signedMessage)
        requireRequest(transaction.chainId == null || transaction.chainId == request.eip155ChainId) {
            "The transaction is for another chain"
        }
        val raw = transaction.rawTransaction(request.eip155ChainId)
        if (method == WalletConnectMethod.EthereumSendTransaction.method) {
            broadcastJournal.entry(request, chain.id, sender, raw).retained()?.let {
                return PreparedEvmTransaction(request, raw, estimated = false, recovery = it)
            }
        }
        val prepared = ethereumSource.prepareRawTransaction(
            chain.id, raw, sender.toHexString(withPrefix = true), resolveNonce = false
        ).getOrThrow()
        return PreparedEvmTransaction(request, prepared, transaction.needsFeeEstimate)
    }

    // Every refusal is answered the same way; only a previous submission also releases its relay record.
    @Suppress("InstanceOfCheckForException")
    override suspend fun handleSignAction(
        chain: Chain,
        topic: String,
        recentSession: WalletConnectRequest,
        onSignError: (Exception) -> Unit,
        onRequestSuccess: (operationHash: String?, chainId: ChainId?) -> Unit,
        onRequestError: (Throwable) -> Unit,
        evmReview: WalletConnectEvmReview?
    ) {
        // Every read of the dApp's params happens in here: a malformed request fails, it never throws.
        // A retry after a failed response re-sends what was signed: nothing is signed or broadcast twice.
        val method = recentSession.request.method
        // A veto can arrive while the request waits for the ledger, the relay or a runtime, so it is checked again
        // before the key is read, before a broadcast and before a signature is handed to the dApp.
        val requireSigningAllowed = { if (featureToggles.pausesDappSigning(method)) throw DappSigningPausedException() }
        val reviewed = evmReview as? PreparedEvmTransaction
        val signResult = try {
            // Checked before the ledger: a paused family signs nothing and sends nothing signed earlier.
            requireSigningAllowed()
            requireRequest(recentSession.topic == topic && (reviewed == null || reviewed.request.isSameRequestAs(recentSession))) {
                "The reviewed transaction changed"
            }
            if (method == WalletConnectMethod.EthereumSendTransaction.method && reviewed?.signed != null) {
                // An existing signature bypasses signRequest. A revoked session still cannot receive it.
                approvedAccountId(chain, topic, recentSession)
                requireRequest(!getVerifyContext(topic, recentSession.request.id).isFlaggedAsScam) {
                    "WalletConnect Verify reports the dApp as a scam"
                }
            }
            signedRequests.responseFor(
                request = recentSession,
                review = reviewed,
                sign = { signRequest(chain, topic, recentSession, reviewed, requireSigningAllowed) },
                broadcast = { transaction ->
                    requireSigningAllowed()
                    // Checked again once the node is reached: waiting for a connection can take a while.
                    transactionSender.send(transaction, requireSigningAllowed)
                }
            ).also {
                // The hash of a transaction already sent is still reported; a signature is not handed over.
                if (method != WalletConnectMethod.EthereumSendTransaction.method) requireSigningAllowed()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (rejection: WalletConnectRequestRejectedException) {
            if (!runCatching { broadcastJournal.ownsSubmission(topic, recentSession.request.id) }.getOrDefault(true)) {
                respondRejected(topic, recentSession.request.id, rejection) {
                    if (rejection is PreviousEvmSubmission) runCatching { reviewed?.submission?.delivered(rejection.hash) }
                }
            }
            onSignError(rejection)
            return
        } catch (e: Exception) {
            onSignError(e)
            return
        }

        sessionClient.respondSessionRequest(
            topic = topic,
            response = WalletConnectResponse.Result(id = recentSession.request.id, result = signResult),
            onSuccess = {
                val operationHash = signResult.takeIf {
                    recentSession.request.method == WalletConnectMethod.EthereumSendTransaction.method
                }
                val chainId = chain.id.takeIf {
                    recentSession.request.method == WalletConnectMethod.EthereumSendTransaction.method
                }
                if (operationHash != null) runCatching { reviewed?.submission?.delivered(operationHash) }
                onRequestSuccess(operationHash, chainId)
            },
            onError = onRequestError
        )
    }

    // Signs with the key of exactly the account the request names, once the user approved that
    // account for this session on the request's network. No other wallet's key is ever used.
    private suspend fun signRequest(
        chain: Chain,
        topic: String,
        recentSession: WalletConnectRequest,
        reviewed: PreparedEvmTransaction?,
        requireSigningAllowed: () -> Unit
    ): SignedRequest {
        val method = WalletConnectMethod.values().firstOrNull { it.method == recentSession.request.method }
            ?: rejectRequest("The method is not supported")
        requireRequest(method.isAvailableOn(chain)) { "The method cannot sign on the request network" }
        val verifyContext = walletConnectRuntimeBoundary {
            sessionClient.getVerifyContext(topic, recentSession.request.id)
        }.getOrNull()
        requireRequest(!verifyContext.isFlaggedAsScam) { "WalletConnect Verify reports the dApp as a scam" }
        val account = SigningAccount(
            keypairProvider,
            chain,
            approvedAccountId(chain, topic, recentSession),
            requireSigningAllowed
        )

        if (method != WalletConnectMethod.EthereumSendTransaction) {
            broadcastJournal.requireUnusedId(recentSession)
        }

        return when (method) {
            WalletConnectMethod.EthereumSign,
            WalletConnectMethod.EthereumPersonalSign ->
                SignedRequest.Response(getEthPersonalSignResult(account, recentSession))
            WalletConnectMethod.EthereumSignTransaction,
            WalletConnectMethod.EthereumSendTransaction -> {
                val transaction = reviewed ?: rejectRequest("Review the transaction fee before signing")
                requireRequest(account.isAccount(transaction.request.request.address)) { "The transaction is from another account" }
                val submission = if (method == WalletConnectMethod.EthereumSendTransaction) {
                    broadcastJournal.entry(recentSession, chain.id, account.accountId, transaction.raw)
                } else {
                    null
                }
                transaction.submission = submission
                val ticket = EvmGateTicket(account.accountId.toHexString(withPrefix = true), dappIntent(chain.id, transaction.raw))
                submission?.recoverWithGate(chain.id, ticket, transaction.recovery?.hash)?.let { return SignedRequest.Response(it) }
                check(transaction.recovery == null) { "A status check cannot sign a transaction" }
                transaction.checkFee()
                val replacementNonce = admitDappSend(chain.id, ticket, transaction.raw.nonce)
                transaction.checkFee()
                // The ledger serializes signing and broadcast. Only an omitted nonce can still be
                // missing here, so parallel previews observe pending transactions in signing order.
                val raw = if (replacementNonce != null) {
                    transaction.raw.withNonce(replacementNonce)
                } else if (transaction.raw.nonce != null) {
                    transaction.raw
                } else {
                    ethereumSource.prepareRawTransaction(
                        chain.id, transaction.raw, account.accountId.toHexString(withPrefix = true)
                    ).getOrThrow()
                }
                transaction.checkFee()
                val keypair = account.evmKeypair()
                val signed = try {
                    transaction.checkFee()
                    ethereumSource.signRawTransaction(chain.id, raw, keypair.privateKey).getOrThrow()
                } finally {
                    keypair.privateKey.fill(0)
                }
                if (method == WalletConnectMethod.EthereumSendTransaction) {
                    SignedRequest.Transaction(chain.id, signed, submission, raw.nonce, ticket.takeIf { evmGate != null })
                } else {
                    SignedRequest.Response(signed)
                }
            }
            WalletConnectMethod.EthereumSignTypedData,
            WalletConnectMethod.EthereumSignTypedDataV4 ->
                SignedRequest.Response(getEthSignTypedResult(account, recentSession))
            WalletConnectMethod.PolkadotSignTransaction ->
                SignedRequest.Response(getPolkadotSignTransaction(account, recentSession))
            WalletConnectMethod.PolkadotSignMessage ->
                SignedRequest.Response(getPolkadotSignMessage(account, recentSession))
        }
    }

    // The account's gate holds the transaction of an unverifiable call too: one message ends both, and what the gate can
    // tell counts more.
    private suspend fun WalletConnectBroadcastJournal.Entry.recoverWithGate(
        chainId: ChainId,
        ticket: EvmGateTicket,
        expectedHash: String?
    ): String? = try {
        recover(expectedHash)
    } catch (unverified: EvmSendUnverified) {
        val gateAnswer = try {
            admitDappSend(chainId, ticket, null)
            null
        } catch (refusal: WalletConnectRequestRejectedException) {
            refusal
        }
        val told = gateAnswer.takeIf { it is EvmSendCancelled || it is EvmSendWentThrough && it.hash == unverified.hash }
        throw told ?: unverified
    }

    // One unresolved EVM send per sender and network: the same call is signed again with the recorded nonce, a
    // different one (for example new calldata with a later deadline, or another nonce) is refused, and a send that
    // went through or cannot be verified, or the user's cancel of it, is reported once. Returns the nonce to sign with,
    // or null for a new send.
    private suspend fun admitDappSend(
        chainId: ChainId,
        ticket: EvmGateTicket,
        dappNonce: BigInteger?
    ): BigInteger? {
        val gate = evmGate ?: return null
        val decision = gate.admit(chainId, ticket.sender, ticket.intent)
        val recorded = decision.nonce?.takeIf { decision.action == SendGateDecision.Action.RESEND_SAME }
        val otherNonce = recorded != null && dappNonce != null && dappNonce != recorded
        val refusal = when {
            decision.action == SendGateDecision.Action.REFUSE || otherNonce -> EvmSendRefused()
            decision.action == SendGateDecision.Action.OUTCOME_UNKNOWN -> EvmSendUnverified(requireNotNull(decision.hash))
            decision.action == SendGateDecision.Action.ALREADY_SENT -> EvmSendWentThrough(requireNotNull(decision.hash))
            decision.action == SendGateDecision.Action.CANCELLED -> EvmSendCancelled()
            else -> null
        }
        if (refusal != null) throw refusal
        return recorded
    }

    private fun dappIntent(chainId: ChainId, raw: RawTransaction): String = EvmSendJournal.intentOf(
        DAPP_INTENT, chainId, raw.to.orEmpty().lowercase(), raw.value?.toString().orEmpty(),
        Numeric.cleanHexPrefix(raw.data.orEmpty()).lowercase()
    )

    private fun RawTransaction.withNonce(nonce: BigInteger): RawTransaction {
        val typed = transaction as? Transaction1559
        return if (typed != null) {
            RawTransaction.createTransaction(typed.chainId, nonce, gasLimit, to, value, data, typed.maxPriorityFeePerGas, typed.maxFeePerGas)
        } else {
            RawTransaction.createTransaction(nonce, gasPrice, gasLimit, to, value, data)
        }
    }

    private fun approvedAccountId(
        chain: Chain,
        topic: String,
        recentSession: WalletConnectRequest
    ): ByteArray {
        val requestChainId = recentSession.chainId?.takeIf { it == chain.caip2id }
            ?: rejectRequest("The request is for another network")
        val address = recentSession.request.address ?: rejectRequest("The request names no valid account")
        val accountId = runCatching { chain.accountIdOf(address) }.getOrNull()
            ?: rejectRequest("The request account is malformed")
        val session = getActiveSessionByTopic(topic) ?: rejectRequest("The session is no longer active")
        requireRequest(session.approvesAccount(requestChainId, accountId, chain::accountIdOf)) {
            "The account is not approved for this session"
        }
        return accountId
    }

    private fun respondRejected(
        topic: String,
        requestId: Long,
        rejection: WalletConnectRequestRejectedException,
        onDelivered: () -> Unit
    ) {
        // Best effort: if this fails the request stays pending and the user can still reject it.
        sessionClient.respondSessionRequest(
            topic = topic,
            response = WalletConnectResponse.Error(
                id = requestId,
                code = REQUEST_REJECTED_CODE,
                message = "Request rejected: ${rejection.message.orEmpty()}"
            ),
            onSuccess = onDelivered,
            onError = {}
        )
    }

    private suspend fun getEthSignTypedResult(account: SigningAccount, recentSession: WalletConnectRequest): String {
        val typedData = recentSession.signedMessage
        typedDataChainId(typedData)?.let { domainChainId ->
            requireRequest(domainChainId == recentSession.eip155ChainId) { "The typed data is for another chain" }
        }
        val message = StructuredDataEncoder(typedData).hashStructuredData()

        val privateKey = account.evmKeypair().privateKey
        val signatureData = try {
            Sign.signMessage(message, ECKeyPair.create(privateKey), false)
        } finally {
            privateKey.fill(0)
        }
        val signatureWrapper = SignatureWrapper.Ecdsa(signatureData.v, signatureData.r, signatureData.s)

        return signatureWrapper.signature.toHexString(true)
    }

    private suspend fun getEthPersonalSignResult(account: SigningAccount, recentSession: WalletConnectRequest): String {
        val message = recentSession.signedMessage

        val privateKey = account.evmKeypair().privateKey
        return try {
            Eip191.personalSign(message, privateKey)
        } finally {
            privateKey.fill(0)
        }
    }

    private suspend fun getPolkadotSignTransaction(
        account: SigningAccount,
        recentSession: WalletConnectRequest
    ): String {
        // The payload exactly as the user saw it; every signed byte below is encoded from this object.
        val signPayload = PolkadotSignPayload.parse(recentSession.signedMessage)
        PolkadotTransaction.requireSignableWithoutRuntime(account.chain, signPayload)
        signPayload.address?.let { payloadAddress ->
            requireRequest(account.isAccount(payloadAddress)) { "The transaction is for another account" }
        }
        // Mode::Enabled payloads are read with the runtime of the metadata hashed here, and only when the hashes match.
        val runtime = polkadotRuntimes.runtimeFor(account.chain, signPayload) ?: throw PolkadotRuntimeUnavailableException()
        // Decoded and laid out as the preview showed it; refused before any key is read when it cannot be.
        val payloadBytes = PolkadotTransaction.read(account.chain, signPayload, runtime).signingPayload

        val messageToSign = if (payloadBytes.size > PAYLOAD_HASH_THRESHOLD) {
            payloadBytes.blake2b256()
        } else {
            payloadBytes
        }

        val encryption = MultiChainEncryption.Substrate(mapCryptoTypeToEncryption(account.cryptoType()))
        val signature = Signer.sign(encryption, messageToSign, account.keypair())

        return polkadotSignatureResponse(recentSession.request.id, signature.multiSignature().toHexString(withPrefix = true))
    }

    private suspend fun getPolkadotSignMessage(account: SigningAccount, recentSession: WalletConnectRequest): String {
        val data = recentSession.signedMessage

        val (multiChainEncryption, keypair) = if (account.chain.isEthereumBased) {
            MultiChainEncryption.Ethereum to account.evmKeypair()
        } else {
            MultiChainEncryption.Substrate(mapCryptoTypeToEncryption(account.cryptoType())) to account.keypair()
        }

        // Never sign the dApp's bytes raw: they could be an extrinsic payload or, with the EVM key, a transaction.
        val signature = try {
            signPolkadotMessage(data, multiChainEncryption, keypair)
        } finally {
            // The EVM key was read for this request only.
            if (multiChainEncryption is MultiChainEncryption.Ethereum) keypair.privateKey.fill(0)
        }

        return polkadotSignatureResponse(recentSession.request.id, signature.signature.toHexString(true))
    }

    private fun polkadotSignatureResponse(requestId: Long, signature: String): String = buildJsonObject {
        put("id", requestId)
        put("signature", signature)
    }.toString()

    override fun rejectSessionRequest(
        sessionTopic: String,
        requestId: Long,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        // Back closes the local sheet. Leave an already submitted request available for a status check
        // or the original relay response, including when its durable state cannot currently be read.
        if (runCatching { broadcastJournal.ownsSubmission(sessionTopic, requestId) }.getOrDefault(true)) {
            onSuccess()
            return
        }
        sessionClient.respondSessionRequest(
            topic = sessionTopic,
            response = WalletConnectResponse.Error(id = requestId, code = REQUEST_REJECTED_CODE, message = "User rejected request"),
            onSuccess = onSuccess,
            onError = onError
        )
    }

    override fun getActiveSessionByTopic(topic: String): WalletConnectSession? = walletConnectRuntimeBoundary {
        sessionClient.getActiveSessionByTopic(topic)
    }.getOrNull()

    override fun getPendingListOfSessionRequests(topic: String): List<WalletConnectRequest> =
        walletConnectRuntimeBoundary {
            sessionClient.getPendingListOfSessionRequests(topic)
        }.getOrElse { emptyList() }

    override fun getVerifyContext(topic: String, requestId: Long): WalletConnectVerifyContext? =
        walletConnectRuntimeBoundary {
            sessionClient.getVerifyContext(topic, requestId)
        }.getOrNull()

    override fun disconnectSession(
        topic: String,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        scope.launch {
            callWalletConnect(onSuccess, onError) { sessionClient.disconnect(topic) }
        }
    }

    override fun pair(
        pairingUri: String,
        onSuccess: () -> Unit,
        onError: (Throwable) -> Unit
    ) {
        scope.launch {
            callWalletConnect(onSuccess, onError) { sessionClient.pair(pairingUri) }
        }
    }

    companion object {
        private const val PAYLOAD_HASH_THRESHOLD = 256
        private const val DAPP_INTENT = "dapp"
        private const val REQUEST_REJECTED_CODE = 4001
        private const val USER_REJECTED_CODE = 5000L
        private const val UNSUPPORTED_CHAINS_CODE = 5100L

        /** The methods this wallet signs in a namespace: EVM methods in `eip155`, Polkadot ones in `polkadot`. */
        internal fun signableMethods(namespace: String): Set<String> = WalletConnectMethod.values()
            .filter { method ->
                when (namespace) {
                    Caip2Namespace.EIP155.value -> method.isEvmMethod
                    Caip2Namespace.POLKADOT.value -> !method.isEvmMethod
                    else -> false
                }
            }
            .map { it.method }
            .toSet()
    }
}

/** The account a request signs for, approved by its session. Its key is read only once signing starts. */
private class SigningAccount(
    private val keypairProvider: KeypairProvider,
    val chain: Chain,
    val accountId: ByteArray,
    private val requireSigningAllowed: () -> Unit
) {
    // Checked on both sides of the read: the key is neither read nor used once signing is paused.
    suspend fun keypair(): Keypair {
        requireSigningAllowed()
        return withContext(Dispatchers.IO) {
            keypairProvider.getKeypairFor(chain, accountId)
        }.also { requireSigningAllowed() }
    }

    suspend fun cryptoType(): CryptoType = withContext(Dispatchers.IO) {
        keypairProvider.getCryptoTypeFor(chain, accountId)
    }

    fun isAccount(address: String?): Boolean =
        address != null && runCatching { chain.accountIdOf(address) }.getOrNull()?.contentEquals(accountId) == true

    /**
     * The EVM key, checked to be the key of exactly this account before it signs anything. The
     * caller owns it and wipes its private key once it has signed. The key is never turned into a
     * string; a key for another account is wiped here.
     */
    suspend fun evmKeypair(): Keypair {
        val keypair = keypair()
        val keyAddress = Numeric.prependHexPrefix(Keys.getAddress(ECKeyPair.create(keypair.privateKey)))
        if (!keyAddress.equals(accountId.toHexString(withPrefix = true), ignoreCase = true)) {
            keypair.privateKey.fill(0)
            error("The signing key does not belong to the request account")
        }
        return keypair
    }
}
