package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.network.bitcoin.*
import jp.co.soramitsu.common.data.network.solana.*
import jp.co.soramitsu.common.data.network.send.*
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.data.storage.WalletSelectionEpoch
import jp.co.soramitsu.common.data.storage.pin.WalletViewOnlyAccess
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.coredb.dao.OperationDao
import jp.co.soramitsu.coredb.model.OperationLocal
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.wallet.impl.domain.SendPausePolicy
import jp.co.soramitsu.wallet.impl.domain.SendPausedException
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.bitcoinChain
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.bitcoinMetaAccount
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.solanaChain
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.solanaMetaAccount
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.MAINNET_ADDRESS
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.MAINNET_RECIPIENT
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.SOLANA_ADDRESS
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.SOLANA_RECIPIENT
import jp.co.soramitsu.testshared.any
import jp.co.soramitsu.testshared.eq
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.whenever
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.ArgumentMatchers.anySet
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong

class NativeSendRecoveryTest {
    @Test fun `restart recovery displays original payment and retry broadcasts only original bytes`() = runTest {
        val f = Fixture(); f.initialize()
        val original = f.journal.retain(f.scope, f.payment())
        val handle = requireNotNull(f.recovery.peek(f.chain.id, 1))
        assertEquals(original.reviewed, handle.reviewed); assertEquals("282", handle.feeUnits)
        val retried = f.recovery.refresh(handle, true)
        assertEquals(PendingWalletSend.State.Pending, retried.state)
        verify(f.bitcoin).broadcastTransaction(original.signedPayload, BitcoinIndexerRoutes.Network.Mainnet, f.chain.externalApi!!.history!!.url)
        assertEquals(original, WalletSendJournal(f.preferences).read(f.scope))
        verify(f.accounts, never()).getSubstrateSecrets(1)
    }

