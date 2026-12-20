package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigDecimal
import java.math.BigInteger
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.runtime.ext.addressOf
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.domain.model.SubstrateTransferParams
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Defect 1: a transfer whose reply was lost after a reconnect (1013 although the first copy is pooled) showed a generic
 * error; Confirm worked again and the retry took a fresh nonce, so both landed. Written against the API of 05b432b9d;
 * only [retryTestSubstrateSource] differs between the two versions.
 */
class SubstrateRetryDoublePayRegressionTest {
    private val chain = WalletTestModels.chain(id = CHAIN_ID)
    private val node = FakeSubstrateNode()
    private val source = retryTestSubstrateSource(chain, node)

    @Test
    fun shouldNotSubmitTheTransferAgain_whenTheFirstOutcomeIsUnknown(): Unit = runBlocking {
        node.loseNextReply = true
        assertTrue(runCatching { source.performTransfer(SENDER_ID, chain, transfer("2"), null, false) }.isFailure)

        runCatching { source.performTransfer(SENDER_ID, chain, transfer("2"), null, false) }

        assertEquals(1, node.submitted.size)
    }

    @Test
    fun shouldNotSubmitAnEditedAmount_whenTheFirstOutcomeIsUnknown(): Unit = runBlocking {
        node.loseNextReply = true
        assertTrue(runCatching { source.performTransfer(SENDER_ID, chain, transfer("2"), null, false) }.isFailure)

        runCatching { source.performTransfer(SENDER_ID, chain, transfer("3"), null, false) }

        assertEquals(1, node.submitted.size)
    }

    private fun transfer(amount: String) = Transfer(
        sender = chain.addressOf(SENDER_ID),
        recipient = chain.addressOf(RECIPIENT_ID),
        amount = BigDecimal(amount),
        chainAsset = chain.assets.first(),
        additionalParams = SubstrateTransferParams(null, null)
    )

    internal companion object {
        val CHAIN_ID = "6b".repeat(32)
        val SENDER_ID = ByteArray(32) { 3 }
        val RECIPIENT_ID = ByteArray(32) { 4 }
    }
}

/**
 * Pools every extrinsic it is given. [loseNextReply] answers the next one like a node after a reconnect: an error,
 * although the copy is in the pool. Nothing is finalized: the finalized nonce stays at [finalizedNonce].
 */
internal class FakeSubstrateNode {
    val submitted = mutableListOf<String>()
    var loseNextReply = false
    var finalizedHead: BigInteger = BigInteger.valueOf(100)
    var finalizedNonce: BigInteger = BigInteger.valueOf(5)
    private var signedCount = 0

    /** The nonce a new transaction is signed with: pooled copies count. */
    val nextNonce: BigInteger get() = finalizedNonce + submitted.size.toBigInteger()

    fun sign(): String = byteArrayOf(4, (++signedCount).toByte(), 7, 7).toHexString(withPrefix = true)

    fun submit(extrinsic: String): String {
        submitted += extrinsic
        if (loseNextReply) {
            loseNextReply = false
            error("1013: Transaction is temporarily banned")
        }
        return extrinsic.fromHex().blake2b256().toHexString(withPrefix = true)
    }
}
