package jp.co.soramitsu.common.data.network.solana

/** RPC account owner and a bounded base64 data slice for send preflight. */
data class SolanaRpcAccountInfo(
    val ownerProgram: String,
    val lamports: Long,
    val executable: Boolean,
    val dataBase64: String
) {
    internal companion object {
        // One byte beyond the largest accepted layout, so an extension can never be silently truncated.
        const val PROBE_SIZE = 171
    }
}
