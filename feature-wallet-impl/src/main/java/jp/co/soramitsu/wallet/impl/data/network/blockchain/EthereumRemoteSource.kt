package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigInteger
import jp.co.soramitsu.common.submission.PriorSendCancelled
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendUnverified
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.common.utils.failure
import jp.co.soramitsu.common.utils.requireValue
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.core.utils.utilityAsset
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.chain.model.ChainId
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.fearless_utils.extensions.requireHexPrefix
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.runtime.AccountId
import jp.co.soramitsu.wallet.impl.data.network.model.response.NewHeadsNotificationExtended
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.web3j.abi.DefaultFunctionReturnDecoder
import org.web3j.abi.FunctionEncoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.generated.Int256
import org.web3j.abi.datatypes.generated.Uint80
import org.web3j.crypto.Credentials
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.Keys
import org.web3j.crypto.RawTransaction
import org.web3j.crypto.TransactionEncoder
import org.web3j.crypto.transaction.type.Transaction1559
import org.web3j.protocol.Web3j
import org.web3j.protocol.Web3jService
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.Ethereum
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.EthSubscribe
import org.web3j.protocol.http.HttpService
import org.web3j.protocol.websocket.WebSocketService
import org.web3j.utils.Numeric

private const val CONNECTION_WAIT_MILLIS = 15_000L

/** The pool publishes a connection before its node is ready. Bound both waits, never a broadcast. */
suspend fun EthereumConnectionPool.awaitTransactionNode(chainId: ChainId): Pair<Web3j, Web3jService>? =
    withTimeoutOrNull(CONNECTION_WAIT_MILLIS) {
        val connection = await(chainId)
        val client = connection.awaitWeb3j()
        val service = connection.service ?: return@withTimeoutOrNull null
        client to service
    }

