package jp.co.soramitsu.tonconnect.impl.presentation.tonsignrequest

import io.mockk.every
import io.mockk.mockk
import jp.co.soramitsu.common.resources.ResourceManager
import jp.co.soramitsu.common.utils.formatSigningTime
import jp.co.soramitsu.feature_tonconnect_impl.R
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.tonconnect.api.model.TonConnectRawMessage
import jp.co.soramitsu.tonconnect.api.model.TonConnectSignRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ton.block.AddrStd
import org.ton.block.Coins
import org.ton.block.MsgAddress
import org.ton.boc.BagOfCells
import org.ton.cell.Cell
import org.ton.cell.buildCell
import org.ton.tlb.storeTlb
import java.math.BigInteger
import java.util.Base64

class TonSwapTestnetSwapTest {
    private val resources = mockk<ResourceManager> {
        every { getString(any()) } answers { firstArg<Int>().toString() }
        every { getString(any(), *anyVararg()) } answers { firstArg<Int>().toString() }
    }
    private val chain = mockk<Chain> {
        every { assets } returns emptyList()
        every { isTestNet } returns true
        every { id } returns "-3"
    }
    private val summaries = TonSignRequestSummaries(resources) { _, _ -> emptyMap() }
    private val deadline = System.currentTimeMillis() / 1000L + 180
    private val key = ByteArray(32) { 3 }
    private val owner = AddrStd.parse("0:978532188bbcee72000b582c584401e3c096cb0f265551954e6be1730fb500e4")
    private val other = AddrStd(0, ByteArray(32) { 1 })
    private val t3 = "0:fec304536b0d85f5a3115414a4850eb0bde3c7388bbbee603e2d74c97b843d55"
    private val usdt = "0:c66dbbb902c74a96ab0540244bca4d6e54ace9dcb34e48f66f6c25bb9827b304"
    private val usdc = "0:c979b705e178f31d746f9b2aba34cbb0c3398311f3b5c9f5d5ffeb6ece432dac"
    private val usdtPool = AddrStd.parse("0:a6f1c2111a9f76bb037ad07714f19e765ad153226c93c6bd4f08bb8e141abd36")
    private val usdcPool = AddrStd.parse("0:6da8ff7bd4dcc6f29a95343edf7ba65b84b1035daf5451dccdb9c2cf3d5e71d6")

    @Test
    fun decodesCapturedTestnetTransfersAtTheirOriginalTime() {
        // The captured Android transfer (chain trace) and Mac request. Only public message bodies.
        val requests = listOf(
            TonConnectSignRequest(
                "0:2dad97df271c3eed90a19965081da99ffa882a6de40a6cb94777e918c7fb5130", 1798339943L,
                listOf(
                    TonConnectRawMessage(
                        "kQDwJaZ7lLBgG-ZUqo5Qu7nbe5oCfh9bGn2FqWZLA4d6516E", 150080871L, null,
                        "te6cckEBAgEArQABsA+KfqXSAACDMHw7w0O5rKAIAU3jhCI1Pu12BvWg7injPOy1oqZE2SeNep4RdxwoNXptAAtrZffJ" +
                        "xw+7ZChmWUIHamf+ogqbeQKbLlHd+kYx/tRMCAhwxTEBAJ9TV1AzMPIw5rMH1ngAW1svvk44fdshQzLKEDtTP/UQVNvI" +
                        "FNlyju/SMY/2omEAC2tl98nHD7tkKGZZQgdqZ/6iCpt5ApsuUd36RjH+1EwACDxUijY="
                    )
                ),
                "-3"
            ),
            TonConnectSignRequest(
                "0:942d3ce281ed1c3e9e269a74418b6fe410821eb0995ff6a2c81228c5389bb240", 1798341464L,
                listOf(
                    TonConnectRawMessage(
                        "kQCovoxhbC6DR9RjGKOGm89_Hf1WDK6XXFh8Z87IOPahief-", 150080871L, null,
                        "te6ccgEBAgEArQABsA+KfqXSAACDMIIsk0O5rKAIAU3jhCI1Pu12BvWg7injPOy1oqZE2SeNep4RdxwoNXptACULTzig" +
                        "e0cPp4mmnRBi2/kEIIesJlf9qLIEijFOJuyQCAhwxTEBAJ9TV1AzMPIw5rMINYgBKFp5xQPaOH08TTTogxbfyCEEPWEy" +
                        "v+1FkCRRinE3ZIEAJQtPOKB7Rw+niaadEGLb+QQgh6wmV/2osgSKMU4m7JAACA=="
                    )
                ),
                "-3"
            )
        )
        for (request in requests) {
            val selectedOwner = requireNotNull(request.from)
            val now = requireNotNull(request.validUntil) - 100L
            val swap = requireNotNull(TonSwapTestnetSwap.decode(request, selectedOwner, now))
            assertEquals(TonJetton("T3", 9), swap.input)
            assertEquals(TonJetton("USDT", 6), swap.output)
            assertEquals(BigInteger("1000000000"), swap.amount)
            assertEquals(BigInteger("992014"), swap.minimum)
            assertEquals(request.validUntil, swap.deadline.toLong())
            assertEquals(usdtPool, swap.pool)
            assertEquals(selectedOwner, swap.owner)
            assertEquals(BigInteger("70804120"), swap.forwarded)
            assertEquals(BigInteger("150080871"), swap.attached)
            assertNull(TonSwapTestnetSwap.decode(request, other, now))
        }
    }

