package jp.co.soramitsu.wallet.impl.data.network.blockchain

import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.math.BigDecimal
import java.math.BigInteger
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.submission.PriorSendUnresolved
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumChainConnection
import jp.co.soramitsu.runtime.multiNetwork.connection.EthereumConnectionPool
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.network.blockchain.balance.InMemoryPreferences
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.web3j.crypto.Hash
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.Request
import org.web3j.protocol.core.Response
import org.web3j.protocol.core.methods.response.EthBlock
import org.web3j.protocol.core.methods.response.EthChainId
import org.web3j.protocol.core.methods.response.EthGetTransactionCount
import org.web3j.protocol.core.methods.response.EthGetTransactionReceipt
import org.web3j.protocol.core.methods.response.EthSendTransaction
import org.web3j.protocol.core.methods.response.EthTransaction
import org.web3j.protocol.core.methods.response.Transaction
import org.web3j.protocol.core.methods.response.TransactionReceipt

class EvmSendJournalTest {
    private val store = InMemoryPreferences()
    private val pool = mockk<EthereumConnectionPool>()
    private val web3 = mockk<Web3j>()
    private val operations = mockk<OperationDao>(relaxed = true)
    private val asset = WalletTestModels.asset(id = "ETH", chainId = "1", precision = 18)
    private val sender = "0x" + "ab".repeat(20)
    private val recipient = "0x" + "cd".repeat(20)
    private val transfer = Transfer(sender, recipient, BigDecimal.ONE, asset)
    private var now = 1_800_000_000_000L
    private val journal = journal()
    private val signed = "0x123456"
    private val hash = Hash.sha3(signed)
    private val nonce = BigInteger.valueOf(9)
    private val otherHash = "0x" + "b".repeat(64)
    private val headHash = "0x" + "c".repeat(64)
    private val block = "0x" + "a".repeat(64)

    init {
        val connection = mockk<EthereumChainConnection>()
        coEvery { pool.await("1") } returns connection
        coEvery { connection.awaitWeb3j() } returns web3
        every { connection.service } returns mockk()
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x1" })
        every { web3.ethGetTransactionByHash(any()) } returns request(EthTransaction())
        every { web3.ethGetTransactionReceipt(any()) } returns request(EthGetTransactionReceipt())
        coEvery { operations.getOperation(any()) } returns null
    }

