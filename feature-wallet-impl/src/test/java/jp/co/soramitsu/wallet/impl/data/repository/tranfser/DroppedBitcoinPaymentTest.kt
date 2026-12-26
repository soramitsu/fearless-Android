package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import java.math.BigDecimal
import java.net.SocketTimeoutException
import java.util.UUID
import jp.co.soramitsu.account.api.domain.interfaces.AccountRepository
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinCoin
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendPlannerException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSelectionException
import jp.co.soramitsu.common.data.network.bitcoin.signedInputs
import jp.co.soramitsu.common.data.network.send.WalletSendJournal
import jp.co.soramitsu.common.data.secrets.v3.SubstrateSecrets
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.submission.PriorSendWentThrough
import jp.co.soramitsu.common.submission.sendGateMessage
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.encrypt.mnemonic.MnemonicCreator
import jp.co.soramitsu.testshared.InMemoryKeyringPreferences
import jp.co.soramitsu.testshared.submission.UserScreen
import jp.co.soramitsu.testshared.submission.submissionMessages
import jp.co.soramitsu.testshared.whenever
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.MAINNET_ADDRESS
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.MAINNET_RECIPIENT
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.MNEMONIC
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.bitcoinChain
import jp.co.soramitsu.wallet.impl.data.repository.tranfser.BitcoinTransferServiceProviderTest.Companion.bitcoinMetaAccount
import jp.co.soramitsu.wallet.impl.domain.SendPausePolicy
import jp.co.soramitsu.wallet.impl.domain.model.Transfer
import jp.co.soramitsu.wallet.impl.presentation.send.NativeSendError
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.mock

/**
 * A Bitcoin payment that went out, that every service dropped for its low fee and whose coins nothing spends. It must
 * not hold its account for good, and it can still be mined, so only a payment that excludes it may go out instead.
 */
class DroppedBitcoinPaymentTest {
    @Before
    fun start() = UserScreen.restarts()

    @Test
    fun `a payment that every service dropped is told once and the next one spends its coin`() = runTest {
        for (wallet in listOf(1L, 2L)) {
            UserScreen.restarts()
            val account = Account(SMALL)
            val lost = account.wallet(1).loses("0.0005")
            account.receives(LARGE)
            val again = account.wallet(wallet)

            account.later = DAY - MINUTE
            assertEquals("PAYMENT_PENDING", again.pay("0.0004").code)
            account.later = DAY
            repeat(2) {
                val stop = again.pay("0.0004")
                assertEquals("PRIOR_PAYMENT_DROPPED", stop.code)
                assertEquals(lost, (stop.exceptionOrNull() as NativeSendException).transactionId)
                UserScreen.restarts()
            }
            assertEquals(listOf(lost), account.offered)
            assertTrue(account.stores(account.bytesOf(lost)))

            account.showsStop(again.pay("0.0004"))
            val sent = again.pay("0.0004").getOrThrow()
            assertEquals(listOf(lost, sent), account.offered)
            // Without the dropped payment the larger coin alone would pay for it.
            assertEquals(listOf(SMALL.coin), account.inputsOf(sent))
            assertFalse("the bytes of the dropped payment are gone", account.stores(account.bytesOf(lost)))
        }
    }

    @Test
    fun `a payment of everything spends the coin too, and without that coin nothing is reviewed or signed`() = runTest {
        val account = Account(SMALL)
        val wallet = account.wallet(1)
        val lost = wallet.loses("0.0005")
        account.receives(LARGE)
        account.drops(wallet)

        // Another device spent it, and that transaction waits in the mempool: no service offers the coin.
        account.services.spend(SMALL.txid, SMALL.vout, by = OTHER, confirmed = false)
        for (amount in listOf("0.0004", null)) {
            val refused = wallet.pay(amount).exceptionOrNull() as BitcoinUtxoSelectionException
            assertEquals("REQUIRED_COIN_UNAVAILABLE", refused.code.name)
        }
        assertEquals(listOf(lost), account.offered)

        account.services.found.clear()
        val sent = wallet.pay(null).getOrThrow()
        assertEquals(setOf(SMALL.coin, LARGE.coin), account.inputsOf(sent).toSet())
    }

