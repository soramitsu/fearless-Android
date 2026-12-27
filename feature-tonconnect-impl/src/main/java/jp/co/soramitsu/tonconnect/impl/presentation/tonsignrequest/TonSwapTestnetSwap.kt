package jp.co.soramitsu.tonconnect.impl.presentation.tonsignrequest

import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonTestnetChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.ton.isBounceable
import jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest
import jp.co.soramitsu.tonconnect.impl.domain.TonConnectSendTransactionPolicy
import jp.co.soramitsu.tonconnect.impl.presentation.tonsignrequest.TonSignRequestSummaries.Companion.key
import org.ton.block.AddrStd
import org.ton.cell.CellSlice
import org.ton.cell.CellType
import java.math.BigInteger

/** The direct SWP3 profile of TONSWAP testnet-taira-20261211-0a3606f3a124. */
internal data class TonSwapTestnetSwap(
    val input: TonJetton,
    val output: TonJetton,
    val amount: BigInteger,
    val minimum: BigInteger,
    val deadline: BigInteger,
    val wallet: AddrStd,
    val pool: AddrStd,
    val owner: AddrStd,
    val forwarded: BigInteger,
    val attached: BigInteger,
    val queryId: BigInteger
) {
    companion object {
        private const val TRANSFER = 0x0f8a7ea5L
        private const val SWAP = 0x53575033L
        private val pairs = mapOf(
            "0:a6f1c2111a9f76bb037ad07714f19e765ad153226c93c6bd4f08bb8e141abd36" to TonSwapTestnetJettons.usdt,
            "0:6da8ff7bd4dcc6f29a95343edf7ba65b84b1035daf5451dccdb9c2cf3d5e71d6" to TonSwapTestnetJettons.usdc
        )

        fun isPool(address: AddrStd): Boolean = address.key() in pairs

        // Accept exactly one transfer and one ordinary, referenced swap cell.
        // A more general contract call stays subject to the raw-data warning.
        fun decode(request: TonConnectSignRequest, owner: AddrStd, nowSeconds: Long): TonSwapTestnetSwap? {
            val message = request.messages.singleOrNull() ?: return null
            if (request.networkValue != tonTestnetChainId || request.fromValue.isNullOrBlank() ||
                message.stateInitValue != null || !message.addressValue.isBounceable()
            ) return null

            return runCatching {
                val expiry = TonConnectSendTransactionPolicy.validUntilToSign(request, owner, nowSeconds, 1, testnet = true)
                require(expiry == request.validUntil)
                val body = message.payload
                require(body.type == CellType.ORDINARY && body.refs.size == 1)
                val transfer = body.beginParse()
                require(transfer.loadUInt(32).toLong() == TRANSFER)
                val queryId = transfer.loadUInt(64)
                val amount = transfer.positiveCoins()
                val pool = transfer.basechainAddress()
                val stablecoin = requireNotNull(pairs[pool.key()])
                require(transfer.basechainAddress() == owner && !transfer.loadBit()) // excesses, no custom payload
                val forwarded = transfer.positiveCoins()
                require(forwarded < message.amount.toBigInteger())
                require(transfer.loadBit() && transfer.remainingBits == 0)

                // contracts/shared/dex/swap_payload.tolk. Recipient, refund and excesses
                // all belong to the selected wallet. No callbacks or follow-on routes.
                val payload = transfer.loadRef()
                require(payload.type == CellType.ORDINARY && payload.refs.isEmpty())
                val swap = payload.beginParse()
                require(swap.loadUInt(32).toLong() == SWAP)
                val minimum = swap.positiveCoins()
                val deadline = swap.loadUInt(32)
                require(deadline.toLong() == expiry)
                require(swap.basechainAddress() == owner && swap.basechainAddress() == owner)
                require(!swap.loadBit()) // notifyOrigin
                require(swap.loadUInt(4).signum() == 0 && swap.loadUInt(4).signum() == 0) // fwdGram, refundFwdGram
                require(!swap.loadBit() && swap.remainingBits == 0) // no fwdPayload

                val input = requireNotNull(TonSwapTestnetJettons.walletsOf(owner)[message.address.key()])
                val output = when (input) {
                    TonSwapTestnetJettons.t3 -> stablecoin
                    stablecoin -> TonSwapTestnetJettons.t3
                    else -> return null
                }
                // spotSwapSubmission.encodeSwapExecutionQueryId: market, reserved bits zero,
                // pay and receive codes. Cross-check this tag only after identifying both assets.
                val header = 0xd2000000L or (tokenCode(input) shl 6) or tokenCode(output)
                require(queryId.shiftRight(32).toLong() == header)
                TonSwapTestnetSwap(
                    input, output, amount, minimum, deadline, message.address, pool, owner,
                    forwarded, message.amount.toBigInteger(), queryId
                )
            }.getOrNull()
        }

        private fun tokenCode(token: TonJetton): Long = when (token) {
            TonSwapTestnetJettons.t3 -> 2L
            TonSwapTestnetJettons.usdt -> 3L
            TonSwapTestnetJettons.usdc -> 4L
            else -> error("Unsupported TONSWAP asset")
        }

        // addr_std$10, no anycast, workchain 0. Other encodings are not equivalent here.
        private fun CellSlice.basechainAddress(): AddrStd {
            require(loadUInt(3).toInt() == 4 && loadUInt(8).signum() == 0)
            return AddrStd(0, loadBits(256))
        }

        // A canonical, nonzero VarUInteger 16 has 1–15 bytes and no leading zero.
        private fun CellSlice.positiveCoins(): BigInteger {
            val bytes = loadUInt(4).toInt()
            require(bytes > 0)
            return loadUInt(bytes * 8).also { require(it.bitLength() > (bytes - 1) * 8) }
        }
    }
}
