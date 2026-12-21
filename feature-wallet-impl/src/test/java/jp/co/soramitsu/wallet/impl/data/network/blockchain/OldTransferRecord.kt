package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.security.MessageDigest
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256

/**
 * An unsettled transfer exactly as the app up to a770b6a00 wrote it: under the SHA-256 of the wallet, the network and
 * the account, as version 2, or 1 for a cross-chain transfer kept before nonces were ([nonce] is null). Spelled out
 * here, not encoded by the current code, because installed apps hold these bytes.
 */
internal class OldTransferRecord(
    walletId: Long,
    chainId: String,
    accountId: String,
    nonce: Int?,
    birthBlock: Int,
    acknowledged: Boolean = false,
    destinationChainId: String = chainId,
    signed: String = "0x04${"%02x".format(walletId)}0707"
) {
    val hash = signed.fromHex().blake2b256().toHexString(withPrefix = true)

    val key = "wallet.crosschain.pending.v1." + MessageDigest.getInstance("SHA-256")
        .digest("$walletId\n$chainId\n$accountId".toByteArray()).toHexString(withPrefix = false)

    val encoded = listOfNotNull(
        if (nonce == null) "1" else "2",
        "$walletId",
        chainId,
        accountId,
        destinationChainId.hex(),
        "asset-1".hex(),
        "DOT".hex(),
        "10",
        "recipient".hex(),
        "20000000000",
        signed,
        "aa".repeat(32),
        hash,
        "00000000-0000-0000-0000-00000000000$walletId",
        "$acknowledged",
        "$birthBlock",
        "0x" + "bb".repeat(32),
        "$birthBlock",
        "64",
        nonce?.toString()
    ).joinToString("\n")

    private fun String.hex() = toByteArray().toHexString(withPrefix = false)
}
