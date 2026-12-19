package jp.co.soramitsu.walletconnect.impl.presentation.summary

import co.jp.soramitsu.walletconnect.model.WalletConnectRequest
import jp.co.soramitsu.common.utils.readableUtf8Text
import jp.co.soramitsu.core.extrinsic.SigningRuntime
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import jp.co.soramitsu.fearless_utils.wsrpc.request.runtime.chain.RuntimeVersion
import jp.co.soramitsu.runtime.ext.addressOf
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.walletconnect.impl.presentation.CrossChainCall
import jp.co.soramitsu.walletconnect.impl.presentation.PolkadotCrossChainCalls
import jp.co.soramitsu.walletconnect.impl.presentation.PolkadotRefusal
import jp.co.soramitsu.walletconnect.impl.presentation.PolkadotSignPayload
import jp.co.soramitsu.walletconnect.impl.presentation.PolkadotSigningRuntimes
import jp.co.soramitsu.walletconnect.impl.presentation.PolkadotTransaction
import jp.co.soramitsu.walletconnect.impl.presentation.PolkadotTransactionRefusedException
import jp.co.soramitsu.walletconnect.impl.presentation.UnsupportedEvmFormatException
import jp.co.soramitsu.walletconnect.impl.presentation.WalletConnectEvmTransaction
import jp.co.soramitsu.walletconnect.impl.presentation.WalletConnectMethod
import jp.co.soramitsu.walletconnect.impl.presentation.message
import jp.co.soramitsu.walletconnect.impl.presentation.noSigningRuntime
import jp.co.soramitsu.walletconnect.impl.presentation.polkadotMessageBytes
import java.math.BigInteger
import java.util.concurrent.CancellationException

/** What a WalletConnect request asks the user to sign, decoded from exactly what is signed. */
internal sealed interface WalletConnectRequestSummary {
    /** False when part of the request could not be decoded and its raw data must be checked. */
    val isComplete: Boolean

    /** A message signature (`personal_sign`, `eth_sign`, `polkadot_signMessage`). */
    data class Message(val text: String) : WalletConnectRequestSummary {
        override val isComplete = true
    }

    data class EvmTransaction(
        /** The recipient: a contract for any call with data. */
        val to: String,
        /** The native value sent, in wei. */
        val value: BigInteger,
        /** The token call the data encodes, or null when the data is not one the wallet knows. */
        val call: EvmTokenCall?,
        /** The function selector (all the data when it is shorter), or null when the transaction has no data. */
        val selector: String?,
        val gasPrice: BigInteger? = null,
        val gasLimit: BigInteger? = null,
        val maxFeePerGas: BigInteger? = null,
        val maxPriorityFeePerGas: BigInteger? = null
    ) : WalletConnectRequestSummary {
        override val isComplete: Boolean
            get() = (selector == null || call != null) && gasLimit != null &&
                (gasPrice != null || (maxFeePerGas != null && maxPriorityFeePerGas != null))
    }

    data class TypedData(val typedData: TypedDataSummary) : WalletConnectRequestSummary {
        override val isComplete: Boolean
            get() = typedData.isComplete
    }

    data class PolkadotTransaction(
        /** Null when the chain's runtime could not decode the call. */
        val call: PolkadotCallSummary?,
        /** The tip in planks of the native token. */
        val tip: BigInteger,
        val isImmortal: Boolean,
        /** Why the wallet refuses to sign it, exactly as the signer would; null when it can be signed. */
        val refusal: PolkadotRefusal? = null,
        /** Where the funds of every cross-chain call it dispatches go. */
        val crossChainCalls: List<CrossChainCall> = emptyList()
    ) : WalletConnectRequestSummary {
        override val isComplete: Boolean
            get() = call?.isComplete == true
    }

    /** This dApp transaction cannot be represented by a supported transaction envelope. */
    data object UnsupportedEvmFormat : WalletConnectRequestSummary {
        override val isComplete = false
    }

    /** Nothing could be decoded: only the raw request can be shown. */
    data object Undecoded : WalletConnectRequestSummary {
        override val isComplete = false
    }
}

/**
 * Decodes a request with the same readers the signer uses, so the summary never describes other
 * bytes than the ones signed. [runtimeOf] gives the runtime a Polkadot call is decoded with.
 */