class EthereumRemoteSource(
    private val ethereumConnectionPool: EthereumConnectionPool,
    private val sendJournal: EvmSendJournal? = null
) {
    suspend fun getTotalBalance(
        chainAsset: Asset,
        chain: Chain,
        accountId: AccountId
    ): Result<BigInteger> {
        val connection = ethereumConnectionPool.await(chain.id)

        return kotlin.runCatching {
            connection.web3j!!.fetchEthBalance(
                chainAsset,
                accountId.toHexString(true)
            )
        }
    }

    /**
     * Signs and sends [transfer]. [privateKey] stays owned by the caller, which wipes it afterwards:
     * it is never turned into a string, and Web3j's own copy of it, which cannot be wiped, exists
     * only while the sender is checked and while the transaction is signed.
     */
    suspend fun performTransfer(
        chain: Chain,
        transfer: Transfer,
        privateKey: ByteArray
    ): Result<String> =
        withContext(Dispatchers.IO) {
            val journal = requireNotNull(sendJournal)
            if (chain.id != transfer.chainAsset.chainId) return@withContext Result.failure("Payment network changed")
            // One unresolved send per sender and network: only the same payment, with its nonce, may follow it.
            val gate = journal.admit(chain.id, transfer.sender, journal.intentOf(transfer))
            val replacementNonce = when (gate.action) {
                SendGateDecision.Action.ALREADY_SENT -> return@withContext Result.failure(PriorSendWentThrough(requireNotNull(gate.hash)))
                SendGateDecision.Action.OUTCOME_UNKNOWN -> return@withContext Result.failure(PriorSendUnverified(requireNotNull(gate.hash)))
                // The user's cancel was included instead of the earlier payment: reported once, this one is not sent.
                SendGateDecision.Action.CANCELLED -> return@withContext Result.failure(PriorSendCancelled())
                // The same payment keeps its own uncertain display; any other one is refused with a fixed message.
                SendGateDecision.Action.REFUSE ->
                    return@withContext Result.failure(journal.pending(transfer)?.let(::EvmBroadcastUnknown) ?: PriorSendUnresolved())
                SendGateDecision.Action.RESEND_SAME -> requireNotNull(gate.nonce)
                SendGateDecision.Action.SEND -> null
            }
            // A status record without a gate record is from before the gate: it still blocks the same payment.
            if (replacementNonce == null) journal.pending(transfer)?.let { return@withContext Result.failure(EvmBroadcastUnknown(it)) }
            val connection = ethereumConnectionPool.await(chain.id)
                ?: return@withContext Result.failure("There is no connection created for chain ${chain.name}, ${chain.id}")

            val web3 = connection.web3j ?: return@withContext Result.failure("There is no connection established for chain ${chain.name}, ${chain.id}")
            if (!Numeric.prependHexPrefix(Keys.getAddress(ECKeyPair.create(privateKey))).equals(transfer.sender, true)) {
                return@withContext Result.failure("Payment sender changed")
            }

            val builder = EthereumTransactionBuilder(connection)
            val rawTransaction =
                builder.build(transfer, replacementNonce).onFailure { return@withContext Result.failure(it) }
                    .requireValue()

            // A token can use a different precision from the network currency used to pay for gas.
            val precision = chain.utilityAsset?.precision ?: return@withContext Result.failure(EvmFeeChanged())
            val reviewed = transfer.estimateFee?.movePointRight(precision)
            val price = (rawTransaction.transaction as? Transaction1559)?.maxFeePerGas ?: rawTransaction.gasPrice
            if (reviewed == null || price.signum() < 0 || rawTransaction.gasLimit.signum() <= 0 ||
                (rawTransaction.gasLimit * price).toBigDecimal() > reviewed
            ) return@withContext Result.failure(EvmFeeChanged())

            val evmChainId = transfer.chainAsset.chainId.requireHexPrefix().drop(2).toLong()
            val transactionHash = kotlin.runCatching {
                journal.submit(transfer, web3, rawTransaction.nonce) {
                    signEvmTransfer(rawTransaction, evmChainId, Credentials.create(ECKeyPair.create(privateKey))).toHexString(true)
                }
            }
                .getOrElse {
                    if (it is EvmBroadcastUnknown || it is PriorSendUnresolved) return@withContext Result.failure(it)
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    return@withContext Result.failure("Error ethSendRawTransaction for chain ${chain.name}, ${chain.id}, error: ${it.message ?: it}")
                }

            return@withContext Result.success(transactionHash)
        }

    suspend fun fetchEthBalance(
        asset: Asset,
        address: String
    ): BigInteger {
        val connection = ethereumConnectionPool.await(asset.chainId)
        // A connection opened for this read has no client yet. A network no node answers for still fails.
        val web3 = withTimeoutOrNull(CONNECTION_WAIT_MILLIS) { connection.awaitWeb3j() }
            ?: throw RuntimeException("There is no connection created for chain ${asset.chainId}")

        return web3.fetchEthBalance(asset, address)
    }

    suspend fun fetchPriceFeed(
        chainId: ChainId,
        receiverAddress: String
    ): BigInteger? {
        val connection = ethereumConnectionPool.await(chainId)

        val web3 = connection?.web3j
            ?: throw RuntimeException("There is no connection created for chain ${chainId}")

        return web3.fetchPriceFeed(receiverAddress)
    }

    private suspend fun Ethereum.fetchEthBalance(asset: Asset, address: String): BigInteger {
        return if (asset.isUtility) {
            withContext(Dispatchers.IO) {
                ethGetBalance(
                    address,
                    DefaultBlockParameterName.LATEST
                ).send().balance
            }
        } else {
            val erc20GetBalanceFunction = Function(
                "balanceOf",
                listOf(Address(address)),
                emptyList()
            )

            val erc20BalanceWei = withContext(Dispatchers.IO) {
                ethCall(
                    Transaction.createEthCallTransaction(
                        null,
                        asset.id,
                        FunctionEncoder.encode(erc20GetBalanceFunction)
                    ),
                    DefaultBlockParameterName.LATEST
                ).send().value
            }

            Numeric.decodeQuantity(erc20BalanceWei)
        }
    }

    private suspend fun Ethereum.fetchPriceFeed(address: String): BigInteger? {
        val outParameters = listOf(
            Uint80::class.java,
            Int256::class.java,
            Int256::class.java,
            Int256::class.java,
            Uint80::class.java
        ).map {
            TypeReference.create(it)
        }

        val latestRoundDataFunction = Function(
            "latestRoundData",
            emptyList(),
            outParameters
        )

        val latestRoundData = withContext(Dispatchers.IO) {
            kotlin.runCatching {
                ethCall(
                    Transaction.createEthCallTransaction(
                        null,
                        Address(address).value,
                        latestRoundDataFunction.encode()
                    ),
                    DefaultBlockParameterName.LATEST
                ).send().value
            }.getOrNull()
        }

        val decodeResult = DefaultFunctionReturnDecoder.decode(
            latestRoundData,
            latestRoundDataFunction.outputParameters
        )

        return decodeResult[1].value as? BigInteger
    }

    fun listenGas(transfer: Transfer, chain: Chain): Flow<BigInteger> {
        val connection = requireNotNull(ethereumConnectionPool.getOrNull(chain.id))
        val web3j = requireNotNull(connection.web3j)
        val wsService = requireNotNull(connection.service)
        val transactionBuilder = EthereumTransactionBuilder(connection)

        return connection.subscribeBaseFeePerGas()
            .map { baseFeePerGas ->
                // The gas of the transfer as reviewed. While the entered amount is above the balance
                // the node refuses that estimate; show the amount-free one then, as before: the amount
                // check reports the shortfall, and the send is estimated again with its amount. A request
                // that fails is not a refusal: the fee fails and is retried instead of showing less.
                val gasLimit = try {
                    web3j.estimateGasOrRefusal(transactionBuilder.buildFeeEstimationCall(transfer))
                } catch (failure: Exception) {
                    throw GasServiceException("Failed to ethEstimateGas on chain ${chain.name}: ${failure.message}")
                }
                    ?: web3j.estimateGasOrNull(transactionBuilder.buildAmountFreeFeeEstimationCall(transfer))
                    ?: throw GasServiceException("Failed to ethEstimateGas on chain ${chain.name}. Response is null")

                val priorityFee = withContext(Dispatchers.IO) {
                    runCatching {
                        wsService.ethMaxPriorityFeePerGas().send()?.maxPriorityFeePerGas
                    }.getOrNull()
                }

                if (baseFeePerGas != null && priorityFee != null) {
                    // use EIP-1559 transaction
                    gasLimit * (priorityFee + baseFeePerGas)
                } else {
                    // use legacy transaction

                    val gasPrice = runCatching {
                        val response = web3j.ethGasPrice().send()
                        response.gasPrice
                    }.getOrNull()
                        ?: throw GasServiceException("Failed to get ethGasPrice on chain ${chain.name}. Response is null")

                    gasLimit * gasPrice
                }
            }
            .flowOn(Dispatchers.IO)
    }

    /** The gas the node estimates for [call], or null when it refuses or cannot be reached. */
    private fun Ethereum.estimateGasOrNull(call: Transaction?): BigInteger? = runCatching {
        estimateGasOrRefusal(call)
    }.getOrNull()

    /** The gas the node estimates for [call], or null when the node answers with an error. A failed request throws. */
    private fun Ethereum.estimateGasOrRefusal(call: Transaction?): BigInteger? {
        val response = ethEstimateGas(requireNotNull(call) { "There is no fee estimation call for this transfer" }).send()
        return if (response.hasError()) null else response.amountUsed
    }

    /** Signs [raw] as [signRawTransaction] does and broadcasts it. The caller owns [privateKey] and wipes it. */
    suspend fun sendRawTransaction(
        chainId: ChainId,
        raw: RawTransaction,
        privateKey: ByteArray
    ): Result<String> = withContext(Dispatchers.IO) {
        val (web3, _) = ethereumConnectionPool.awaitTransactionNode(chainId)
            ?: return@withContext Result.failure("There is no connection established for chain with id = $chainId")

        val transactionHash = kotlin.runCatching {
            val signedTransaction = signRawTransaction(chainId, raw, privateKey).getOrThrow()
            web3.broadcastEvmTransaction(chainId, signedTransaction)
        }
            .getOrElse {
                if (it is EvmBroadcastUnknown) return@withContext Result.failure(it)
                if (it is kotlinx.coroutines.CancellationException) throw it
                return@withContext Result.failure("Error ethSendRawTransaction for chain with id = $chainId, error: ${it.message ?: it}")
            }

        return@withContext Result.success(transactionHash)
    }

    /**
     * Signs [raw] with [privateKey]. The caller owns the key and wipes it after this returns. The
     * key is never turned into a string, and Web3j's own copy of it, which cannot be wiped, exists
     * only while the sender address is derived and while the transaction is signed, not during
     * the network reads that complete the transaction.
     */
    suspend fun signRawTransaction(
        chainId: ChainId,
        raw: RawTransaction,
        privateKey: ByteArray
    ): Result<String> = withContext(Dispatchers.IO) {
        val sender = Numeric.prependHexPrefix(Keys.getAddress(ECKeyPair.create(privateKey)))
        prepareRawTransaction(chainId, raw, sender).mapCatching { prepared ->
            signEvmTransfer(prepared, chainId.toLong(), Credentials.create(ECKeyPair.create(privateKey))).toHexString(true)
        }
    }

    /** Fills missing transaction fields using only the public sender. A complete envelope needs no RPCs. */
    suspend fun prepareRawTransaction(
        chainId: ChainId,
        raw: RawTransaction,
        senderAddress: String,
        resolveNonce: Boolean = true
    ): Result<RawTransaction> = withContext(Dispatchers.IO) {
        val typed = raw.transaction as? Transaction1559
        if (typed != null && typed.chainId != chainId.toLong()) {
            return@withContext Result.failure("The transaction is for another chain")
        }
        val hasPrice = if (typed == null) raw.gasPrice != null else typed.maxFeePerGas != null && typed.maxPriorityFeePerGas != null
        if ((!resolveNonce || raw.nonce != null) && raw.gasLimit != null && hasPrice) return@withContext Result.success(raw)

        val (web3, service) = ethereumConnectionPool.awaitTransactionNode(chainId)
            ?: return@withContext Result.failure("There is no connection established for chain with id = $chainId")
        // A fee preview must not reserve the same pending nonce for several parallel requests.
        val nonce = if (!resolveNonce || raw.nonce != null) raw.nonce else kotlin.runCatching {
            web3.ethGetTransactionCount(senderAddress, DefaultBlockParameterName.PENDING)
                .send().transactionCount
        }
            .getOrElse { return@withContext Result.failure("Error ethGetTransactionCount for chain with id = $chainId, error: $it") }

        val gasLimit = raw.gasLimit ?: kotlin.runCatching {
            val txForGasLimitEstimate = Transaction.createFunctionCallTransaction(
                senderAddress,
                nonce,
                null,
                null,
                raw.to,
                raw.value,
                raw.data
            )

            web3.ethEstimateGas(txForGasLimitEstimate).send()
                .resultOrThrow()
                .let { Numeric.decodeQuantity(it) }
        }
            .getOrElse { return@withContext Result.failure("Error ethEstimateGas for chain with id = $chainId, error: $it") }

        runCatching { raw.withNetworkFields(web3, service, nonce, gasLimit) }
    }

    /** Resolve only omitted fields. A type 2 request cannot be converted to legacy or exceed its fee cap. */
    private fun RawTransaction.withNetworkFields(
        web3: Ethereum,
        service: Web3jService,
        nonce: BigInteger?,
        gasLimit: BigInteger
    ): RawTransaction {
        val base by lazy {
            runCatching {
                val block = web3.ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false).send().resultOrThrow()
                Numeric.decodeQuantity(block.baseFeePerGas)
            }.getOrNull()
        }
        val priority by lazy {
            runCatching { Numeric.decodeQuantity(service.ethMaxPriorityFeePerGas().send().resultOrThrow()) }.getOrNull()
        }
        val suggestedPrice by lazy { Numeric.decodeQuantity(web3.ethGasPrice().send().resultOrThrow()) }

        val dynamic = transaction as? Transaction1559
        if (dynamic == null) {
            // Some nodes expose only eth_gasPrice. Never replace a gas price the dApp supplied.
            val price = gasPrice ?: base?.let { fee -> priority?.plus(fee) } ?: suggestedPrice
            return RawTransaction.createTransaction(nonce, price, gasLimit, to, value ?: BigInteger.ZERO, data.orEmpty())
        }

        val tip = dynamic.maxPriorityFeePerGas ?: run {
            val suggested = priority ?: (suggestedPrice - requireNotNull(base)).max(BigInteger.ZERO)
            dynamic.maxFeePerGas?.min(suggested) ?: suggested
        }
        val cap = dynamic.maxFeePerGas ?: (requireNotNull(base) { "Missing EIP-1559 base fee" } + tip)
        require(tip <= cap) { "The priority fee exceeds the maximum fee" }
        return RawTransaction.createTransaction(dynamic.chainId, nonce, gasLimit, to, value ?: BigInteger.ZERO, data.orEmpty(), tip, cap)
    }
}