    @Test
    fun `a payment reviewed before the other one was dropped is reviewed again`() = runTest {
        val account = Account(SMALL)
        val wallet = account.wallet(1)
        val lost = wallet.loses("0.0005")
        account.receives(LARGE)
        val review = wallet.review("0.0004")
        account.drops(wallet)

        val refused = wallet.confirm(review).exceptionOrNull() as BitcoinSendPlannerException
        assertEquals("REVIEWED_INPUT_CHANGED", refused.code.name)
        assertEquals(listOf(lost), account.offered)
        assertEquals(listOf(SMALL.coin), account.inputsOf(wallet.pay("0.0004").getOrThrow()))
    }

    @Test
    fun `a dropped payment that a block has after all is told and then asks for nothing`() = runTest {
        for (wallet in listOf(1L, 2L)) {
            UserScreen.restarts()
            val account = Account(SMALL)
            val lost = account.wallet(1).loses("0.0005")
            account.receives(LARGE)
            account.drops(account.wallet(1))
            account.services.mine(lost, account.inputsOf(lost))

            val again = account.wallet(wallet)
            repeat(2) {
                assertEquals(lost, (again.pay("0.0004").exceptionOrNull() as PriorSendWentThrough).transactionHash)
                UserScreen.restarts()
            }
            UserScreen.shows(resources.sendGateMessage(requireNotNull(again.pay("0.0004").exceptionOrNull())))
            assertEquals(listOf(LARGE.coin), account.inputsOf(again.pay("0.0004").getOrThrow()))
        }
    }

    @Test
    fun `a dropped payment whose coin another transaction spent in a block asks for nothing`() = runTest {
        val account = Account(SMALL)
        val wallet = account.wallet(1)
        wallet.loses("0.0005")
        account.receives(LARGE)
        account.drops(wallet)
        account.services.spend(SMALL.txid, SMALL.vout, by = OTHER, confirmed = true)
        assertEquals(listOf(LARGE.coin), account.inputsOf(wallet.pay("0.0004").getOrThrow()))
    }

    @Test
    fun `every later payment excludes every dropped one, whatever became of those between them`() = runTest {
        val account = Account(SMALL, MIDDLE)
        val wallet = account.wallet(1)
        val first = wallet.loses("0.0018")
        assertEquals(setOf(SMALL.coin, MIDDLE.coin), account.inputsOf(first).toSet())
        account.receives(LARGE)
        account.drops(wallet)

        // A service that kept the dropped payment unseen asks for a higher fee. Everything stays as it was.
        account.services.onBroadcast = { 400 to "sendrawtransaction RPC error: insufficient fee, rejecting replacement" }
        assertEquals("PAYMENT_REFUSED", wallet.pay("0.0051").code)

        val second = wallet.loses("0.005")
        account.drops(wallet)
        // The coin that both spent is not offered now. The next payment takes one of each.
        val shared = account.inputsOf(second).toSet().intersect(account.inputsOf(first).toSet()).single()
        account.services.spend(shared.txid, shared.vout, by = OTHER, confirmed = false)
        val third = wallet.pay("0.0004").getOrThrow()
        assertEquals(2, account.inputsOf(third).size)

        val signed = account.offered.distinct().map { account.inputsOf(it).toSet() }
        assertEquals(4, signed.size)
        for (one in signed) for (another in signed) assertTrue(one.intersect(another).isNotEmpty())
    }

