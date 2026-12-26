package jp.co.soramitsu.testshared.submission

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.math.BigInteger
import jp.co.soramitsu.core.extrinsic.AuthorizedExtrinsicBuilder
import jp.co.soramitsu.core.extrinsic.ExtrinsicBuilderFactory
import jp.co.soramitsu.core.extrinsic.keypair_provider.GuardedKeypairProvider
import jp.co.soramitsu.core.extrinsic.keypair_provider.WalletBoundKeypairProvider
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.hash.Hasher.blake2b256
import jp.co.soramitsu.fearless_utils.runtime.RuntimeSnapshot
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.PreparedExtrinsic
import org.junit.Assert.assertEquals

/**
 * A node that pools and executes every extrinsic it is given, for tests that drive an operation of the wallet through
 * the real submission path ([walletExtrinsicService]). Keys and SCALE encoding are fakes: a signed extrinsic is an
 * opaque id the node knows the calls of. Nothing is finalized until [finalize] or [expire]. [runtime] is what the
 * builders show to operations that look at the network's metadata.
 */
class ExtrinsicNode(private val runtime: RuntimeSnapshot? = null) {
    /** What an extrinsic does, as "Module.call" of each call in it. */
    data class Executed(val account: String, val nonce: BigInteger, val hash: String, val calls: List<String>)

    enum class Reply { ACKNOWLEDGED, LOST, NEVER_ARRIVED, NEVER_WRITTEN }

    /** Every extrinsic the node took, in order. Each of them executes. */
    val executed = mutableListOf<Executed>()

    /**
     * What becomes of the next extrinsic. LOST is a timeout after the broadcast: it is pooled all the same.
     * NEVER_ARRIVED is one the wallet wrote but the node did not get; NEVER_WRITTEN fails before the wallet writes it.
     */
    var nextReply = Reply.ACKNOWLEDGED
    var finalizedHead: BigInteger = BigInteger.valueOf(1_000)
        private set
    /** The bytes of extrinsics in finalized blocks, for a search by bytes. */
    val finalizedBytes = mutableSetOf<String>()
    private val finalizedNonces = mutableMapOf<String, BigInteger>()
    private val signed = mutableMapOf<String, Executed>()

    /** The nonce the next extrinsic is signed with: like system_accountNextIndex, it counts the pool. */
    fun nextNonce(account: String): BigInteger =
        maxOf(finalizedNonce(account), executed.filter { it.account == account }.maxOfOrNull { it.nonce + BigInteger.ONE } ?: FIRST_NONCE)

    fun finalizedNonce(account: String): BigInteger = finalizedNonces[account] ?: FIRST_NONCE

    /** Finalizes a block with everything in the pool. */
    fun finalize() {
        finalizedHead += BigInteger.ONE
        executed.map(Executed::account).distinct().forEach { finalizedNonces[it] = nextNonce(it) }
    }

    /** Finalizes a block that uses the nonces of [account] below [next], by extrinsics this node was not asked to take. */
    fun finalizeNonce(account: String, next: BigInteger) {
        finalizedHead += BigInteger.ONE
        finalizedNonces[account] = next
    }

    /** Finalizes [blocks], by default past the era of everything signed so far, without including any of it. */
    fun expire(blocks: Int = PERIOD) {
        finalizedHead += blocks.toBigInteger()
    }

    /** Fails when there is no connection to write the next extrinsic to. */
    fun connect() {
        if (nextReply != Reply.NEVER_WRITTEN) return
        nextReply = Reply.ACKNOWLEDGED
        error(TIMEOUT)
    }

    /** Takes a broadcast extrinsic and answers with its hash. */
    fun receive(extrinsic: String): String {
        val reply = nextReply
        nextReply = Reply.ACKNOWLEDGED
        if (reply == Reply.NEVER_ARRIVED) error(TIMEOUT)
        executed += signed.getValue(extrinsic)
        if (reply == Reply.LOST) error(TIMEOUT)
        return signed.getValue(extrinsic).hash
    }

