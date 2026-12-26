package jp.co.soramitsu.common.data.network.send

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinCoin

/**
 * A Bitcoin payment that no service has any more, and which the user was told nobody can verify. It holds nothing, and
 * its signed bytes are gone, so the app never offers it again. Someone else may still have them, so every later payment
 * of the account spends one of its [coins] until a block has it, or has another transaction that spent one of them.
 */
data class DroppedBitcoinSend(val transactionId: String, val coins: Set<BitcoinCoin>)