    @Test
    fun `a payment that a service has, or that no service can tell about, holds its account`() = runTest {
        val cases = listOf<Triple<String, (String, String) -> Pair<Int, String>?, Long?>>(
            // One service still has it in its mempool.
            Triple("listed", { host, _ -> (200 to listed).takeIf { host == ALTERNATE } }, null),
            Triple("no answer at all", { _, _ -> 503 to "" }, null),
            // One gives no answer, or one that says something else: only the age at which every mempool forgets it counts.
            Triple("one is down", { host, _ -> (503 to "").takeIf { host == ALTERNATE } }, 14 * DAY),
            Triple("one is no Bitcoin service", { host, _ -> (404 to "<html>Not Found</html>").takeIf { host == ALTERNATE } }, 14 * DAY))
        for ((name, answer, ends) in cases) {
            UserScreen.restarts()
            val account = Account(SMALL)
            val wallet = account.wallet(1)
            val lost = wallet.loses("0.0005")
            listed = """{"txid":"$lost","status":{"confirmed":false}}"""
            val review = wallet.review("0.0004")
            account.services.onRead = { host, path -> if (path == "/tx/$lost") answer(host, path) else null }
            for (age in listOf(DAY, 14 * DAY - MINUTE, 14 * DAY, 100 * DAY)) {
                account.later = age
                assertEquals("$name after $age", if (ends != null && age >= ends) "PRIOR_PAYMENT_DROPPED" else "PAYMENT_PENDING", wallet.confirm(review).code)
            }
        }
        // Every service says that it does not have the payment, but not whether a block has another one that spent its coin.
        val account = Account(SMALL)
        val wallet = account.wallet(1)
        wallet.loses("0.0005")
        val review = wallet.review("0.0004")
        account.services.onRead = { _, path -> (503 to "").takeIf { "/outspend/" in path } }
        account.later = 100 * DAY
        assertEquals("PAYMENT_PENDING", wallet.confirm(review).code)
    }

    @Test
    fun `offering the same payment again starts the time anew and a wrong clock ends it`() = runTest {
        val account = Account(SMALL)
        val wallet = account.wallet(1)
        val review = wallet.review("0.0005")
        val lost = wallet.confirm(review).getOrThrow()
        account.later = DAY - MINUTE
        assertEquals(lost, wallet.confirm(review).getOrThrow())
        assertEquals(listOf(lost, lost), account.offered)

        account.later = DAY + MINUTE
        assertEquals("PAYMENT_PENDING", wallet.pay("0.0004").code)
        // The time of the offer cannot be written down: the payment is not offered, or it would look older than it is.
        account.full = true
        assertEquals(lost, wallet.confirm(review).getOrThrow())
        assertEquals(listOf(lost, lost), account.offered)
        account.full = false

        for (clock in listOf(2 * DAY, -2 * DAY)) {
            account.later = clock
            assertEquals("PRIOR_PAYMENT_DROPPED", wallet.pay("0.0004").code)
            assertEquals("PAYMENT_DROPPED", wallet.confirm(review).code)
        }
        assertEquals(listOf(lost, lost), account.offered)
    }

    /** One Bitcoin account, whatever wallets have it, and the services as the production client reaches them. */
    private class Account(vararg coins: EsploraServices.Coin) {
        val services = EsploraServices().apply {
            this.coins += coins
            onBroadcast = { throw SocketTimeoutException("timeout") }
        }

        /** How far the phone's clock has moved on. */
        var later = 0L
        var full = false
        private val store = InMemoryKeyringPreferences()
        private val journal = WalletSendJournal(object : Preferences by store {
            override fun replaceStringsDurably(valuesToPut: Map<String, String>, keysToRemove: Set<String>) =
                !full && store.replaceStringsDurably(valuesToPut, keysToRemove)
        })

        /** The payments whose bytes reached a service, in order. */
        val offered get() = services.broadcasts.filter { it.first == FIRST }.map { (_, bytes) -> txidOf.getValue(bytes) }
        private val txidOf = mutableMapOf<String, String>()

        fun bytesOf(txid: String) = txidOf.entries.first { it.value == txid }.key
        fun inputsOf(txid: String): List<BitcoinCoin> = signedInputs(bytesOf(txid))
        fun stores(bytes: String): Boolean {
            var found = false
            store.forEachKeyWithPrefixes(setOf(""), Int.MAX_VALUE) { if (bytes in store.getString(it).orEmpty()) found = true }
            return found
        }

        fun receives(coin: EsploraServices.Coin) { services.coins += coin }

        suspend fun showsStop(stop: Result<String>) =
            UserScreen.shows(NativeSendError.display(requireNotNull(stop.exceptionOrNull()), errorTexts).message)