    /**
     * Confirms [operation] twice, the reply to the first being lost, and checks that one extrinsic with [calls] went
     * out; then that, once the finalized nonce shows it, the operation is reported as sent until a screen showed that,
     * also after the app started again, and that the next confirmation goes out.
     */
    suspend fun assertSentOnceThoughConfirmedTwice(vararg calls: String, operation: suspend () -> Result<String>) {
        nextReply = Reply.LOST
        val first = operation()
        val second = operation()
        assertEquals("calls of the extrinsics sent by two confirmations", listOf(calls.toList()), executed.map(Executed::calls))
        val hash = executed.single().hash
        assertEquals(unconfirmed(hash), first.exceptionOrNull()?.message)
        assertEquals(UNRESOLVED, second.exceptionOrNull()?.message)

        finalize()
        assertEquals(wentThrough(hash), operation().exceptionOrNull()?.message)
        UserScreen.restarts()
        val report = operation().exceptionOrNull()?.message
        assertEquals(wentThrough(hash), report)
        assertEquals(1, executed.size)
        UserScreen.shows(report)
        assertEquals(nextSignedHash(), operation().getOrThrow())
        assertEquals(2, executed.size)
    }

    fun nextSignedHash(): String = hashOf(id(signed.size + 1))

    /** Signs what the operation adds to the builder it gets. */
    val builders: ExtrinsicBuilderFactory = mockk {
        coEvery { createForAuthorizedSubmit(any(), any(), any(), any(), any()) } answers {
            val account = secondArg<ByteArray>().toHexString(withPrefix = false)
            val nonce = nextNonce(account)
            AuthorizedExtrinsicBuilder(builder(account, nonce), ExtrinsicValidity(finalizedHead, PERIOD), nonce)
        }
        coEvery { createForFee(any()) } answers { feeBuilder() }
        coEvery { createForFee(any(), any(), any(), any(), any()) } answers { feeBuilder() }
    }

    val keys: WalletBoundKeypairProvider = mockk {
        coEvery { hasLocalSubstrateKey(any(), any()) } returns true
        coEvery { getAuthorizedKeypairFor(any(), any(), any(), any()) } returns KEY
        every { forWallet(any()) } returns mockk<GuardedKeypairProvider> {
            coEvery { getAuthorizedKeypairFor(any(), any(), any(), any()) } returns KEY
        }
    }

    /** A builder whose signed extrinsic the node will know the calls of. */
    fun builder(account: String, nonce: BigInteger): ExtrinsicBuilder = builder { calls ->
        id(signed.size + 1).also { signed[it] = Executed(account, nonce, hashOf(it), calls) }
    }

    private fun feeBuilder(): ExtrinsicBuilder = builder { "0x00" }

    private fun builder(encode: (List<String>) -> String): ExtrinsicBuilder {
        val calls = mutableListOf<String>()
        val builder = mockk<ExtrinsicBuilder>()
        every { builder.runtime } answers { checkNotNull(this@ExtrinsicNode.runtime) { "The operation needs a runtime" } }
        every { builder.call(any<String>(), any<String>(), any()) } answers {
            calls += "${firstArg<String>()}.${secondArg<String>()}"
            builder
        }
        every { builder.build(any()) } answers { encode(calls.toList()) }
        every { builder.prepareSigning(any()) } returns mockk<PreparedExtrinsic> {
            every { intentBytes() } returns byteArrayOf(9)
            every { sign(any(), any()) } answers { encode(calls.toList()) }
        }
        return builder
    }

    companion object {
        const val UNRESOLVED = "an earlier transaction is unresolved"
        const val SENT = "sent"
        const val PERIOD = 64
        val FEE: BigInteger = BigInteger.TEN
        private const val TIMEOUT = "node timeout"
        private val FIRST_NONCE: BigInteger = BigInteger.valueOf(5)
        private val KEY = BaseKeypair(ByteArray(32), ByteArray(32))

        fun unconfirmed(hash: String) = "not confirmed: $hash"
        fun wentThrough(hash: String) = "went through: $hash"
        fun unverified(hash: String) = "outcome unknown\n\n$hash"
        private fun id(number: Int) = byteArrayOf(4, (number shr 8).toByte(), number.toByte(), 7).toHexString(withPrefix = true)
        private fun hashOf(extrinsic: String) = extrinsic.fromHex().blake2b256().toHexString(withPrefix = true)
    }
}
