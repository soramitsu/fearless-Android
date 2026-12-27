package jp.co.soramitsu.tonconnect.impl.presentation.tonsignrequest

import jp.co.soramitsu.tonconnect.impl.presentation.tonsignrequest.TonSignRequestSummaries.Companion.key
import org.ton.block.AddrStd
import org.ton.block.MsgAddress
import org.ton.block.StateInit
import org.ton.cell.Cell
import org.ton.cell.CellType
import org.ton.cell.LevelMask
import org.ton.cell.buildCell
import org.ton.tlb.storeTlb
import java.math.BigInteger

/**
 * TONSWAP release testnet-taira-20261211-0a3606f3a124 (global ID -3).
 * A jetton transfer targets the sender's token wallet. Derive that exact address
 * from the selected owner and the released master's initial state, even before
 * the account indexer sees its first deposit. This does not establish a balance.
 */
internal object TonSwapTestnetJettons {
    private const val T3 = "0:a367e687b753ff3e1a4f054a938a0763a54c72d7ffab0aced194ca50a90b6665"
    private const val USDT = "0:25cb9e3b149ca03419bcaaf0a8ea08483cb08bc716b4fb0c03b996ee025348ef"
    private const val USDC = "0:3f5f249602b0a8bd05d6b3a670a22d9a8d5ed46f04847b79fec347dc3941896a"
    private const val RECOVERY_PROOF_HASH = "bc9a1c5d649aba6b2bfd3e517e7c6c083a64df5afb6a9ab63b274eed7ccbfb3e"
    private val t3Code = codeReference("0a802744ee6ce5b65470f5072e03015675ac6071b1132403d7ca3cf73f7113c6", 19)
    private val stableCode = codeReference("8f452d7a4dfd74066b682365177259ed05734435be76b5fd4bd5d8af2b7c3d68", 5)

    val t3 = TonJetton("T3", 9)
    val usdt = TonJetton("USDT", 6)
    val usdc = TonJetton("USDC", 6)

    fun walletsOf(owner: AddrStd): Map<String, TonJetton> = mapOf(
        wallet(t3Code, t3Data(owner)) to t3,
        wallet(stableCode, stableData(owner, USDT)) to usdt,
        wallet(stableCode, stableData(owner, USDC)) to usdc
    )

    // A balance row cannot bestow a pinned name on an arbitrary contract.
    fun isReserved(master: String?, symbol: String): Boolean =
        master == T3 || master == USDT || master == USDC || symbol.trim().uppercase() in setOf("T3", "USDT", "USDC")

    // A pruned branch preserves the deployed code's level-zero hash and depth.
    // This lets the SDK evaluate StateInit without bundling executable contract code.
    private fun codeReference(hash: String, depth: Int) = buildCell {
        isExotic = true
        levelMask = LevelMask(1)
        storeUInt(CellType.PRUNED_BRANCH.value, 8)
        storeUInt(1, 8)
        storeUInt(BigInteger(hash, 16), 256)
        storeUInt(depth, 16)
    }

    private fun wallet(code: Cell, data: Cell): String {
        val state = buildCell { storeTlb(StateInit, StateInit(code, data)) }
        return AddrStd(0, state.hash(0)).key()
    }

    // contracts/t3/wallet_types.tolk, t3_wallet_initial_state
    private fun t3Data(owner: AddrStd): Cell {
        val config = buildCell {
            storeTlb(MsgAddress, owner)
            storeTlb(MsgAddress, AddrStd.parse(T3))
            storeUInt(BigInteger(RECOVERY_PROOF_HASH, 16), 256)
        }
        return buildCell {
            storeRef(config)
            storeUInt(0, 4) // zero coins
            storeUInt(0, 65) // next ID
            storeUInt(0, 256) // protected credits
            storeUInt(0, 256) // accepted transfers
        }
    }

    private fun stableData(owner: AddrStd, master: String) = buildCell {
        storeUInt(0, 4) // status
        storeUInt(0, 4) // zero coins
        storeTlb(MsgAddress, owner)
        storeTlb(MsgAddress, AddrStd.parse(master))
    }
}