        /** A day later the next payment says that nobody has the last one, on a screen. */
        suspend fun drops(wallet: Wallet) {
            later += DAY
            val stop = wallet.pay("0.0004")
            assertEquals("PRIOR_PAYMENT_DROPPED", stop.code)
            showsStop(stop)
            services.onBroadcast = { 200 to txidOf.getValue(services.broadcasts.last().second) }
        }

        fun wallet(id: Long) = Wallet(id)

        inner class Wallet(id: Long) {
            private val chain = bitcoinChain()
            private val executor = NativeSendExecutor(journal, nowMillis = { System.currentTimeMillis() + later })
            private val service = BitcoinTransferService(chain, repository(id), services.client, NativeSendQuoteStore(), executor, SendPausePolicy.Unrestricted)

            private fun repository(id: Long) = mock(AccountRepository::class.java).also { accounts ->
                runBlocking {
                    whenever(accounts.getSelectedMetaAccount()).thenReturn(bitcoinMetaAccount(chain).copy(id = id))
                    whenever(accounts.getSubstrateSecrets(id)).thenReturn(
                        SubstrateSecrets(BaseKeypair(ByteArray(32), ByteArray(32)), entropy = MnemonicCreator.fromWords(MNEMONIC).entropy))
                }
            }

            /** The screen's review of [amount], or of everything. */
            suspend fun review(amount: String?): Transfer {
                val transfer = Transfer(MAINNET_ADDRESS, MAINNET_RECIPIENT, BigDecimal(amount ?: "1"), chain.assets.single(),
                    quoteId = UUID.randomUUID().toString(), sendMax = amount == null)
                val reviewed = if (amount == null) transfer.copy(amount = service.getTransferMaxAmount(transfer)) else transfer
                return reviewed.copy(estimateFee = service.getTransferFee(reviewed))
            }

            suspend fun confirm(review: Transfer): Result<String> {
                val before = services.broadcasts.size
                val previous = services.onBroadcast
                services.onBroadcast = { host ->
                    val bytes = services.broadcasts.last().second
                    txidOf.getOrPut(bytes) {
                        // It was signed at the real time, so the moved clock starts again with it.
                        later = 0
                        requireNotNull(journal.read("${binding.first}:${chain.id.length}:${chain.id}")).transactionId
                    }
                    previous(host)
                }
                return runCatching { service.transfer(review) }.also {
                    services.onBroadcast = previous
                    check(before <= services.broadcasts.size)
                }
            }

            private val binding = id to chain.id

            suspend fun pay(amount: String?): Result<String> = runCatching { review(amount) }.mapCatching { confirm(it).getOrThrow() }

            /** Its bytes went out and the answer was lost; no service has it afterwards. */
            suspend fun loses(amount: String): String {
                services.onBroadcast = { throw SocketTimeoutException("timeout") }
                return pay(amount).getOrThrow()
            }
        }
    }

    private var listed = ""

    private companion object {
        const val MINUTE = 60_000L
        const val DAY = 24 * 60 * MINUTE
        const val FIRST = "blockstream.info"
        const val ALTERNATE = "mempool.space"
        val OTHER = "ee".repeat(32)
        val SMALL = EsploraServices.Coin(MAINNET_ADDRESS, "11".repeat(32), 0, 100_000)
        val MIDDLE = EsploraServices.Coin(MAINNET_ADDRESS, "22".repeat(32), 3, 90_000)
        val LARGE = EsploraServices.Coin(MAINNET_ADDRESS, "33".repeat(32), 1, 900_000)
        val EsploraServices.Coin.coin get() = BitcoinCoin(txid, vout)
        val Result<String>.code get() = (exceptionOrNull() as? NativeSendException)?.code?.name ?: toString()
        val resources = submissionMessages()

        /** Which text belongs to which stop is up to NativeSendPresentationTest. */
        val errorTexts: ResourceManager = mock(ResourceManager::class.java).also { texts ->
            whenever(texts.getString(anyInt())).thenAnswer { "text ${it.arguments.first()}" }
        }
    }
}