    @Test fun `confirmed status settles retained bytes and only matching app history row`() = runTest {
        val f = Fixture(); f.initialize(); val original = f.journal.retain(f.scope, f.payment())
        val operation = OperationLocal(original.transactionId, MAINNET_ADDRESS, f.chain.id, "BTC", 1,
            OperationLocal.Status.PENDING, OperationLocal.Source.APP, OperationLocal.Type.TRANSFER)
        whenever(f.operations.getOperation(original.transactionId)).thenReturn(operation)
        whenever(f.bitcoin.lookUpTransaction(any(), any(), any())).thenReturn(BitcoinTransactionLook(BitcoinEsploraTxStatus(true)))
        assertEquals(PendingWalletSend.State.Confirmed, f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), true).state)
        verify(f.operations).insert(operation.copy(status = OperationLocal.Status.COMPLETED))
        verify(f.bitcoin, never()).broadcastTransaction(any(), any(), any())
        assertEquals(original.signedPayload, f.journal.read(f.scope)?.signedPayload)
        reset(f.operations)
        whenever(f.operations.getOperation(original.transactionId)).thenReturn(operation.copy(address = "other"))
        f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), false)
        verify(f.operations, never()).insert(any<OperationLocal>())
    }

    @Test fun `wallet A B A during status check prevents retry and a stale dialog cannot act`() = runTest {
        val f = Fixture(); f.initialize(); val original = f.journal.retain(f.scope, f.payment())
        val handle = requireNotNull(f.recovery.peek(f.chain.id, 1))
        whenever(f.bitcoin.lookUpTransaction(any(), any(), any())).thenAnswer {
            repeat(2) { WalletSelectionEpoch.beginChange(); WalletSelectionEpoch.endChange() }; BitcoinTransactionLook()
        }
        val failure = runCatching { f.recovery.refresh(handle, true) }.exceptionOrNull()
        assertEquals(NativeSendException.Code.WALLET_CHANGED, (failure as NativeSendException).code)
        assertEquals(original, f.journal.read(f.scope))
        verify(f.bitcoin, never()).broadcastTransaction(any(), any(), any())
        assertTrue(runCatching { f.recovery.refresh(handle, false) }.isFailure)
    }

    @Test fun `view only and remote pause permit status but forbid explicit retry`() = runTest {
        val f = Fixture(); f.initialize(); f.journal.retain(f.scope, f.payment())
        val handle = requireNotNull(f.recovery.peek(f.chain.id, 1))
        WalletViewOnlyAccess.enter()
        try {
            assertEquals(PendingWalletSend.State.Pending, f.recovery.refresh(handle, false).state)
            assertTrue(runCatching { f.recovery.refresh(handle, true) }.isFailure)
        } finally { WalletViewOnlyAccess.pinResetCompleted() }
        val paused = NativeSendRecovery(f.accounts, f.registry, f.bitcoin, f.solana, f.preferences, f.operations,
            SendPausePolicy({ false }, { false }) { SendPausedException("Paused", "Paused") })
        assertTrue(runCatching { paused.refresh(handle, true) }.exceptionOrNull() is SendPausedException)
        verify(f.bitcoin, never()).broadcastTransaction(any(), any(), any())
    }

    @Test fun `corrupt journal remains intact and never exposes a retry handle`() = runTest {
        val f = Fixture(); f.initialize(); f.journal.retain(f.scope, f.payment())
        val key = f.values.keys.single(); f.values[key] = "corrupt"
        assertTrue(runCatching { f.recovery.peek(f.chain.id, 1) }.exceptionOrNull() is WalletSendJournalException)
        assertEquals("corrupt", f.values[key]); verifyNoInteractions(f.bitcoin)
    }

    @Test fun `Solana expiry with unknown outcome preserves exact payment and never replaces blockhash`() = runTest {
        val f = Fixture(true); f.initialize(); val original = f.journal.retain(f.scope, f.payment())
        whenever(f.solana.blockHeight(any(), any())).thenReturn(101)
        val result = f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), true)
        verify(f.solana).withGenesisHash(jp.co.soramitsu.common.model.UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH)
        assertTrue(result.expired); assertEquals(PendingWalletSend.State.Pending, result.state)
        assertEquals(original, f.journal.read(f.scope))
        verify(f.solana, never()).sendRawTransaction(any(), any(), any())
        verify(f.solana, never()).latestBlockhash(any(), any())
    }

    @Test fun `Solana payment proven expired is released and its history row closed as failed`() = runTest {
        val f = Fixture(true); f.initialize(); val original = f.journal.retain(f.scope, f.payment())
        // Two endpoints each proved the expiry.
        whenever(f.solana.signatureOutcome(any(), anyLong(), any())).thenReturn(SolanaSignatureOutcome.Expired(2))
        val row = f.historyRow(original)
        whenever(f.operations.getOperation(original.transactionId)).thenReturn(row)
        val result = f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), true)
        assertTrue(result.notSent); assertFalse(result.unverified); assertTrue(result.expired)
        assertNull(f.journal.read(f.scope))
        assertNull(f.recovery.peek(f.chain.id, 1))
        // The row is closed before the record is removed, so a stop in between leaves the record to check again.
        val order = inOrder(f.operations, f.preferences)
        order.verify(f.operations).insert(row.copy(status = OperationLocal.Status.FAILED))
        order.verify(f.preferences).replaceStringsDurably(eq(emptyMap()), anySet())
        verify(f.solana, never()).sendRawTransaction(any(), any(), any())
        // No record is left, so the explorer is not offered for a payment that provably never left.
        assertTrue(runCatching { f.recovery.explorerChain(result) }.exceptionOrNull() is NativeSendException)
    }

    @Test fun `an expiry that only one host proved keeps the payment and shows it as pending until a second one does`() = runTest {
        val f = Fixture(true); f.initialize(); val original = f.journal.retain(f.scope, f.payment())
        whenever(f.solana.signatureOutcome(any(), anyLong(), any())).thenReturn(SolanaSignatureOutcome.Expired(1))
        whenever(f.operations.getOperation(original.transactionId)).thenReturn(f.historyRow(original))
        for (retry in listOf(false, true)) {
            val result = f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), retry)
            // One node's empty lookup may come from a backend missing that slot. The dialog says that the payment may
            // have landed (send_pending_expired) and offers another check, not a new payment and not the same bytes.
            assertEquals(PendingWalletSend.State.Pending, result.state)
            assertTrue(result.expired); assertFalse(result.notSent); assertFalse(result.unverified)
            assertEquals(original, f.journal.read(f.scope))
            assertEquals(f.chain.id, f.recovery.explorerChain(result).id)
        }
        verify(f.operations, never()).insert(any<OperationLocal>())
        verify(f.solana, never()).sendRawTransaction(any(), any(), any())
        // The second host's answer releases it.
        whenever(f.solana.signatureOutcome(any(), anyLong(), any())).thenReturn(SolanaSignatureOutcome.Expired(2))
        assertTrue(f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), false).notSent)
        assertNull(f.journal.read(f.scope))
    }

    @Test fun `an expiry seen more than six hours after signing releases the payment as unverified`() = runTest {
        val f = Fixture(true); f.initialize()
        val old = f.payment().copy(createdAtMillis = f.signedAt - NativeSendExecutor.VERIFIABLE_FOR_MILLIS - 60_000)
        val original = f.journal.retain(f.scope, old)
        // Even two proving endpoints cannot show that nothing left the wallet this long after signing.
        whenever(f.solana.signatureOutcome(any(), anyLong(), any())).thenReturn(SolanaSignatureOutcome.Expired(2))
        val row = f.historyRow(original)
        whenever(f.operations.getOperation(original.transactionId)).thenReturn(row)
        val result = f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), false)
        // The node may simply no longer keep the payment's history, so nothing is said about what left the wallet.
        assertTrue(result.unverified); assertFalse(result.notSent); assertTrue(result.expired)
        // The dialog may be gone before it said so: only then the record goes.
        assertEquals(original, f.journal.read(f.scope))
        UserScreen.showsOutcome(original.transactionId)
        assertNull(f.journal.read(f.scope))
        val order = inOrder(f.operations, f.preferences)
        order.verify(f.operations).insert(row.copy(status = OperationLocal.Status.UNKNOWN))
        order.verify(f.preferences).replaceStringsDurably(eq(emptyMap()), anySet())
        verify(f.operations, never()).insert(row.copy(status = OperationLocal.Status.FAILED))
        verify(f.solana, never()).sendRawTransaction(any(), any(), any())
        // The message asks the user to check the explorer, which still opens for this wallet and network only.
        assertEquals(f.chain.id, f.recovery.explorerChain(result).id)
        whenever(f.accounts.getSelectedMetaAccount()).thenReturn(f.wallet.copy(id = 2))
        assertTrue(runCatching { f.recovery.explorerChain(result) }.exceptionOrNull() is NativeSendException)
    }

    @Test fun `a status check that found the payment confirmed or unverifiable does not hide it from the next payment`() = runTest {
        for ((solana, unverified) in listOf(false to false, true to false, true to true)) {
            UserScreen.restarts()
            val f = Fixture(solana); f.initialize()
            val first = f.journal.retain(f.scope, if (unverified) {
                f.payment().copy(createdAtMillis = f.signedAt - NativeSendExecutor.VERIFIABLE_FOR_MILLIS - 60_000)
            } else f.payment())
            whenever(f.solana.signatureOutcome(any(), anyLong(), any())).thenReturn(
                if (unverified) SolanaSignatureOutcome.Expired(2)
                else SolanaSignatureOutcome.Seen(SolanaRpcSignatureStatus(10, "finalized", null, null)))
            whenever(f.bitcoin.lookUpTransaction(any(), any(), any())).thenReturn(BitcoinTransactionLook(BitcoinEsploraTxStatus(true)))
            val checked = f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, 1)), false)
            assertEquals(unverified, checked.unverified)
            // The dialog was closed before it showed that.
            UserScreen.restarts()

            val binding = NativeSendBinding(1, f.chain.id, "asset", null, 8, requireNotNull(first.reviewed).sender, "recipient", "50000", false)
            val next = first.copy(quoteId = "22222222-2222-4222-8222-222222222222", fingerprint = binding.fingerprint,
                transactionId = if (solana) "1".repeat(63) + "9" else "c".repeat(64), createdAtMillis = f.signedAt)
            suspend fun send() = NativeSendExecutor(f.journal).execute(binding, next.quoteId, next.kind, {}, { next }, {}, { payment ->
                if (unverified && payment.transactionId == first.transactionId) {
                    throw NativeSendNeverLandedException(NativeSendNeverLandedException.Reason.EXPIRED, corroborated = true)
                } else null
            })
            val stop = runCatching { send() }.exceptionOrNull()
            if (unverified) assertEquals(NativeSendException.Code.PRIOR_PAYMENT_UNVERIFIED, (stop as NativeSendException).code)
            else assertEquals(first.transactionId, (stop as PriorSendWentThrough).transactionHash)
            UserScreen.showsOutcome(first.transactionId)
            assertEquals(next.transactionId, send())
        }
    }

    @Test fun `Solana alias network replacement cannot query or retry the retained payment`() = runTest {
        val f = Fixture(true, true); f.initialize(); f.journal.retain(f.scope, f.payment())
        val handle = requireNotNull(f.recovery.peek(f.chain.id, 1)); val durable = f.values.toMap()
        f.currentChain = f.chain.copy(isTestNet = true)
        val failure = runCatching { f.recovery.refresh(handle, true) }.exceptionOrNull()
        assertTrue("same-id alias replacement must reject old recovery", failure is NativeSendException)
        assertEquals(durable, f.values)
        verify(f.solana, never()).signatureStatus(any(), any())
        verify(f.solana, never()).sendRawTransaction(any(), any(), any())
    }

    @Test fun `Solana registry replacement during held status cannot settle the old payment`() = runTest {
        val f = Fixture(true, true); f.initialize(); f.journal.retain(f.scope, f.payment())
        val entered = CompletableDeferred<Unit>(); val reply = CompletableDeferred<SolanaRpcSignatureStatus?>()
        val client = object : SolanaRpcClient by f.solana {
            override fun withGenesisHash(expectedGenesisHash: String): SolanaRpcClient = this
            override fun withEndpoints(rpcUrls: List<String>): SolanaRpcClient = this
            override suspend fun signatureStatus(signature: String, rpcUrl: String?): SolanaRpcSignatureStatus? {
                entered.complete(Unit); return reply.await()
            }
            override suspend fun signatureOutcome(signature: String, lastValidBlockHeight: Long, rpcUrl: String?): SolanaSignatureOutcome =
                signatureStatus(signature, rpcUrl)?.let { SolanaSignatureOutcome.Seen(it) } ?: SolanaSignatureOutcome.Unknown
        }
        val recovery = NativeSendRecovery(f.accounts, f.registry, f.bitcoin, client, f.preferences, f.operations, SendPausePolicy.Unrestricted)
        val handle = requireNotNull(recovery.peek(f.chain.id, 1)); val durable = f.values.toMap()
        val work = async { runCatching { recovery.refresh(handle, false) } }
        entered.await(); f.currentChain = f.chain.copy(isTestNet = true)
        reply.complete(SolanaRpcSignatureStatus(slot = 1, confirmations = null, errorJson = null, confirmationStatus = "finalized"))
        assertTrue("late result cannot settle after registry identity replacement", work.await().exceptionOrNull() is NativeSendException)
        assertEquals(durable, f.values)
    }

    @Test fun `legacy Solana journals stay visible byte preserved and cannot infer network or explorer`() = runTest {
        for (version in listOf("1", "2")) {
            val f = Fixture(true, true); f.initialize(); f.journal.retain(f.scope, f.payment())
            val key = f.values.keys.single(); val fields = f.values.getValue(key).split('\n')
            f.values[key] = (listOf(version) + fields.drop(1).take(11) + if (version == "2") fields.drop(14) else emptyList()).joinToString("\n")
            val durable = f.values.toMap(); val handle = requireNotNull(f.recovery.peek(f.chain.id, 1))
            assertFalse(handle.networkAvailable)
            assertEquals("1".repeat(64), handle.transactionId)
            assertTrue(runCatching { f.recovery.refresh(handle, false) }.exceptionOrNull() is NativeSendException)
            assertTrue(runCatching { f.recovery.refresh(handle, true) }.exceptionOrNull() is NativeSendException)
            assertTrue(runCatching { f.recovery.explorerChain(handle) }.exceptionOrNull() is NativeSendException)
            assertEquals(durable, f.values); verifyNoInteractions(f.solana)
        }
    }

    @Test fun `same genesis provider change permits recovery and verified explorer while changed genesis does not`() = runTest {
        val f = Fixture(true, true); f.initialize(); f.journal.retain(f.scope, f.payment())
        val handle = requireNotNull(f.recovery.peek(f.chain.id, 1))
        assertTrue(handle.networkAvailable)
        f.currentChain = f.chain.copy(name = "Updated provider catalog")
        assertEquals(PendingWalletSend.State.Pending, f.recovery.refresh(handle, false).state)
        assertEquals(f.currentChain, f.recovery.explorerChain(handle))
        f.currentChain = f.chain.copy(isTestNet = true)
        assertFalse(requireNotNull(f.recovery.peek(f.chain.id, 1)).networkAvailable)
        assertTrue(runCatching { f.recovery.explorerChain(handle) }.exceptionOrNull() is NativeSendException)
    }

    @Test fun `explicit execution genesis survives recovery without replacing registry identity`() = runTest {
        val f = Fixture(true, true); f.initialize()
        val privateGenesis = "EdP1HZdRNKaMDpiNM4suXQb4RsGZK5sCeZoPQYoJvRTL"
        val payment = f.payment().copy(solanaNetwork = f.payment().solanaNetwork!!.copy(executionGenesisHash = privateGenesis))
        f.journal.retain(f.scope, payment)
        val handle = requireNotNull(f.recovery.peek(f.chain.id, 1))
        assertTrue(handle.networkAvailable)
        f.recovery.refresh(handle, false)
        verify(f.solana).withGenesisHash(privateGenesis)
        assertTrue(runCatching { f.recovery.explorerChain(handle) }.exceptionOrNull() is NativeSendException)
        assertEquals(payment, f.journal.read(f.scope))
    }

    @Test fun `registry replacement during held expiry read prevents retry without changing bytes`() = runTest {
        val f = Fixture(true, true); f.initialize(); f.journal.retain(f.scope, f.payment())
        val entered = CompletableDeferred<Unit>(); val reply = CompletableDeferred<Long>()
        val client = object : SolanaRpcClient by f.solana {
            override fun withGenesisHash(expectedGenesisHash: String): SolanaRpcClient = this
            override fun withEndpoints(rpcUrls: List<String>): SolanaRpcClient = this
            override suspend fun blockHeight(commitment: SolanaRpcCommitment, rpcUrl: String?): Long {
                entered.complete(Unit); return reply.await()
            }
        }
        val recovery = NativeSendRecovery(f.accounts, f.registry, f.bitcoin, client, f.preferences, f.operations, SendPausePolicy.Unrestricted)
        val handle = requireNotNull(recovery.peek(f.chain.id, 1)); val durable = f.values.toMap()
        val work = async { runCatching { recovery.refresh(handle, true) } }
        entered.await(); f.currentChain = f.chain.copy(isTestNet = true); reply.complete(1)
        assertTrue(work.await().exceptionOrNull() is NativeSendException)
        verify(f.solana, never()).sendRawTransaction(any(), any(), any()); assertEquals(durable, f.values)
    }

    @Test fun `another wallet's pending payment from the same account is shown and settled where it was recorded`() = runTest {
        for (solana in listOf(false, true)) {
            val f = Fixture(solana); f.initialize(); val original = f.journal.retain(f.scope, f.payment())
            val record = f.values.toMap()
            whenever(f.accounts.getSelectedMetaAccount()).thenReturn(f.wallet.copy(id = 2))
            val handle = requireNotNull(f.recovery.peek(f.chain.id, 2))
            assertEquals(original.transactionId, handle.transactionId); assertEquals(2L, handle.walletId)
            assertEquals(PendingWalletSend.State.Pending, f.recovery.refresh(handle, false).state)
            assertEquals(f.chain.id, f.recovery.explorerChain(handle).id)
            assertEquals(record, f.values)
            if (solana) whenever(f.solana.signatureOutcome(any(), anyLong(), any())).thenReturn(
                SolanaSignatureOutcome.Seen(SolanaRpcSignatureStatus(10, "finalized", null, null)))
            else whenever(f.bitcoin.lookUpTransaction(any(), any(), any())).thenReturn(BitcoinTransactionLook(BitcoinEsploraTxStatus(true)))
            val settled = f.recovery.refresh(handle, false)
            assertEquals(PendingWalletSend.State.Confirmed, settled.state)
            assertEquals(f.chain.id, f.recovery.explorerChain(settled).id)
            assertEquals(original.copy(state = PendingWalletSend.State.Confirmed), f.journal.read(f.scope))
            UserScreen.showsOutcome(original.transactionId)
            assertEquals(original.copy(state = PendingWalletSend.State.Confirmed), f.journal.read(f.scope))
            // Once settled it is only the recording wallet's last payment.
            assertNull(f.recovery.peek(f.chain.id, 2))
            whenever(f.accounts.getSelectedMetaAccount()).thenReturn(f.wallet)
            assertEquals(original.transactionId, f.recovery.peek(f.chain.id, 1)?.transactionId)
        }
    }

    @Test fun `Bitcoin payment whose coin a confirmed transaction spent is released and its history row closed`() = runTest {
        val coin = "22".repeat(32); val other = "33".repeat(32)
        for (viewer in listOf(1L, 2L)) {
            val services = EsploraServices()
            val f = Fixture(client = services.client); f.initialize()
            // One input, coin:1, and one output.
            val original = f.journal.retain(f.scope, f.payment().copy(signedPayload = "0200000001" + coin + "01000000" + "00" + "fdffffff" + "01" + "00".repeat(9) + "00000000"))
            val row = f.historyRow(original).copy(address = MAINNET_ADDRESS)
            whenever(f.operations.getOperation(original.transactionId)).thenReturn(row)
            whenever(f.accounts.getSelectedMetaAccount()).thenReturn(f.wallet.copy(id = viewer))
            val handle = requireNotNull(f.recovery.peek(f.chain.id, viewer))
            // A competing transaction that is only in the mempool can still lose.
            services.spend(coin, 1, by = other, confirmed = false)
            val waiting = f.recovery.refresh(handle, retry = false)
            assertEquals(PendingWalletSend.State.Pending, waiting.state); assertFalse(waiting.notSent || waiting.expired)
            assertEquals(original, f.journal.read(f.scope)); verify(f.operations, never()).insert(any<OperationLocal>())
            services.spend(coin, 1, by = other, confirmed = true)
            val released = f.recovery.refresh(handle, retry = true)
            assertTrue(released.notSent); assertFalse(released.unverified)
            assertNull(f.journal.read(f.scope)); assertNull(f.recovery.peek(f.chain.id, viewer)); assertEquals(emptyList<Any>(), services.broadcasts)
            verify(f.operations).insert(row.copy(status = OperationLocal.Status.FAILED))
        }
    }

    @Test fun `a Bitcoin payment that no service has is offered again or checked only until it is old and then becomes a dropped one`() = runTest {
        val coin = "22".repeat(32)
        for (viewer in listOf(1L, 2L)) {
            val services = EsploraServices()
            val f = Fixture(client = services.client); f.initialize()
            val bytes = "0200000001" + coin + "01000000" + "00" + "fdffffff" + "01" + "00".repeat(9) + "00000000"
            val young = f.payment().copy(signedPayload = bytes, createdAtMillis = f.signedAt - NativeSendExecutor.UNLISTED_HOLD_MILLIS + 60_000)
            val account = WalletSendAccount(f.chain.id, MAINNET_ADDRESS)
            f.journal.retain(f.scope, young)
            whenever(f.accounts.getSelectedMetaAccount()).thenReturn(f.wallet.copy(id = viewer))
            // The time of an offer is written down before the bytes leave.
            services.onBroadcast = { assertTrue(f.journal.lastOffered(young) >= f.signedAt); EsploraServices.REFUSED }
            for (retry in listOf(false, true)) {
                val waiting = f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, viewer)), retry)
                assertEquals(PendingWalletSend.State.Pending, waiting.state); assertFalse(waiting.unverified)
            }
            assertEquals(listOf(bytes), services.broadcasts.map { it.second }.distinct())
            services.broadcasts.clear()

            f.journal.discard(young)
            val old = f.journal.retain(f.scope, young.copy(transactionId = "e".repeat(64), createdAtMillis = f.signedAt - NativeSendExecutor.UNLISTED_HOLD_MILLIS))
            val row = f.historyRow(old).copy(address = MAINNET_ADDRESS)
            whenever(f.operations.getOperation(old.transactionId)).thenReturn(row)
            val dropped = f.recovery.refresh(requireNotNull(f.recovery.peek(f.chain.id, viewer)), retry = true)
            assertTrue(dropped.unverified); assertFalse(dropped.notSent); assertEquals(emptyList<Any>(), services.broadcasts)
            verify(f.operations).insert(row.copy(status = OperationLocal.Status.UNKNOWN))
            // The dialog may be gone before it said so: the payment still holds the account.
            assertEquals(old, f.journal.read(f.scope)); assertEquals(emptyList<Any>(), f.journal.dropped(account))
            assertEquals(f.chain.id, f.recovery.explorerChain(dropped).id)
            UserScreen.showsOutcome(old.transactionId)
            assertNull(f.journal.read(f.scope)); assertNull(f.recovery.peek(f.chain.id, viewer))
            assertEquals(listOf(DroppedBitcoinSend(old.transactionId, setOf(BitcoinCoin(coin, 1)))), f.journal.dropped(account))
            assertFalse(f.values.values.any { bytes in it })
        }
    }

    @Test fun `a wallet's own pending payment is shown first and another account's never`() = runTest {
        val f = Fixture(); f.initialize(); val first = f.journal.retain(f.scope, f.payment())
        val scope = "2:${f.chain.id.length}:${f.chain.id}"
        val own = f.payment().copy(scopeHash = WalletSendJournal.scopeHash(scope), transactionId = "c".repeat(64))
        whenever(f.accounts.getSelectedMetaAccount()).thenReturn(f.wallet.copy(id = 2))
        f.journal.retain(scope, own)
        assertEquals(own.transactionId, f.recovery.peek(f.chain.id, 2)?.transactionId)
        // Its own settled payment gives way to the pending one that holds the account.
        val ownKey = f.values.keys.single { it.endsWith(own.scopeHash) }
        f.values[ownKey] = f.values.getValue(ownKey).replace("\nPending\n", "\nConfirmed\n")
        assertEquals(first.transactionId, f.recovery.peek(f.chain.id, 2)?.transactionId)
        // The same record under another sender is another account's.
        f.values.keys.removeAll { it.endsWith(first.scopeHash) }
        f.journal.retain(f.scope, f.payment().let { it.copy(reviewed = it.reviewed!!.copy(sender = MAINNET_RECIPIENT)) })
        assertEquals(own.transactionId, f.recovery.peek(f.chain.id, 2)?.transactionId)
    }

    private class Fixture(val isSolana: Boolean = false, alias: Boolean = false, client: BitcoinIndexerClient? = null) {
        val chain = (if (isSolana) solanaChain() else bitcoinChain()).let { original ->
            if (alias) original.copy(id = "solana-audit-alias", assets = original.assets.map { it.copy(chainId = "solana-audit-alias") }) else original
        }
        var currentChain = chain
        val wallet = if (isSolana) solanaMetaAccount(chain) else bitcoinMetaAccount(chain)
        val scope = "1:${chain.id.length}:${chain.id}"
        val values = mutableMapOf<String, String>()
        val preferences = mock(Preferences::class.java).also { p ->
            whenever(p.getString(anyString())).thenAnswer { values[it.getArgument<String>(0)] }
            whenever(p.replaceStringsDurably(anyMap(), anySet())).thenAnswer {
                values.putAll(it.getArgument<Map<String, String>>(0)); it.getArgument<Set<String>>(1).forEach(values::remove); true
            }
            doAnswer { call ->
                values.keys.filter { key -> call.getArgument<Set<String>>(0).any(key::startsWith) }.forEach(call.getArgument<(String) -> Unit>(2))
            }.`when`(p).forEachKeyWithPrefixes(anySet(), anyInt(), any())
        }
        val accounts = mock(AccountRepository::class.java)
        val registry = mock(ChainRegistry::class.java)
        val bitcoin = mock(BitcoinIndexerClient::class.java)
        val solana = mock(SolanaRpcClient::class.java)
        val operations = mock(OperationDao::class.java)
        val journal = WalletSendJournal(preferences)
        val recovery = NativeSendRecovery(accounts, registry, client ?: bitcoin, solana, preferences, operations, SendPausePolicy.Unrestricted)
        val signedAt = System.currentTimeMillis()
        fun historyRow(payment: PendingWalletSend) = OperationLocal.manualTransfer(hash = payment.transactionId, address = SOLANA_ADDRESS,
            chainAssetId = "SOL", chainId = chain.id, amount = java.math.BigInteger.ONE, senderAddress = SOLANA_ADDRESS,
            receiverAddress = SOLANA_RECIPIENT, fee = null, status = OperationLocal.Status.PENDING, source = OperationLocal.Source.APP)
        suspend fun initialize() {
            whenever(accounts.getSelectedMetaAccount()).thenReturn(wallet)
            whenever(registry.getChain(chain.id)).thenAnswer { currentChain }
            whenever(bitcoin.broadcastTransaction(any(), any(), any())).thenReturn("a".repeat(64))
            whenever(solana.withGenesisHash(any())).thenReturn(solana)
            whenever(solana.withEndpoints(any())).thenReturn(solana)
            whenever(solana.signatureOutcome(any(), anyLong(), any())).thenReturn(SolanaSignatureOutcome.Unknown)
        }
        fun payment() = PendingWalletSend(WalletSendJournal.scopeHash(scope), "11111111-1111-4111-8111-111111111111", "b".repeat(64),
            if (isSolana) PendingWalletSend.Kind.Solana else PendingWalletSend.Kind.Bitcoin,
            if (isSolana) "1".repeat(64) else "a".repeat(64), if (isSolana) "AQID" else "00aa", "282", "0",
            if (isSolana) 100 else null, signedAt, reviewed = ReviewedWalletSend(chain.id, chain.name, if (isSolana) "SOL" else "BTC", null,
                if (isSolana) "SOL" else "BTC", if (isSolana) 9 else 8, if (isSolana) SOLANA_ADDRESS else MAINNET_ADDRESS,
                if (isSolana) SOLANA_RECIPIENT else MAINNET_RECIPIENT, "50000"),
            solanaNetwork = if (isSolana) SolanaSendNetworkIdentity(
                jp.co.soramitsu.common.model.UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH,
                jp.co.soramitsu.common.model.UniversalWalletRegistry.SOLANA_MAINNET_GENESIS_HASH) else null)
    }
}