    @Test
    fun presentsDirectAndReverseTermsForBothPoolsAndKeepsRawReview(): Unit = runBlocking {
        val cases = listOf(
            Triple(request(), "1 T3 → USDT", "0.992014 USDT"),
            Triple(request(body = transfer(pool = usdcPool, tag = "d2000084")), "1 T3 → USDC", "0.992014 USDC"),
            Triple(request(usdt, transfer(tag = "d20000c2", amount = 1_000_000)), "1 USDT → T3", "0.000992014 T3"),
            Triple(request(usdc, transfer(pool = usdcPool, tag = "d2000102", amount = 1_000_000)), "1 USDC → T3", "0.000992014 T3")
        )
        for ((request, terms, minimum) in cases) {
            val result = summaries.summary(chain, request, key)
            assertEquals("${R.string.common_action_swap} · $terms", result.headline)
            val rows = result.sections.single().rows.associate { it.title to it.value }
            assertEquals(terms.substringBefore(" →"), rows[R.string.common_amount.toString()])
            assertEquals(minimum, rows[R.string.polkaswap_minimum_received_title.toString()])
            assertEquals(formatSigningTime(deadline.toBigInteger()), rows[R.string.signing_field_expires.toString()])
            val recipient = rows[R.string.signing_field_recipient.toString()]
            assertEquals(owner, AddrStd.parse(requireNotNull(recipient)))
            assertEquals(recipient, rows[R.string.ton_signing_swap_refund_to.toString()])
            assertEquals(recipient, rows[R.string.signing_field_excess_to.toString()])
            val pool = if (terms.contains("USDT")) usdtPool else usdcPool
            assertEquals(pool, AddrStd.parse(requireNotNull(rows[R.string.ton_signing_swap_pool.toString()])))
            assertEquals(request.messages.single().address, AddrStd.parse(requireNotNull(rows[R.string.signing_field_jetton_wallet.toString()])))
            assertEquals("0.07080412 TON", rows[R.string.signing_field_forward_amount.toString()])
            assertEquals("0.150080871 TON", rows[R.string.signing_field_ton_attached.toString()])
            assertNotNull(rows[R.string.ton_signing_swap_query_id.toString()])
            assertTrue(result.warnings.isEmpty())
            assertTrue(result.showsRawData)
            assertFalse(result.blocksSigning)
        }
    }