/**
 * Signs a wallet transfer so that it is valid only on [chainId]. EIP-1559 transactions carry the
 * id in their payload; legacy ones, built when a node does not report EIP-1559 fees, get EIP-155
 * replay protection instead of a chain-less signature another EVM network would also accept.
 */
internal fun signEvmTransfer(rawTransaction: RawTransaction, chainId: Long, credentials: Credentials): ByteArray =
    TransactionEncoder.signMessage(rawTransaction, chainId, credentials)

class GasServiceException(message: String) : RuntimeException(message)

fun <T> Response<T>.resultOrThrow(): T {
    if (hasError()) {
        throw EthereumRequestError(error.message)
    } else {
        return result
    }
}

class EthereumRequestError(message: String) : Exception(message)

fun Web3jService.ethMaxPriorityFeePerGas(): Request<Any, MaxPriorityFeePerGas> {
    return Request<Any, MaxPriorityFeePerGas>(
        "eth_maxPriorityFeePerGas",
        emptyList(),
        this,
        MaxPriorityFeePerGas::class.java
    )
}

class MaxPriorityFeePerGas : Response<String?>() {
    val maxPriorityFeePerGas: BigInteger
        get() = Numeric.decodeQuantity(result)
}

fun EthereumChainConnection.subscribeBaseFeePerGas(): Flow<BigInteger?> {
    val wsService = requireNotNull(service)
    val web3j = requireNotNull(web3j)

    return when (wsService) {
        is WebSocketService -> {
            wsService.subscribeNewHeads().map { it.params.result?.baseFeePerGas }
                .onStart {
                    val baseFeePerGas =
                        web3j.ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false)
                            .send()
                            .block
                            .baseFeePerGas
                    emit(baseFeePerGas)
                }
        }

        is HttpService -> {
            flow {
                while (true) {
                    val block =
                        web3j.ethGetBlockByNumber(DefaultBlockParameterName.PENDING, false)
                            .send()
                            .block
                    val baseFeePerGas = block.baseFeePerGas
                    emit(baseFeePerGas)
                    delay(3000)
                    yield()
                }
            }
        }

        else -> {
            throw IllegalStateException("Can't use this node to listen gas fee")
        }
    }.map { runCatching { Numeric.decodeQuantity(it) }.getOrNull() }
}

fun WebSocketService.subscribeNewHeads(): Flow<NewHeadsNotificationExtended> {
    return subscribe(
        Request(
            "eth_subscribe", listOf("newHeads"),
            this,
            EthSubscribe::class.java
        ),
        "eth_unsubscribe",
        NewHeadsNotificationExtended::class.java
    ).asFlow()
}