internal class WalletConnectRequestDecoder(
    /** The catalog, to name the networks cross-chain calls send to. */
    private val chainsOf: suspend () -> List<Chain> = { emptyList() },
    /** For payloads that commit to a metadata hash; without one they wait, as for a runtime that is not loaded. */
    signingRuntimeOf: suspend (Chain, RuntimeVersion) -> SigningRuntime = noSigningRuntime,
    runtimeOf: suspend (Chain) -> RuntimeSnapshot?
) {
    private val polkadotRuntimes = PolkadotSigningRuntimes(runtimeOf, signingRuntimeOf)

    suspend fun summary(chain: Chain, request: WalletConnectRequest): WalletConnectRequestSummary {
        val method = WalletConnectMethod.values().firstOrNull { it.method == request.request.method }
        val message = request.request.message
        if (method == null || message == null) return WalletConnectRequestSummary.Undecoded
        return try {
            when (method) {
                WalletConnectMethod.EthereumPersonalSign,
                WalletConnectMethod.EthereumSign -> WalletConnectRequestSummary.Message(message)
                WalletConnectMethod.PolkadotSignMessage -> WalletConnectRequestSummary.Message(polkadotMessageText(message))
                WalletConnectMethod.EthereumSendTransaction,
                WalletConnectMethod.EthereumSignTransaction -> evmTransaction(message)
                WalletConnectMethod.EthereumSignTypedData,
                WalletConnectMethod.EthereumSignTypedDataV4 -> TypedDataSummaries.summary(message)
                    ?.let(WalletConnectRequestSummary::TypedData)
                    ?: WalletConnectRequestSummary.Undecoded
                WalletConnectMethod.PolkadotSignTransaction -> polkadotTransaction(chain, message)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (ignored: UnsupportedEvmFormatException) {
            WalletConnectRequestSummary.UnsupportedEvmFormat
        } catch (ignored: Exception) {
            // The signer refuses what cannot be read; the preview shows it as raw data.
            WalletConnectRequestSummary.Undecoded
        }
    }

    private fun evmTransaction(message: String): WalletConnectRequestSummary {
        val transaction = WalletConnectEvmTransaction.parse(message)
        val data = transaction.data
        return WalletConnectRequestSummary.EvmTransaction(
            to = checksumAddress(transaction.to),
            value = transaction.signedValue,
            call = EvmCalldata.decode(data),
            selector = data.takeIf { it.isNotEmpty() }?.let { EvmCalldata.selector(it) ?: it.toHexString(withPrefix = true) },
            gasPrice = transaction.gasPrice,
            gasLimit = transaction.gasLimit,
            maxFeePerGas = transaction.maxFeePerGas,
            maxPriorityFeePerGas = transaction.maxPriorityFeePerGas
        )
    }

    private suspend fun polkadotTransaction(chain: Chain, message: String): WalletConnectRequestSummary {
        val payload = PolkadotSignPayload.parse(message)
        // The runtime the signer reads it with; a payload whose metadata hash is not this network's is refused here too.
        val runtime = try {
            polkadotRuntimes.runtimeFor(chain, payload)
        } catch (refused: PolkadotTransactionRefusedException) {
            return WalletConnectRequestSummary.PolkadotTransaction(
                call = null,
                tip = payload.tip,
                isImmortal = payload.isImmortal,
                refusal = refused.refusal
            )
        }
        val call = runtime?.let { PolkadotCallDecoder(it) { accountId -> chain.addressOf(accountId) }.decode(payload.method) }
        val decodedCall = runtime?.let { PolkadotTransaction.decodeCall(payload.method, it) }
        val chains = chainsOf()
        // Read as the signer reads them; a call nested too deeply for the check is refused by refusalOf.
        val crossChainCalls = decodedCall?.let { runCatching { PolkadotCrossChainCalls(chain, chains).read(it) }.getOrNull() }
        return WalletConnectRequestSummary.PolkadotTransaction(
            call = call,
            tip = payload.tip,
            isImmortal = payload.isImmortal,
            refusal = refusalOf(chain, payload, runtime),
            crossChainCalls = crossChainCalls.orEmpty()
        )
    }

    // The signer's own checks, so the preview shows a refusal before the user taps Sign.
    // Without the runtime only its network and era can be checked; signing then waits for the runtime.
    private fun refusalOf(
        chain: Chain,
        payload: PolkadotSignPayload,
        runtime: RuntimeSnapshot?
    ): PolkadotRefusal? = try {
        if (runtime == null) {
            PolkadotTransaction.requireSignableWithoutRuntime(chain, payload)
        } else {
            PolkadotTransaction.read(chain, payload, runtime)
        }
        null
    } catch (refused: PolkadotTransactionRefusedException) {
        refused.refusal
    }

    // polkadot.js dApps send text as hex: what the user reads is the text it encodes.
    private fun polkadotMessageText(message: String): String {
        if (!message.startsWith("0x")) return message
        return readableUtf8Text(polkadotMessageBytes(message)) ?: message
    }
}
