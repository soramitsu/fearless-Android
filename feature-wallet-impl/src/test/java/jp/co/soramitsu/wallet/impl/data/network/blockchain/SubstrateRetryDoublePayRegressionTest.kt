package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.math.BigDecimal
import java.math.BigInteger
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import jp.co.soramitsu.fearless_utils.runtime.definitions.dynamic.DynamicTypeResolver
import jp.co.soramitsu.fearless_utils.runtime.definitions.registry.TypeRegistry
import jp.co.soramitsu.fearless_utils.runtime.metadata.ExtrinsicMetadata
import jp.co.soramitsu.fearless_utils.runtime.metadata.RuntimeMetadata
import jp.co.soramitsu.fearless_utils.runtime.metadata.module.Module
import jp.co.soramitsu.runtime.ext.addressOf
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.domain.model.SubstrateTransferParams
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A transfer whose reply was lost after a reconnect (1013 although the first copy is pooled) showed a generic error;
 * Confirm worked again and the retry took a fresh nonce, so both landed. The record that stops it belonged to one
 * wallet and to transfers only: the account in another wallet, or another operation of it, still went out.
 */
class SubstrateRetryDoublePayRegressionTest {
    private val chain = WalletTestModels.chain(id = CHAIN_ID)
    private val node = ExtrinsicNode(balancesRuntime())
    private val preferences = InMemoryKeyringPreferences()
    private val source = retryTestSubstrateSource(node, preferences)

    @Test
    fun shouldNotSubmitTheTransferAgain_whenTheFirstOutcomeIsUnknown(): Unit = runBlocking {
        node.nextReply = ExtrinsicNode.Reply.LOST
        assertTrue(runCatching { source.send("2") }.isFailure)

        runCatching { source.send("2") }

        assertEquals(1, node.executed.size)
    }

    @Test
    fun shouldNotSubmitAnEditedAmount_whenTheFirstOutcomeIsUnknown(): Unit = runBlocking {
        node.nextReply = ExtrinsicNode.Reply.LOST
        assertTrue(runCatching { source.send("2") }.isFailure)

        runCatching { source.send("3") }

        assertEquals(1, node.executed.size)
    }

    @Test
    fun shouldNotSubmitFromAnotherWalletWithTheSameAccount_whenTheFirstOutcomeIsUnknown(): Unit = runBlocking {
        node.nextReply = ExtrinsicNode.Reply.LOST
        assertTrue(runCatching { source.send("2") }.isFailure)

        val fromOtherWallet = runCatching { retryTestSubstrateSource(node, preferences, walletId = 2L).send("2") }

        assertEquals(1, node.executed.size)
        assertEquals(ExtrinsicNode.UNRESOLVED, fromOtherWallet.exceptionOrNull()?.message)
    }

    @Test
    fun shouldNotSubmitAnotherOperation_whenTheOutcomeOfATransferIsUnknown(): Unit = runBlocking {
        node.nextReply = ExtrinsicNode.Reply.LOST
        assertTrue(runCatching { source.send("2") }.isFailure)

        val claim = retryTestExtrinsicService(node, preferences)
            .submitExtrinsic(chain, SENDER_ID) { call("Vesting", "claim", emptyMap()) }

        assertEquals(listOf(listOf("Balances.transfer")), node.executed.map { it.calls })
        assertEquals(ExtrinsicNode.UNRESOLVED, claim.exceptionOrNull()?.message)
    }

    @Test
    fun shouldNotSubmitATransfer_whenTheOutcomeOfAnotherOperationIsUnknown(): Unit = runBlocking {
        node.nextReply = ExtrinsicNode.Reply.LOST
        retryTestExtrinsicService(node, preferences)
            .submitExtrinsic(chain, SENDER_ID) { call("Staking", "bond_extra", emptyMap()) }

        val transfer = runCatching { source.send("2") }

        assertEquals(listOf(listOf("Staking.bond_extra")), node.executed.map { it.calls })
        assertEquals(ExtrinsicNode.UNRESOLVED, transfer.exceptionOrNull()?.message)
    }

    /** Written by a770b6a00 for the wallet that sent it, under a key that names the wallet. */
    @Test
    fun shouldHoldEveryWalletWithTheAccount_whenTheRecordWasKeptByAnEarlierVersion(): Unit = runBlocking {
        val record = OldTransferRecord(walletId = 1, chainId = CHAIN_ID, accountId = "03".repeat(32), nonce = 5, birthBlock = 1_000)
        preferences.putString(record.key, record.encoded)

        val held = listOf(1L, 2L).map { walletId -> runCatching { retryTestSubstrateSource(node, preferences, walletId).send("2") } }
        assertEquals("transfers sent past the earlier record", 0, node.executed.size)
        assertEquals(List(2) { ExtrinsicNode.UNRESOLVED }, held.map { it.exceptionOrNull()?.message })
        assertEquals(record.encoded, preferences.getString(record.key))

        node.expire()
        retryTestSubstrateSource(node, preferences, walletId = 2L).send("2")
        assertEquals(1, node.executed.size)
        assertEquals(null, preferences.getString(record.key))
    }

    private suspend fun WssSubstrateSource.send(amount: String) = performTransfer(SENDER_ID, chain, transfer(amount), null, false)

    private fun transfer(amount: String) = Transfer(
        sender = chain.addressOf(SENDER_ID),
        recipient = chain.addressOf(RECIPIENT_ID),
        amount = BigDecimal(amount),
        chainAsset = chain.assets.first(),
        additionalParams = SubstrateTransferParams(null, null)
    )

    private companion object {
        val CHAIN_ID = "6b".repeat(32)
        val SENDER_ID = ByteArray(32) { 3 }
        val RECIPIENT_ID = ByteArray(32) { 4 }

        fun balancesRuntime(): RuntimeSnapshot {
            val balances = Module("Balances", null, emptyMap(), emptyMap(), emptyMap(), emptyMap(), BigInteger.valueOf(5))
            return RuntimeSnapshot(
                TypeRegistry(emptyMap(), DynamicTypeResolver()),
                RuntimeMetadata(BigInteger.valueOf(14), mapOf(balances.name to balances), ExtrinsicMetadata(BigInteger.valueOf(4), emptyList()))
            )
        }
    }
}
