package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.common.data.network.send.ReviewedWalletSend
import jp.co.soramitsu.common.data.network.send.PendingWalletSend

/** Public recovery presentation; signed transaction bytes stay inside the durable journal. */
data class NativeSendRecoverySnapshot(
    val walletId: Long,
    val chainId: String,
    val sender: String,
    val selectionEpoch: Long,
    val transactionId: String,
    val state: PendingWalletSend.State,
    /** The payment can no longer land; while it is still pending, whether it already did is not proven. */
    val expired: Boolean = false,
    /**
     * The payment expired with no trace on the network, or for Bitcoin a confirmed transaction spent its coins: its
     * record was removed and nothing was sent.
     */
    val notSent: Boolean = false,
    /**
     * The payment expired with no trace, but too long ago to show that nothing was sent, or no Bitcoin service has it
     * any more: once this is on screen its record goes and it holds nothing.
     */
    val unverified: Boolean = false,
    val reviewed: ReviewedWalletSend? = null,
    val feeUnits: String = "0",
    val accountRentUnits: String = "0",
    val kind: PendingWalletSend.Kind = PendingWalletSend.Kind.Bitcoin,
    val solanaNetwork: jp.co.soramitsu.common.data.network.send.SolanaSendNetworkIdentity? = null,
    val currentSolanaGenesisHash: String? = null
) {
    /** Legacy records remain visible but cannot authorize inferred-network I/O. */
    val networkAvailable: Boolean get() = kind != PendingWalletSend.Kind.Solana ||
        solanaNetwork != null && solanaNetwork.registryGenesisHash == currentSolanaGenesisHash
}