    @Test fun restartAndNewDraftCannotSignAnUnknownPaymentAgain() {
        unknown()
        val restarted = EvmSendJournal(store, pool, operations)
        val draft = transfer.copy(sender = sender.uppercase(), recipient = recipient.uppercase(), estimateFee = BigDecimal.TEN,
            amount = BigDecimal("1.00"), quoteId = "another-review")
        assertEquals(hash, restarted.pending(draft))
        assertEquals(listOf(hash), restarted.hashes("1", sender, "ETH"))
        assertTrue(restarted.hashes("2", sender, "ETH").isEmpty())
        assertTrue(restarted.hashes("1", recipient, "ETH").isEmpty())
        assertTrue(restarted.hashes("1", sender, "token").isEmpty())
        assertNull(restarted.pending(transfer.copy(amount = BigDecimal.TEN)))
        assertNull(restarted.pending(transfer.copy(recipient = sender)))
        val failure = assertThrows(EvmBroadcastUnknown::class.java) {
            restarted.submit(draft, web3, nonce + BigInteger.ONE) { error("must not sign twice") }
        }
        assertEquals(hash, failure.transactionHash)
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun onlyTheExactReceiptOnTheRightNetworkCanReleaseAPayment() = runBlocking {
        unknown()
        val restarted = EvmSendJournal(store, pool, operations)
        suspend fun status() = restarted.checkStatus("1", sender, "ETH", hash)
        assertEquals(EvmSendJournal.Status.Unknown, status())
        every { web3.ethGetTransactionByHash(hash) } returns request(EthTransaction().apply {
            result = Transaction().also { it.hash = this@EvmSendJournalTest.hash }
        })
        assertEquals(EvmSendJournal.Status.Pending, status())
        receipt(hash, "0x1")
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x38" })
        assertEquals(EvmSendJournal.Status.Unknown, status())
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x1" })
        receipt(block, "0x1")
        assertEquals(EvmSendJournal.Status.Unknown, status())
        receipt(hash, "0x1", null)
        assertEquals(EvmSendJournal.Status.Unknown, status())
        receipt(hash, "0x2")
        assertEquals(EvmSendJournal.Status.Unknown, status())
        assertEquals(hash, restarted.pending(transfer))
        receipt(hash, "0x1")
        val pending = OperationLocal.manualTransfer(hash, sender, "1", "ETH", BigInteger.TEN, sender, recipient,
            null, OperationLocal.Status.PENDING, OperationLocal.Source.APP)
        coEvery { operations.getOperation(hash) } returns pending
        assertEquals(EvmSendJournal.Status.Confirmed, status())
        coVerify { operations.insert(pending.copy(status = OperationLocal.Status.COMPLETED)) }
        // The screen that asked may be gone: the record stays until one said so.
        assertEquals(hash, restarted.pending(transfer))
        UserScreen.showsOutcome(hash)
        assertNull(restarted.pending(transfer))
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun cancellationAfterHandoffRetainsTheHashAndAMinedFailureClosesIt() = runBlocking {
        every { web3.ethSendRawTransaction(signed) } throws CancellationException()
        assertThrows(CancellationException::class.java) { journal.submit(transfer, web3, nonce) { signed } }
        assertEquals(hash, journal.pending(transfer))
        receipt(hash, "0x0")
        assertEquals(EvmSendJournal.Status.Failed, journal.checkStatus("1", sender, "ETH", hash))
        assertNull(journal.pending(transfer))
    }

    @Test fun aDefiniteRefusalReleasesTheOriginalAndAnAcceptanceThatWasShownClearsTheRecord() = runBlocking {
        every { web3.ethSendRawTransaction(signed) } returns request(EthSendTransaction().apply {
            error = Response.Error(-32000, "insufficient funds")
        })
        assertThrows(EthereumRequestError::class.java) { journal.submit(transfer, web3, nonce) { signed } }
        assertNull(journal.pending(transfer))
        every { web3.ethSendRawTransaction(signed) } returns request(EthSendTransaction().apply { result = hash })
        assertEquals(hash, journal.submit(transfer, web3, nonce) { signed })
        assertEquals(hash, journal.pending(transfer))
        UserScreen.showsReceipt(hash)
        assertNull(journal.pending(transfer))
    }

    @Test fun missingDurableStoragePreventsNetworkHandoff() {
        val unavailable = mockk<Preferences>()
        every { unavailable.getString(any()) } returns null
        every { unavailable.replaceStringsDurably(any(), any()) } returns false
        val unable = EvmSendJournal(unavailable, pool, operations)
        assertThrows(IllegalStateException::class.java) { unable.submit(transfer, web3, nonce) { signed } }
        assertThrows(IllegalStateException::class.java) { unable.pending(transfer) }
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun aFinalizedRevertOrPlainCancellationResolvesOnlyTheOriginalAttemptAfterRestart() = runBlocking {
        for (status in listOf("0x0", "0x1")) {
            unknown()
            val restarted = EvmSendJournal(store, pool, operations)
            replacement(status)
            val pending = OperationLocal.manualTransfer(hash, sender, "1", "ETH", BigInteger.TEN, sender, recipient,
                null, OperationLocal.Status.PENDING, OperationLocal.Source.APP)
            coEvery { operations.getOperation(hash) } returns pending
            assertEquals(EvmSendJournal.Status.Replaced, restarted.checkStatus("1", sender, "ETH", hash))
            assertNull(restarted.pending(transfer))
            assertTrue(store.keysWithPrefixes(setOf("evm.pending."), 8, 512, 4096, true).isEmpty())
            coVerify { operations.insert(pending.copy(status = OperationLocal.Status.FAILED)) }
        }
        verify(exactly = 2) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun successfulReplacementsThatCouldMoveFundsNeverInviteARepeat() = runBlocking {
        unknown()
        val candidate = replacement("0x1")
        candidate.to = recipient
        unresolved()
        candidate.to = sender
        candidate.setValue("0x1")
        unresolved()
        candidate.setValue("0x0")
        candidate.input = "0x1234"
        unresolved()
        candidate.input = "0x"
        candidate.setGas("0x5207")
        unresolved()
        candidate.setGas("0x5208")
        candidate.type = "0x4"
        unresolved()
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    @Test fun aCancelWithTheGasARollupEstimatedIsRecognisedWhenItLands() = runBlocking {
        unknown()
        // A cancel signed with 20% above a rollup's estimate of 400001, which used all of that estimate.
        val candidate = replacement("0x1")
        candidate.setGas("0x75302")
        gasUsed("0x61a81")
        assertEquals(EvmSendJournal.Status.Replaced, journal.checkStatus("1", sender, "ETH", hash))
        assertNull(journal.pending(transfer))
    }

    @Test fun aSelfSendThatUsedMoreGasThanItsLimitOrLessThanATransferIsNoCancel() = runBlocking {
        unknown()
        val candidate = replacement("0x1")
        candidate.setGas("0x75302")
        gasUsed("0x75303")
        unresolved()
        gasUsed("0x5207")
        unresolved()
    }

    @Test fun nonceAdvanceAloneOrAConflictingReplacementDoesNotReleaseAnAttempt() = runBlocking {
        unknown()
        val candidate = replacement("0x0")
        candidate.from = recipient
        unresolved()
        candidate.from = sender
        candidate.setNonce("0xa")
        unresolved()
        candidate.setNonce("0x9")
        candidate.hash = hash
        unresolved()
        candidate.hash = otherHash
        candidate.blockHash = headHash
        unresolved()
        candidate.blockHash = block
        every { web3.ethGetTransactionReceipt(otherHash) } returns request(EthGetTransactionReceipt())
        unresolved()
        replacement("0x2")
        unresolved()
        replacement("0x0")
        every { web3.ethGetTransactionCount(any(), any()) } returns request(EthGetTransactionCount().apply { result = "0x9" })
        unresolved()
        every { web3.ethGetTransactionCount(any(), any()) } throws java.io.IOException("pruned state")
        unresolved()
        every { web3.ethGetBlockByNumber(any(), any()) } returns request(EthBlock().apply {
            error = Response.Error(-32602, "finalized unsupported")
        })
        unresolved()
    }

    @Test fun originalReappearingOrContradictoryFullBlockOrderingPreservesThePayment() = runBlocking {
        unknown()
        val candidate = replacement("0x0")
        val unrelated = EthBlock.TransactionObject().apply { from = recipient }
        every { web3.ethGetBlockByNumber(any(), true) } returns request(
            blockResponse("0x1a", block, listOf(unrelated, candidate))
        )
        unresolved()
        unrelated.hash = hash
        every { web3.ethGetBlockByNumber(any(), true) } returns request(
            blockResponse("0x1a", block, listOf(candidate, unrelated))
        )
        unresolved()
        replacement("0x0")
        every { web3.ethGetTransactionByHash(hash) } returnsMany listOf(
            request(EthTransaction()),
            request(EthTransaction().apply { result = Transaction().also { it.hash = this@EvmSendJournalTest.hash } })
        )
        unresolved()
    }

    @Test fun aChangedNetworkOrInconsistentBlockCanNeverResolveAReplacement() = runBlocking {
        unknown()
        replacement("0x0")
        every { web3.ethChainId() } returnsMany listOf(
            request(EthChainId().apply { result = "0x1" }),
            request(EthChainId().apply { result = "0x38" })
        )
        unresolved()
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x1" })
        every { web3.ethGetBlockByNumber(match { it.value == "0x20" }, false) } returns
            request(blockResponse("0x20", block, emptyList()))
        unresolved()
        replacement("0x0")
        every { web3.ethGetBlockByNumber(match { it.value == "0x1a" }, false) } returns
            request(blockResponse("0x1a", block, listOf(EthBlock.TransactionHash(hash))))
        unresolved()
        replacement("0x0")
        every { web3.ethGetTransactionReceipt(hash) } returnsMany listOf(
            request(EthGetTransactionReceipt()), request(EthGetTransactionReceipt().apply { result = TransactionReceipt() })
        )
        unresolved()
    }

    // Without the nonce there is no search for a replacement, and only one message can end the hold of the same payment.
    @Test fun aRecordFromBeforeTheGateWithoutItsNonceIsReportedUntilAScreenShowsItAndNeverGuessedAbout() = runBlocking {
        unknown()
        replacement("0x0")
        fromBeforeTheGate()
        val key = store.keysWithPrefixes(setOf("evm.pending."), 8, 512, 4096, true).single { ".nonce." in it }
        val original = requireNotNull(store.getString(key))
        assertTrue(original.startsWith("9 "))
        for (lost in listOf<() -> Unit>({ store.putString(key, original.replaceFirst("9 ", "10 ")) }, { store.removeField(key) })) {
            lost()
            assertFalse(journal.decidedByGate(transfer))
            // It holds the same payment: nothing is known of the nonce it would have to be signed with.
            assertEquals(SendGateDecision.SEND, journal.admit(transfer))
            assertThrows(EvmBroadcastUnknown::class.java) { journal.submit(transfer, web3, nonce) { error("must not sign") } }
            assertEquals(EvmSendJournal.Status.Unverified, journal.checkStatus("1", sender, "ETH", hash))
            UserScreen.restarts()
            assertEquals(hash, journal.pending(transfer))
        }
        verify(exactly = 0) { web3.ethGetTransactionCount(any(), any()) }
        receipt(hash, "0x1")
        assertEquals(EvmSendJournal.Status.Confirmed, journal.checkStatus("1", sender, "ETH", hash))
        every { web3.ethGetTransactionReceipt(hash) } returns request(EthGetTransactionReceipt())
        assertEquals(EvmSendJournal.Status.Unverified, journal.checkStatus("1", sender, "ETH", hash))
        UserScreen.showsOutcome(hash)
        assertNull(journal.pending(transfer))
    }

    // The network has not reached the nonce: another app's transaction was before the payment in the pools and was
    // dropped. Neither the payment nor its cancel can be included, and the account was refused for good.
    @Test fun aNonceThatIsNotReachedForADayIsReportedUntilAScreenShowsItAndThenHoldsNothing() = runBlocking {
        unknown()
        latestNonce("0x8")
        val other = "f".repeat(64)
        now += EVM_NONCE_GAP_MILLIS - 1
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit(transfer))
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, other))
        assertEquals(EvmCancelDecision.Action.CANCEL, journal.openCancel("1", sender).first.action)

        now += 1
        val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = hash)
        for (intent in listOf(journal.intentOf(transfer), other)) {
            assertEquals(unknown, journal().admit("1", sender, intent))
            UserScreen.restarts()
            assertEquals(hash, journal.pending(transfer))
        }
        val cancel = EvmCancelDecision(EvmCancelDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = hash)
        assertEquals(cancel to null, journal.openCancel("1", sender))
        UserScreen.showsOutcome(hash)
        assertNull(journal.pending(transfer))
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, other))
        assertTrue(store.keysWithPrefixes(setOf("evm."), 8, 512, 4096, true).isEmpty())
        verify(exactly = 1) { web3.ethSendRawTransaction(any()) }
    }

    // A copy signed an hour ago waits in the pools as the first one did, and would land behind the next payment.
    @Test fun theDayCountsFromTheLastSignedCopyAndACancelLeavesItAsItIs() = runBlocking {
        val hour = 60 * 60 * 1_000L
        for (bytes in listOf("0xabcdef", signed)) {
            unknown()
            latestNonce("0x8")
            now += 23 * hour
            every { web3.ethSendRawTransaction(bytes) } throws java.io.IOException("no reply")
            assertThrows(EvmBroadcastUnknown::class.java) { journal.submit(transfer, web3, nonce) { bytes } }
            now += 23 * hour
            journal.recordCancel("1", sender, requireNotNull(journal.openCancel("1", sender).second), otherHash)
            now += hour - 1
            assertEquals(SendGateDecision.REFUSE, journal().admit(transfer))
            now += 1
            assertEquals(Hash.sha3(bytes), journal().admit(transfer).hash)
            UserScreen.showsOutcome(Hash.sha3(bytes))
            assertEquals(SendGateDecision.SEND, journal.admit(transfer))
        }
    }

    // Otherwise a payment that a node refuses once a day would hold for ever.
    @Test fun aRefusedCopyLeavesTheTimeOfTheOneBefore() = runBlocking {
        unknown()
        latestNonce("0x8")
        now += EVM_NONCE_GAP_MILLIS - 1
        every { web3.ethSendRawTransaction(any()) } returns request(EthSendTransaction().apply {
            error = Response.Error(-32_000, "insufficient funds for gas * price + value")
        })
        for (bytes in listOf(signed, "0xabcdef")) {
            assertThrows(EthereumRequestError::class.java) { journal.submit(transfer, web3, nonce) { bytes } }
        }
        now += 1
        val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = hash)
        assertEquals(unknown, journal.admit(transfer))
    }

    @Test fun aClockThatWasSetBackOrARecordWithoutItsTimeEndsTheWaitForTheNonce() = runBlocking {
        unknown()
        latestNonce("0x8")
        val signedAt = now
        val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = hash)
        now = signedAt - EVM_NONCE_GAP_MILLIS + 1
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, "f".repeat(64)))
        now -= 1
        assertEquals(unknown, journal.admit("1", sender, "f".repeat(64)))
        UserScreen.restarts()

        now = signedAt
        val gate = store.keysWithPrefixes(setOf("evm.gate."), 9, 200, 2_000, true).single { !it.endsWith(".time") }
        // The layout that earlier versions read, and the only one they write: they leave the time of another record.
        assertEquals("${journal.intentOf(transfer)} 9 455448 $hash", store.getString(gate))
        val time = requireNotNull(store.getString("$gate.time"))
        assertTrue(time.startsWith("$signedAt "))
        for (lost in listOf<() -> Unit>(
            { store.putString(gate, "${journal.intentOf(transfer)} 9 455448 $hash,$otherHash") },
            { store.putString(gate, "${journal.intentOf(transfer)} 9 455448 $hash"); store.putString("$gate.time", time.replaceFirst("18", "19")) },
            { store.putString("$gate.time", "damaged") },
            { store.removeField("$gate.time") }
        )) {
            assertEquals(SendGateDecision.REFUSE, journal().admit("1", sender, "f".repeat(64)))
            lost()
            assertEquals(SendGateDecision.Action.OUTCOME_UNKNOWN, journal().admit("1", sender, "f".repeat(64)).action)
            UserScreen.restarts()
            store.putString(gate, "${journal.intentOf(transfer)} 9 455448 $hash")
            store.putString("$gate.time", time)
        }
        assertEquals(SendGateDecision.REFUSE, journal().admit("1", sender, "f".repeat(64)))
    }

    // A node that keeps the transaction behind the unused nonce ends the hold no later than one that lost it.
    @Test fun aStatusCheckReportsANonceThatIsNotReachedForADayAlsoWhenANodeHasTheTransaction() = runBlocking {
        for (known in listOf(false, true)) {
            unknown()
            latestNonce("0x8")
            every { web3.ethGetTransactionByHash(hash) } returns request(EthTransaction().apply {
                if (known) result = Transaction().also { it.hash = this@EvmSendJournalTest.hash }
            })
            now += EVM_NONCE_GAP_MILLIS - 1
            val before = if (known) EvmSendJournal.Status.Pending else EvmSendJournal.Status.Unknown
            assertEquals(before, journal.checkStatus("1", sender, "ETH", hash))
            now += 1
            // The nonce is the next one: any copy can still be included.
            latestNonce("0x9")
            assertEquals(before, journal.checkStatus("1", sender, "ETH", hash))
            latestNonce("0x8")
            assertEquals(EvmSendJournal.Status.Unverified, journal().checkStatus("1", sender, "ETH", hash))
            UserScreen.restarts()
            assertEquals(hash, journal.pending(transfer))
            assertEquals(EvmSendJournal.Status.Unverified, journal.checkStatus("1", sender, "ETH", hash))
            UserScreen.showsOutcome(hash)
            assertEquals(SendGateDecision.SEND, journal.admit(transfer))
        }
        coVerify(exactly = 0) { operations.insert(any<OperationLocal>()) }
    }

    @Test fun aTransactionThatANodeHasTellsTheNonceThatItsRecordLost() = runBlocking {
        unknown()
        fromBeforeTheGate()
        store.keysWithPrefixes(setOf("evm.pending."), 8, 512, 4096, true).filter { ".nonce." in it }.forEach(store::removeField)
        every { web3.ethGetTransactionByHash(hash) } returns request(EthTransaction().apply {
            result = Transaction().also {
                it.hash = this@EvmSendJournalTest.hash
                it.setNonce("0x9")
            }
        })
        latestNonce("0x9")
        assertEquals(EvmSendJournal.Status.Pending, journal.checkStatus("1", sender, "ETH", hash))
        latestNonce("0x8")
        assertEquals(EvmSendJournal.Status.Unverified, journal.checkStatus("1", sender, "ETH", hash))
    }

    // The version before the gate kept no record that a cancel or the same payment could follow: while no node had the
    // transaction, the same payment was refused until another payment used the nonce.
    @Test fun aPaymentFromBeforeTheGateIsSignedAgainWithItsNonceOrCancelled() = runBlocking {
        unknown()
        fromBeforeTheGate()
        latestNonce("0x9")
        assertEquals(EvmCancelDecision.Action.NOTHING_TO_CANCEL, journal.openCancel("1", sender).first.action)
        val other = transfer.copy(amount = BigDecimal("1.5"))
        assertEquals(SendGateDecision.SEND, journal.admit(other))
        assertTrue(journal.decidedByGate(transfer))
        assertEquals(EvmCancelDecision.Action.NOTHING_TO_CANCEL, journal.openCancel("1", sender).first.action)

        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit(transfer))
        assertEquals(SendGateDecision.REFUSE, journal.admit(other))
        assertEquals(EvmCancelDecision(EvmCancelDecision.Action.CANCEL, nonce = nonce), journal.openCancel("1", sender).first)
        val copy = "0xabcdef"
        every { web3.ethSendRawTransaction(copy) } returns request(EthSendTransaction().apply { result = Hash.sha3(copy) })
        assertEquals(Hash.sha3(copy), journal.submit(transfer, web3, nonce) { copy })
        UserScreen.showsReceipt(Hash.sha3(copy))
        assertNull(journal.pending(transfer))
        assertEquals(SendGateDecision.SEND, journal.admit(other))
    }

    @Test fun staleReceiptsAndUnrelatedTransactionsCannotClearTheOriginal() = runBlocking {
        unknown()
        receipt(hash, "0x1", headHash)
        unresolved()
        receipt(hash, "0x1")
        every { web3.ethGetBlockByNumber(any(), false) } returns request(
            blockResponse("0x1a", block, listOf(EthBlock.TransactionHash(otherHash)))
        )
        unresolved()
        every { web3.ethGetBlockByNumber(any(), false) } returns request(
            blockResponse("0x1b", block, listOf(EthBlock.TransactionHash(hash)))
        )
        unresolved()
        every { web3.ethGetBlockByNumber(any(), false) } throws CancellationException()
        assertThrows(CancellationException::class.java) {
            runBlocking { journal.checkStatus("1", sender, "ETH", hash) }
        }
        assertEquals(hash, journal.pending(transfer))
    }

    @Test fun replacementProofRequiresTheSameNetworkAtBothEndsAndAnAbsentOriginal() = runBlocking {
        val candidate = replacement("0x1")
        assertTrue(web3.provesEvmCancellation("1", sender, nonce, hash))
        assertFalse(web3.provesEvmCancellation("2", sender, nonce, hash))
        // The other sender's nonce also advanced. Only the original sender is in that block.
        every { web3.ethGetTransactionCount(recipient, any()) } answers {
            val height = Integer.decode(secondArg<DefaultBlockParameter>().value)
            request(EthGetTransactionCount().apply { result = if (height >= 26) "0xa" else "0x9" })
        }
        assertFalse(web3.provesEvmCancellation("1", recipient, nonce, hash))
        assertFalse(web3.provesEvmCancellation("1", sender, BigInteger.valueOf(10), hash))
        assertFalse(web3.provesEvmCancellation("1", sender, -BigInteger.ONE, hash))
        assertFalse(web3.provesEvmCancellation("1", sender, nonce, "bad"))
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x1" }) andThen
            request(EthChainId().apply { result = "0x2" })
        assertFalse(web3.provesEvmCancellation("1", sender, nonce, hash))
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x1" })
        candidate.input = "0xa9059cbb"
        assertFalse(web3.provesEvmCancellation("1", sender, nonce, hash))
        replacement("0x0")
        assertTrue(web3.provesEvmCancellation("1", sender, nonce, hash))
        every { web3.ethGetTransactionByHash(hash) } returns request(EthTransaction().apply {
            result = Transaction().also { it.hash = this@EvmSendJournalTest.hash }
        })
        assertFalse(web3.provesEvmCancellation("1", sender, nonce, hash))
    }

    @Test fun invalidNonceNeverSignsOrSends() {
        val exhausted = BigInteger.ONE.shiftLeft(64) - BigInteger.ONE
        for (invalid in listOf(-BigInteger.ONE, exhausted, exhausted + BigInteger.ONE)) {
            assertThrows(IllegalArgumentException::class.java) { journal.submit(transfer, web3, invalid) { error("sign") } }
        }
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    private suspend fun unresolved() {
        assertEquals(EvmSendJournal.Status.Unknown, journal.checkStatus("1", sender, "ETH", hash))
        assertEquals(hash, EvmSendJournal(store, pool, operations).pending(transfer))
        coVerify(exactly = 0) { operations.insert(any<OperationLocal>()) }
    }

    private fun blockResponse(height: String, blockHash: String, entries: List<EthBlock.TransactionResult<*>>) =
        EthBlock().apply {
            result = EthBlock.Block().apply {
                setNumber(height)
                hash = blockHash
                transactions = entries
            }
        }

    private fun replacement(statusCode: String, minedHash: String = otherHash): EthBlock.TransactionObject {
        val candidate = EthBlock.TransactionObject().apply {
            hash = minedHash
            from = sender
            to = sender
            type = "0x2"
            setValue("0x0")
            setNonce("0x9")
            setGas("0x5208")
            input = "0x"
            blockHash = block
            setBlockNumber("0x1a")
            setTransactionIndex("0x0")
        }
        every { web3.ethGetTransactionCount(sender, any()) } answers {
            val height = Integer.decode(secondArg<DefaultBlockParameter>().value)
            request(EthGetTransactionCount().apply { result = if (height >= 26) "0xa" else "0x9" })
        }
        every { web3.ethGetBlockByNumber(any(), any()) } answers {
            val full = secondArg<Boolean>()
            when (val height = firstArg<DefaultBlockParameter>().value) {
                "finalized", "0x20" -> request(blockResponse("0x20", headHash, emptyList()))
                "0x1a" -> request(blockResponse(height, block, if (full) listOf(candidate) else listOf(EthBlock.TransactionHash(minedHash))))
                else -> error("Unexpected block $height")
            }
        }
        every { web3.ethGetTransactionReceipt(minedHash) } returns request(EthGetTransactionReceipt().apply {
            result = TransactionReceipt().also {
                it.transactionHash = minedHash
                it.blockHash = block
                it.status = statusCode
                it.from = sender
                it.to = sender
                it.setBlockNumber("0x1a")
                it.setTransactionIndex("0x0")
                it.setGasUsed("0x5208")
                it.logs = emptyList()
            }
        })
        return candidate
    }

    @Test fun anotherPaymentOfTheSenderIsRefusedWhileOneIsUnknownAndTheSameOneIsSignedAgainWithItsNonce() = runBlocking {
        unknown()
        latestNonce("0x9")
        val other = transfer.copy(amount = BigDecimal("1.5"))
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, journal.intentOf(other)))
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, EvmSendJournal.intentOf("nft", "contract", "1")))
        assertThrows(PriorSendUnresolved::class.java) { journal.submit(other, web3, nonce + BigInteger.ONE) { error("must not sign") } }
        assertFalse(journal.decidedByGate(other))
        assertTrue(journal.decidedByGate(transfer))

        val same = journal.admit("1", sender, journal.intentOf(transfer))
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), same)
        assertThrows(EvmBroadcastUnknown::class.java) { journal.submit(transfer, web3, nonce + BigInteger.ONE) { error("must not sign") } }
        val copy = "0xabcdef"
        every { web3.ethSendRawTransaction(copy) } returns request(EthSendTransaction().apply { result = Hash.sha3(copy) })
        assertEquals(Hash.sha3(copy), journal.submit(transfer, web3, nonce) { copy })
        UserScreen.showsReceipt(Hash.sha3(copy))

        // The node took a copy and the user saw that: the sender may send again.
        assertNull(journal.pending(transfer))
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, journal.intentOf(other)))
        verify(exactly = 1) { web3.ethSendRawTransaction(signed) }
    }

    // The confirmation screen once kept such a payment from the gate for as long as no receipt came.
    @Test fun theGateDecidesThePaymentAlsoWhenACancelOrEightCopiesAreRecorded() = runBlocking {
        val intent = journal.intentOf(transfer)
        for (cancelled in listOf(true, false)) {
            unknown()
            latestNonce("0x9")
            if (cancelled) {
                journal.recordCancel("1", sender, requireNotNull(journal.openCancel("1", sender).second), "0x" + "c".repeat(64))
            } else {
                every { web3.ethSendRawTransaction(any()) } throws java.io.IOException("no reply")
                for (copy in 2..EVM_MAX_COPIES) {
                    assertThrows(EvmBroadcastUnknown::class.java) { journal.submit(transfer, web3, nonce) { "0xabcde$copy" } }
                }
            }
            assertEquals(hash, journal.pending(transfer))
            assertTrue(journal.decidedByGate(transfer))
            assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, intent))

            latestNonce("0xa")
            val unknown = journal.admit("1", sender, intent)
            assertEquals(SendGateDecision.Action.OUTCOME_UNKNOWN, unknown.action)
            UserScreen.showsOutcome(requireNotNull(unknown.hash))
            assertNull(journal.pending(transfer))
            assertEquals(SendGateDecision.SEND, journal.admit("1", sender, intent))
        }
    }

    @Test fun aCopyThatWentThroughIsReportedUntilAScreenShowsItThenTheSenderMaySendAgain() = runBlocking {
        unknown()
        latestNonce("0xa")
        receipt(hash, "0x1")
        val pending = OperationLocal.manualTransfer(hash, sender, "1", "ETH", BigInteger.TEN, sender, recipient,
            null, OperationLocal.Status.PENDING, OperationLocal.Source.APP)
        coEvery { operations.getOperation(hash) } returns pending
        val other = transfer.copy(amount = BigDecimal("2"))

        repeat(2) {
            // The message was thrown to a screen that was gone, or the process ended first.
            val decision = EvmSendJournal(store, pool, operations).admit("1", sender, journal.intentOf(other))
            assertEquals(SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash), decision)
            UserScreen.restarts()
            assertEquals(hash, journal.pending(transfer))
        }
        coVerify { operations.insert(pending.copy(status = OperationLocal.Status.COMPLETED)) }
        assertEquals(SendGateDecision.Action.ALREADY_SENT, journal.admit("1", sender, journal.intentOf(other)).action)
        UserScreen.showsOutcome(hash)
        assertNull(journal.pending(transfer))
        assertTrue(journal.hashes("1", sender, "ETH").isEmpty())
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, journal.intentOf(other)))
    }

    @Test fun aRevertedCopyLetsTheNextSendGoOn() = runBlocking {
        unknown()
        latestNonce("0x9")
        receipt(hash, "0x0")
        assertEquals(SendGateDecision(SendGateDecision.Action.SEND, clear = true), journal.admit("1", sender, "f".repeat(64)))
        assertNull(journal.pending(transfer))
    }

    // The payment may have landed: another server of the endpoint has no receipt yet, or a node pruned it.
    @Test fun aUsedNonceWithoutAReceiptIsReportedUntilAScreenShowsItAlsoForTheSamePayment() = runBlocking {
        unknown()
        latestNonce("0xa")
        clearMocks(web3, answers = false)
        val unknown = SendGateDecision(SendGateDecision.Action.OUTCOME_UNKNOWN, clear = true, hash = hash)

        for (intent in listOf(journal.intentOf(transfer), "f".repeat(64))) {
            // Nobody saw the message: a request without a screen, or a process that ended first, forgets nothing.
            assertEquals(unknown, journal().admit("1", sender, intent))
            UserScreen.restarts()
            assertEquals(hash, journal.pending(transfer))
        }
        // The receipts were read again before that was said, four times for each send.
        verify(exactly = 8) { web3.ethGetTransactionReceipt(hash) }
        coVerify(exactly = 0) { operations.insert(any<OperationLocal>()) }

        assertEquals(unknown, journal.admit("1", sender, journal.intentOf(transfer)))
        UserScreen.showsOutcome(hash)
        assertNull(journal.pending(transfer))
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, journal.intentOf(transfer)))
        verify(exactly = 0) { web3.ethSendRawTransaction(any()) }
    }

    // The status check, too, must end the hold of the same payment: with a cancel recorded, or a record that the release
    // before the gate kept, it was the only thing left to ask.
    @Test fun aStatusCheckOfAUsedNonceWithoutAReceiptEndsTheHoldOnceAScreenShowedThat() = runBlocking {
        for (beforeTheGate in listOf(false, true)) {
            unknown()
            latestNonce("0x9")
            assertEquals(EvmSendJournal.Status.Unknown, journal.checkStatus("1", sender, "ETH", hash))
            if (beforeTheGate) fromBeforeTheGate()
            assertTrue(journal.decidedByGate(transfer))

            latestNonce("0xa")
            repeat(2) {
                assertEquals(EvmSendJournal.Status.Unverified, journal().checkStatus("1", sender, "ETH", hash))
                UserScreen.restarts()
                assertEquals(hash, journal.pending(transfer))
            }
            assertEquals(EvmSendJournal.Status.Unverified, journal.checkStatus("1", sender, "ETH", hash))
            UserScreen.showsOutcome(hash)
            assertNull(journal.pending(transfer))
            assertEquals(SendGateDecision.SEND, journal.admit("1", sender, journal.intentOf(transfer)))
        }
        coVerify(exactly = 0) { operations.insert(any<OperationLocal>()) }
    }

    @Test fun aStatusCheckCallsAPaymentFailedOrCancelledOnlyFromAReceiptOfWhatUsedItsNonce() = runBlocking {
        unknown()
        latestNonce("0xa")
        val copy = "0xabcdef"
        every { web3.ethSendRawTransaction(copy) } throws java.io.IOException("no reply")
        assertThrows(EvmBroadcastUnknown::class.java) { journal.submit(transfer, web3, nonce) { copy } }

        // The second copy went through: the next send says so, with its own hash.
        minedReceipt(Hash.sha3(copy), "0x1")
        assertEquals(EvmSendJournal.Status.Unknown, journal.checkStatus("1", sender, "ETH", hash))
        assertEquals(Hash.sha3(copy), journal.admit("1", sender, journal.intentOf(transfer)).hash)
        assertEquals(hash, journal.pending(transfer))

        minedReceipt(Hash.sha3(copy), "0x0")
        assertEquals(EvmSendJournal.Status.Failed, journal.checkStatus("1", sender, "ETH", hash))
        assertNull(journal.pending(transfer))
    }

    @Test fun aReceiptThatComesLateReportsThePaymentAsGoneThrough() = runBlocking {
        unknown()
        latestNonce("0xa")
        receipt(hash, "0x1")
        val found = web3.ethGetTransactionReceipt(hash)
        val none = request(EthGetTransactionReceipt())
        val wentThrough = SendGateDecision(SendGateDecision.Action.ALREADY_SENT, clear = true, hash = hash)

        // A server one block behind catches up while the receipts are read again.
        every { web3.ethGetTransactionReceipt(hash) } returnsMany listOf(none, none, found)
        assertEquals(wentThrough, journal.admit("1", sender, journal.intentOf(transfer)))

        // It stays behind for the whole of one confirmation and has caught up by the next.
        every { web3.ethGetTransactionReceipt(hash) } returnsMany listOf(none, none, none, none, found)
        assertEquals(SendGateDecision.Action.OUTCOME_UNKNOWN, journal.admit("1", sender, journal.intentOf(transfer)).action)
        assertEquals(wentThrough, journal.admit("1", sender, journal.intentOf(transfer)))
        assertEquals(hash, journal.pending(transfer))
    }

    @Test fun aReceiptThatCannotBeReadAgainRefusesAndKeepsTheRecord() = runBlocking {
        unknown()
        latestNonce("0xa")
        val none = request(EthGetTransactionReceipt())
        every { web3.ethGetTransactionReceipt(hash) } returns none andThenThrows java.io.IOException("offline")
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, "f".repeat(64)))
        assertEquals(hash, journal.pending(transfer))
    }

    @Test fun aFinalizedTransactionThatIsARecordedCopyIsNoReplacement() = runBlocking {
        unknown()
        val copy = "0xabcdef"
        every { web3.ethSendRawTransaction(copy) } throws java.io.IOException("no reply")
        assertThrows(EvmBroadcastUnknown::class.java) { journal.submit(transfer, web3, nonce) { copy } }
        replacement("0x0", Hash.sha3(copy))

        assertEquals(EvmSendJournal.Status.Unknown, journal.checkStatus("1", sender, "ETH", hash))
        assertTrue(journal.pending(transfer) != null)
    }

    @Test fun aLookupFailureOrAnotherNetworkRefusesAndKeepsTheRecord() = runBlocking {
        unknown()
        every { web3.ethGetTransactionCount(sender, DefaultBlockParameterName.LATEST) } throws java.io.IOException("offline")
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, "f".repeat(64)))
        latestNonce("0xa")
        every { web3.ethChainId() } returns request(EthChainId().apply { result = "0x38" })
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, "f".repeat(64)))
        assertEquals(hash, journal.pending(transfer))
        // Other senders and networks are not held.
        assertEquals(SendGateDecision.SEND, journal.admit("1", recipient, "f".repeat(64)))
        assertEquals(SendGateDecision.SEND, journal.admit("2", sender, "f".repeat(64)))
    }

    @Test fun aDefiniteRefusalDropsTheRecord() {
        every { web3.ethSendRawTransaction(signed) } returns request(
            EthSendTransaction().apply { error = Response.Error(-32_000, "insufficient funds") }
        )
        assertThrows(EthereumRequestError::class.java) { journal.submit(transfer, web3, nonce) { signed } }
        assertEquals(SendGateDecision.SEND, runBlocking { journal.admit("1", sender, "f".repeat(64)) })
        assertNull(journal.pending(transfer))
    }

    // The payment signed again with its recorded nonce and the same fees is the same bytes. A node's definite refusal of
    // them says nothing of the first broadcast, which may still be in another pool. Before the fix the refusal dropped
    // the gate and status records, and another payment was signed with the next nonce: both could land.
    @Test fun aRefusalOfTheSameBytesSentAgainKeepsBothRecords() = runBlocking {
        unknown()
        latestNonce("0x9")
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit("1", sender, journal.intentOf(transfer)))
        every { web3.ethSendRawTransaction(signed) } returns request(EthSendTransaction().apply {
            error = Response.Error(-32_000, "max fee per gas less than block base fee")
        })

        assertThrows(EthereumRequestError::class.java) { journal.submit(transfer, web3, nonce) { signed } }

        assertEquals(hash, journal.pending(transfer))
        assertEquals(listOf(hash), journal.hashes("1", sender, "ETH"))
        val other = transfer.copy(amount = BigDecimal("1.5"))
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, journal.intentOf(other)))
        assertThrows(PriorSendUnresolved::class.java) { journal.submit(other, web3, nonce + BigInteger.ONE) { error("must not sign") } }
        // A restart keeps them too.
        assertEquals(SendGateDecision.REFUSE, EvmSendJournal(store, pool, operations).admit("1", sender, journal.intentOf(other)))
    }

    // A copy with new fees is new bytes, which no node had: its refusal drops it, and only it.
    @Test fun aRefusedCopyWithNewFeesIsTheOnlyHashDropped() = runBlocking {
        unknown()
        latestNonce("0x9")
        val copy = "0xabcdef"
        every { web3.ethSendRawTransaction(copy) } returns request(EthSendTransaction().apply {
            error = Response.Error(-32_000, "insufficient funds for gas * price + value")
        })

        assertThrows(EthereumRequestError::class.java) { journal.submit(transfer, web3, nonce) { copy } }

        assertEquals(hash, journal.pending(transfer))
        val other = transfer.copy(amount = BigDecimal("1.5"))
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, journal.intentOf(other)))
        // Only the first copy is still asked about.
        verify(exactly = 0) { web3.ethGetTransactionReceipt(Hash.sha3(copy)) }
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit("1", sender, journal.intentOf(transfer)))
    }

    // The same for a gated (NFT or dApp) send: a refusal of bytes recorded before keeps them, a new copy is dropped.
    @Test fun aGatedSendKeepsACopyRecordedBeforeWhenTheSameBytesAreRefused() = runBlocking {
        val nft = EvmSendJournal.intentOf("nft", "1", "contract", "7")
        every { web3.ethSendRawTransaction(signed) } throws java.io.IOException("no reply")
        assertThrows(EvmBroadcastUnknown::class.java) { journal.submitGated("1", sender, nft, nonce, web3) { signed } }
        latestNonce("0x9")
        every { web3.ethSendRawTransaction(any()) } returns request(EthSendTransaction().apply {
            error = Response.Error(-32_000, "insufficient funds for gas * price + value")
        })

        assertThrows(EthereumRequestError::class.java) { journal.submitGated("1", sender, nft, nonce, web3) { signed } }
        assertThrows(EthereumRequestError::class.java) { journal.submitGated("1", sender, nft, nonce, web3) { "0xabcdef" } }

        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, journal.intentOf(transfer)))
        verify(exactly = 0) { web3.ethGetTransactionReceipt(Hash.sha3("0xabcdef")) }
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit("1", sender, nft))
    }

    @Test fun aSettledStatusCheckAlsoReleasesTheGate() = runBlocking {
        unknown()
        receipt(hash, "0x1")
        assertEquals(EvmSendJournal.Status.Confirmed, journal.checkStatus("1", sender, "ETH", hash))
        // Until a screen showed the status, the next send says it.
        latestNonce("0xa")
        assertEquals(SendGateDecision.Action.ALREADY_SENT, journal.admit("1", sender, "f".repeat(64)).action)
        UserScreen.showsOutcome(hash)
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, "f".repeat(64)))
    }

    @Test fun aGatedSendIsRecordedBeforeTheNodeAndOnlyItsOwnCopiesFollowIt() = runBlocking {
        val nft = EvmSendJournal.intentOf("nft", "1", "contract", "7")
        every { web3.ethSendRawTransaction(signed) } throws java.io.IOException("no reply")
        assertThrows(EvmBroadcastUnknown::class.java) { journal.submitGated("1", sender, nft, nonce, web3) { signed } }
        latestNonce("0x9")
        // A wallet payment and another dApp or NFT send are refused; the same NFT send is signed again with its nonce.
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, journal.intentOf(transfer)))
        assertThrows(PriorSendUnresolved::class.java) { journal.submit(transfer, web3, nonce) { error("must not sign") } }
        assertThrows(PriorSendUnresolved::class.java) {
            journal.submitGated("1", sender, "f".repeat(64), nonce, web3) { error("must not sign") }
        }
        assertThrows(PriorSendUnresolved::class.java) {
            journal.submitGated("1", sender, nft, nonce + BigInteger.ONE, web3) { error("must not sign") }
        }
        assertEquals(SendGateDecision(SendGateDecision.Action.RESEND_SAME, nonce = nonce), journal.admit("1", sender, nft))
        val copy = "0xabcdef"
        every { web3.ethSendRawTransaction(copy) } returns request(EthSendTransaction().apply { result = Hash.sha3(copy) })
        assertEquals(Hash.sha3(copy), journal.submitGated("1", sender, nft, nonce, web3) { copy })
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, journal.intentOf(transfer)))
        UserScreen.showsReceipt(Hash.sha3(copy))
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, journal.intentOf(transfer)))
    }

    @Test fun aRecordedCopyIsSettledByTheNodeAnswer() = runBlocking {
        val dapp = "e".repeat(64)
        val second = "0x" + "d".repeat(64)
        val first = journal.record("1", sender, dapp, nonce, hash)
        val refused = journal.record("1", sender, dapp, nonce, second)
        assertThrows(PriorSendUnresolved::class.java) { journal.record("1", sender, "f".repeat(64), nonce, otherHash) }
        journal.refused("1", sender, refused)
        latestNonce("0x9")
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, "f".repeat(64)))
        journal.accepted("1", sender, otherHash)
        UserScreen.showsReceipt(otherHash)
        assertEquals(SendGateDecision.REFUSE, journal.admit("1", sender, "f".repeat(64)))
        journal.refused("1", sender, first)
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, "f".repeat(64)))
        journal.record("1", sender, dapp, nonce, hash)
        journal.accepted("1", sender, hash.uppercase().replace("0X", "0x"))
        UserScreen.showsReceipt(hash)
        assertEquals(SendGateDecision.SEND, journal.admit("1", sender, "f".repeat(64)))
    }

    private fun journal() = EvmSendJournal(store, pool, operations).also {
        it.receiptRetryMillis = 0
        it.phoneMillis = { now }
    }

    /** The gas the mined replacement of [replacement] used. */
    private fun gasUsed(value: String) {
        val receipt = web3.ethGetTransactionReceipt(otherHash).send().result
        receipt.setGasUsed(value)
    }

    /** Leaves what a version before the gate kept: the status record with its nonce. */
    private fun fromBeforeTheGate() = store.keysWithPrefixes(setOf("evm.gate."), 9, 200, 2_000, true).forEach(store::removeField)

    private fun latestNonce(value: String) {
        every { web3.ethGetTransactionCount(sender, DefaultBlockParameterName.LATEST) } returns request(
            EthGetTransactionCount().apply { result = value }
        )
    }

    private fun unknown() {
        every { web3.ethSendRawTransaction(signed) } answers {
            assertEquals(hash, EvmSendJournal(store, pool, operations).pending(transfer))
            throw java.io.IOException("no reply")
        }
        assertThrows(EvmBroadcastUnknown::class.java) { journal.submit(transfer, web3, nonce) { signed } }
    }

    /** [mined] was included in a block, whatever the journal calls it. */
    private fun minedReceipt(mined: String, code: String) {
        every { web3.ethGetBlockByNumber(any(), false) } returns request(
            blockResponse("0x1a", block, listOf(EthBlock.TransactionHash(mined)))
        )
        every { web3.ethGetTransactionReceipt(mined) } returns request(EthGetTransactionReceipt().apply {
            result = TransactionReceipt().also {
                it.transactionHash = mined
                it.blockHash = block
                it.from = sender
                it.setBlockNumber("0x1a")
                it.setTransactionIndex("0x0")
                it.status = code
            }
        })
    }

    private fun receipt(txHash: String, code: String, minedBlock: String? = block) {
        every { web3.ethGetBlockByNumber(any(), false) } returns request(
            blockResponse("0x1a", block, listOf(EthBlock.TransactionHash(hash)))
        )
        every { web3.ethGetTransactionReceipt(hash) } returns request(EthGetTransactionReceipt().apply {
            result = TransactionReceipt().also {
                it.transactionHash = txHash
                it.blockHash = minedBlock
                it.from = sender
                it.setBlockNumber("0x1a")
                it.setTransactionIndex("0x0")
                it.status = code
            }
        })
    }

    private inline fun <reified T : Response<*>> request(response: T): Request<*, T> = mockk {
        every { send() } returns response
    }
}
