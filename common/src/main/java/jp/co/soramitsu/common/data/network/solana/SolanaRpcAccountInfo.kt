package jp.co.soramitsu.common.data.network.solana

/** RPC account owner and a bounded base64 data slice for send preflight. */
data class SolanaRpcAccountInfo(
    val ownerProgram: String,
    val lamports: Long,
    val executable: Boolean,
    val dataBase64: String
) {
    internal companion object {
        // Holds a mint with its metadata text. Data that fills the probe counts as cut off and is refused.
        const val PROBE_SIZE = 4_096
        const val MAX_BASE64_LENGTH = (PROBE_SIZE + 2) / 3 * 4
    }
}