    @Test
    fun neverPromotesAnUnverifiedOrConflictingTransfer(): Unit = runBlocking {
        val good = request()
        val msg = good.messages.single()
        val invalid = listOf(
            good.copy(networkValue = null),
            good.copy(networkValue = "-239"),
            good.copy(fromValue = null),
            good.copy(fromValue = other.toString(userFriendly = false)),
            good.copy(validUntil = null),
            good.copy(validUntil = deadline + 1),
            good.copy(messages = listOf(msg, msg)),
            good.copy(messages = listOf(msg.copy(stateInitValue = "extra"))),
            good.copy(messages = listOf(msg.copy(amount = 70_804_120))),
            good.copy(messages = listOf(msg.copy(addressValue = msg.address.toString(userFriendly = true, bounceable = false)))),
            request(wallet = other.toString(userFriendly = false)),
            request(wallet = usdc, body = transfer(tag = "d2000102")),
            request(body = transfer(pool = other)),
            request(body = transfer(pool = usdcPool)),
            request(body = transfer(excess = other)),
            request(body = transfer(tag = "d2400083")),
            request(body = transfer(tag = "d20000c2")),
            request(body = transfer(amount = 0)),
            request(body = transfer(forwarded = 0)),
            request(body = transfer(custom = true)),
            request(body = transfer(trailing = true)),
            request(body = transfer(extraRef = true)),
            request(body = transfer(payload = buildCell { storeUInt(0, 32) })),
            request(body = transfer(payload = swap(minimum = 0))),
            request(body = transfer(payload = swap(badCoins = true))),
            request(body = transfer(payload = swap(op = 0x53575034))),
            request(body = transfer(payload = swap(recipient = other))),
            request(body = transfer(payload = swap(refund = other))),
            request(body = transfer(payload = swap(notify = true))),
            request(body = transfer(payload = swap(payment = 1))),
            request(body = transfer(payload = swap(refundPayment = 1))),
            request(body = transfer(payload = swap(nested = true))),
            request(body = transfer(payload = swap(trailing = true))),
            request(body = transfer(payload = swap(extraRef = true))),
            request(body = transfer(payload = buildCell { storeUInt(0x53575033, 32) }))
        )
        for ((index, input) in invalid.withIndex()) {
            assertNull("case $index", TonSwapTestnetSwap.decode(input, owner, deadline - 100))
            val result = summaries.summary(chain, input, key)
            assertTrue("case $index", result.showsRawData)
            assertTrue("case $index", result.warnings.contains(R.string.signing_warning_undecoded.toString()))
            assertFalse("case $index", result.headline.contains("→"))
        }
        assertNull(TonSwapTestnetSwap.decode(good, owner, deadline))
        assertNull(TonSwapTestnetSwap.decode(good, owner, deadline - 301))
        every { chain.isTestNet } returns false
        every { chain.id } returns "-239"
        val main = summaries.summary(chain, good.copy(networkValue = "-239"), key)
        assertTrue(main.warnings.contains(R.string.signing_warning_undecoded.toString()))
        assertTrue(main.showsRawData)
        assertFalse(main.headline.contains("→"))
    }

    private fun request(wallet: String = t3, body: Cell = transfer()): TonConnectSignRequest {
        val payload = Base64.getEncoder().encodeToString(BagOfCells(body).toByteArray())
        val message = TonConnectRawMessage(wallet, 150_080_871, null, payload)
        return TonConnectSignRequest(owner.toString(userFriendly = false), deadline, listOf(message), "-3")
    }

    private fun transfer(
        pool: AddrStd = usdtPool,
        excess: AddrStd = owner,
        amount: Long = 1_000_000_000,
        forwarded: Long = 70_804_120,
        tag: String = "d2000083",
        custom: Boolean = false,
        payload: Cell = swap(),
        trailing: Boolean = false,
        extraRef: Boolean = false
    ) = buildCell {
        storeUInt(0x0f8a7ea5, 32)
        storeUInt(BigInteger(tag + "307c3bc3", 16), 64)
        storeTlb(Coins, Coins.ofNano(amount))
        storeTlb(MsgAddress, pool)
        storeTlb(MsgAddress, excess)
        storeBit(custom)
        if (custom) storeRef(Cell())
        storeTlb(Coins, Coins.ofNano(forwarded))
        storeBit(true)
        storeRef(payload)
        if (trailing) storeBit(false)
        if (extraRef) storeRef(Cell())
    }

    private fun swap(
        op: Int = 0x53575033,
        minimum: Long = 992014,
        recipient: AddrStd = owner,
        refund: AddrStd = owner,
        notify: Boolean = false,
        payment: Long = 0,
        refundPayment: Long = 0,
        nested: Boolean = false,
        trailing: Boolean = false,
        extraRef: Boolean = false,
        badCoins: Boolean = false
    ) = buildCell {
        storeUInt(op, 32)
        if (badCoins) {
            storeUInt(4, 4)
            storeUInt(minimum, 32)
        } else {
            storeTlb(Coins, Coins.ofNano(minimum))
        }
        storeUInt(deadline, 32)
        storeTlb(MsgAddress, recipient)
        storeTlb(MsgAddress, refund)
        storeBit(notify)
        storeTlb(Coins, Coins.ofNano(payment))
        storeTlb(Coins, Coins.ofNano(refundPayment))
        storeBit(nested)
        if (trailing) storeBit(false)
        if (nested || extraRef) storeRef(Cell())
    }
}
