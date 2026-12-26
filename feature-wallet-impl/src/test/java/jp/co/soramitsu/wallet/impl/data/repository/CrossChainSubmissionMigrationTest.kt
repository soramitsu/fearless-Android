package jp.co.soramitsu.wallet.impl.data.repository

import io.mockk.every
import io.mockk.mockk
import java.math.BigInteger
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.core.models.IChain
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import jp.co.soramitsu.testshared.submission.ExtrinsicNode
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.submission.walletExtrinsicService
import jp.co.soramitsu.wallet.impl.data.network.blockchain.OldTransferRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The records of the app before the account's shared one: found under their old keys, never moved, lost or merged. */
class CrossChainSubmissionMigrationTest {
    private val preferences = InMemoryKeyringPreferences()
    private val node = ExtrinsicNode()
    private val chain = mockk<IChain> { every { id } returns CHAIN }

    @Test
    fun `an earlier transfer holds the account in any wallet and for any operation, and is reported until a screen shows it`() = runBlocking<Unit> {
        val record = store(OldTransferRecord(walletId = 1, CHAIN, ACCOUNT, nonce = 5, birthBlock = 1_000))
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)
        assertEquals(record.encoded, preferences.getString(record.key))

        node.finalizeNonce(ACCOUNT, BigInteger.valueOf(6))
        assertReported(ExtrinsicNode.wentThrough(record.hash))
        assertNull(preferences.getString(record.key))
        submit().getOrThrow()
    }

    @Test
    fun `records of two wallets for one account both hold, and each is reported`() = runBlocking<Unit> {
        val first = store(OldTransferRecord(walletId = 1, CHAIN, ACCOUNT, nonce = 5, birthBlock = 1_000))
        val second = store(OldTransferRecord(walletId = 2, CHAIN, ACCOUNT, nonce = 6, birthBlock = 1_000))
        // One went through, the other still can: nothing goes and neither is dropped.
        node.finalizeNonce(ACCOUNT, BigInteger.valueOf(6))
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)
        assertEquals(listOf(first.encoded, second.encoded), listOf(first, second).map { preferences.getString(it.key) })

        node.finalizeNonce(ACCOUNT, BigInteger.valueOf(7))
        val reported = List(2) {
            val report = submit().exceptionOrNull() as PriorSendWentThrough
            UserScreen.shows(report.message)
            report.transactionHash
        }
        assertEquals(setOf(first.hash, second.hash), reported.toSet())
        submit().getOrThrow()
    }

    @Test
    fun `an earlier record and the account's own hold together`() = runBlocking<Unit> {
        node.nextReply = ExtrinsicNode.Reply.NEVER_ARRIVED
        submit()
        node.expire()
        // The account's own can no longer land; the earlier one can.
        val record = store(OldTransferRecord(walletId = 1, CHAIN, ACCOUNT, nonce = 5, birthBlock = 1_060))
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)
        assertEquals(record.encoded, preferences.getString(record.key))

        node.expire()
        submit().getOrThrow()
        assertEquals(1, node.executed.size)
    }

    @Test
    fun `other accounts and networks are not held`() = runBlocking<Unit> {
        store(OldTransferRecord(walletId = 1, CHAIN, "02".repeat(32), nonce = 5, birthBlock = 1_000))
        store(OldTransferRecord(walletId = 1, "7e".repeat(32), ACCOUNT, nonce = 5, birthBlock = 1_000))

        submit().getOrThrow()
    }

    @Test
    fun `a transfer a node acknowledged was reported and no longer holds`() = runBlocking<Unit> {
        val record = store(OldTransferRecord(walletId = 1, CHAIN, ACCOUNT, nonce = 5, birthBlock = 1_000, acknowledged = true))

        submit().getOrThrow()

        assertNull(preferences.getString(record.key))
    }

    @Test
    fun `a cross-chain transfer settles for the account and stays for its own screen`() = runBlocking<Unit> {
        val record = store(
            OldTransferRecord(1, CHAIN, ACCOUNT, nonce = 5, birthBlock = 1_000, acknowledged = true, destinationChainId = "7e".repeat(32))
        )
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)

        node.finalizeNonce(ACCOUNT, BigInteger.valueOf(6))
        // The node took it, so the user was told then that it was sent: nothing is stopped.
        submit().getOrThrow()

        val kept = CrossChainSubmissionJournal(preferences).read(CrossChainSubmissionJournal.Scope(1, CHAIN, ACCOUNT))
        assertEquals(record.hash, kept?.transactionHash)
        assertEquals(true, kept?.heldByAccount)
        assertEquals(BigInteger.valueOf(5), kept?.nonce)
    }

    @Test
    fun `a cross-chain transfer kept before nonces were settles by the nonce in its bytes, in any wallet`() = runBlocking<Unit> {
        val record = store(crossChain(signed(birthBlock = 1_000)))
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)

        node.finalizeNonce(ACCOUNT, BigInteger.valueOf(6))
        assertReported(ExtrinsicNode.wentThrough(record.hash))
        submit().getOrThrow()
        assertKeptForItsOwnScreen(record)
    }

    @Test
    fun `one kept before nonces were whose nonce is unused holds until its era ends and then stops nothing`() = runBlocking<Unit> {
        val record = store(crossChain(signed(birthBlock = 1_000)))
        node.expire(blocks = 62)
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)

        node.expire(blocks = 1)
        submit().getOrThrow()
        assertKeptForItsOwnScreen(record)
    }

    @Test
    fun `one kept before nonces were that a node acknowledged holds until it is settled and then stops nothing`() = runBlocking<Unit> {
        for (bytes in listOf(signed(birthBlock = 1_000), UNREADABLE_BYTES)) {
            val record = store(crossChain(bytes, acknowledged = true, birthBlock = node.finalizedHead.toInt()))
            assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)

            node.expire()
            submit().getOrThrow()
            assertKeptForItsOwnScreen(record)
        }
    }

    @Test
    fun `bytes that do not show their nonce are reported as unknown when their era ended`() = runBlocking<Unit> {
        // The second is signed for another era than its record says, so its nonce is not trusted either.
        for (bytes in listOf(UNREADABLE_BYTES, signed(birthBlock = 998))) {
            val record = store(crossChain(bytes, birthBlock = node.finalizedHead.toInt()))
            node.expire(blocks = 62)
            assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)

            node.expire(blocks = 1)
            assertReported(ExtrinsicNode.unverified(record.hash))
            submit().getOrThrow()
            assertKeptForItsOwnScreen(record)
        }
    }

    @Test
    fun `one signed without an era settles by its nonce, or is reported as unknown after some hours`() = runBlocking<Unit> {
        val used = store(crossChain(signed(birthBlock = null), mortal = false))
        node.expire(blocks = 4_095)
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)
        node.finalizeNonce(ACCOUNT, BigInteger.valueOf(6))
        assertReported(ExtrinsicNode.wentThrough(used.hash))

        val unused = store(crossChain(signed(birthBlock = null, nonce = 6), mortal = false))
        assertReported(ExtrinsicNode.unverified(unused.hash))
        submit().getOrThrow()
        assertKeptForItsOwnScreen(unused)
    }

    @Test
    fun `one without an era or a readable nonce is looked for by its bytes and reported`() = runBlocking<Unit> {
        val found = store(crossChain(UNREADABLE_BYTES, mortal = false))
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)
        node.finalizedBytes += UNREADABLE_BYTES
        assertReported(ExtrinsicNode.wentThrough(found.hash))
        submit().getOrThrow()

        node.finalizedBytes.clear()
        val missed = store(crossChain(UNREADABLE_BYTES, mortal = false))
        node.expire(blocks = 4_096)
        assertReported(ExtrinsicNode.unverified(missed.hash))
        submit().getOrThrow()
        assertKeptForItsOwnScreen(missed)
    }

    @Test
    fun `an earlier record of the account that cannot be read holds it`() = runBlocking<Unit> {
        val record = OldTransferRecord(walletId = 1, CHAIN, ACCOUNT, nonce = 5, birthBlock = 1_000)
        for (damaged in listOf(record.encoded.dropLast(2), record.encoded.replace("aa".repeat(32), "zz"), "9" + record.encoded.drop(1))) {
            preferences.putString(record.key, damaged)
            assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)
        }
        // Under the key of another wallet it is not that wallet's record.
        preferences.putString(record.key, OldTransferRecord(walletId = 2, CHAIN, ACCOUNT, nonce = 5, birthBlock = 1_000).encoded)
        assertTrue(submit().exceptionOrNull() is PriorSendUnresolved)
        assertEquals(0, node.executed.size)
    }

    /** Version 1, as the app wrote it for wallet 1. The operations of these tests are another wallet's, or any. */
    private fun crossChain(signed: String, acknowledged: Boolean = false, birthBlock: Int = 1_000, mortal: Boolean = true) =
        OldTransferRecord(1, CHAIN, ACCOUNT, nonce = null, birthBlock, acknowledged, "7e".repeat(32), signed, mortal)

    private fun signed(birthBlock: Int?, nonce: Int = 5) = OldTransferRecord.signedBytes(ACCOUNT, nonce, birthBlock)

    /** The next operation is stopped with [report] until a screen showed it, also after the app started again. */
    private suspend fun assertReported(report: String) {
        repeat(2) {
            assertEquals(report, submit().exceptionOrNull()?.message)
            UserScreen.restarts()
        }
        UserScreen.shows(submit().exceptionOrNull()?.message)
    }

    private fun assertKeptForItsOwnScreen(record: OldTransferRecord) {
        val kept = CrossChainSubmissionJournal(preferences).read(CrossChainSubmissionJournal.Scope(1, CHAIN, ACCOUNT))
        assertEquals(record.hash, kept?.transactionHash)
        assertEquals(true, kept?.heldByAccount)
    }

    private fun store(record: OldTransferRecord) = record.also { preferences.putString(it.key, it.encoded) }

    private suspend fun submit(): Result<String> =
        walletExtrinsicService(node, preferences, CrossChainSubmissionJournal(preferences)).submitExtrinsic(chain, ByteArray(32) { 1 }) {
            call("Staking", "bond_extra", emptyMap())
        }

    private companion object {
        val CHAIN = "6b".repeat(32)
        val ACCOUNT = "01".repeat(32)
        const val UNREADABLE_BYTES = "0x04010707"
    }
}
