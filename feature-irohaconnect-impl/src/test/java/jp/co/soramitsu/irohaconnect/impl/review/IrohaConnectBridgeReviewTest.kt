package jp.co.soramitsu.irohaconnect.impl.review

import jp.co.soramitsu.common.utils.toUserFriendly
import jp.co.soramitsu.irohaconnect.impl.WebVectors
import jp.co.soramitsu.irohaconnect.impl.WebVectors.str
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectEncoding
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfiles
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectWire
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

/**
 * What test.tonswap.org asks for: `RecordSccpMessage`, a transfer of Taira's XOR to TON Testnet. The payloads come from
 * the site's own encoder and are the same as in the Mac wallet's tests.
 */
class IrohaConnectBridgeReviewTest {
    private val vector = WebVectors.load("irohaconnect/bridge-transfer.json")
    private val payload = payload("payload")
    private val publicKeyHex = IrohaConnectEncoding.hex(payload("publicKey"))
    private val taira = IrohaConnectTransactionExpectation(
        vector.str("networkID"), IrohaConnectProfiles.taira.networkPrefix, vector.str("accountID"), publicKeyHex
    )

    // `NRT0`, the header's first bytes. The instruction's name stands before it, the message after the header.
    private val frame = String(payload, Charsets.ISO_8859_1).indexOf("NRT0")
    private val message = payload.copyOfRange(frame + IrohaConnectWire.NORITO_HEADER_BYTES, frame + IrohaConnectWire.NORITO_HEADER_BYTES + MESSAGE_BYTES)

    @Before
    fun setUp() =
        assumeTrue("Taira is pinned to another ledger", vector.str("networkID") == IrohaConnectProfiles.TAIRA_NETWORK_ID)

    private fun payload(name: String): ByteArray = Base64.getDecoder().decode(vector.str(name))

    private fun assertRefused(
        code: IrohaConnectTransactionErrorCode,
        payload: ByteArray,
        what: String,
        expected: IrohaConnectTransactionExpectation = taira
    ) {
        val error = assertThrows(what, IrohaConnectTransactionException::class.java) {
            IrohaConnectTransactionReviewer.review(payload, expected)
        }
        assertEquals("$what: ${error.detail}", code, error.code)
    }

    // The payload with an edited message under a header and checksum that fit it.
    private fun edited(
        schemaHash: String = SCHEMA,
        flags: Int = 2,
        edit: (ByteArray) -> Unit = {}
    ): ByteArray {
        val framed = IrohaConnectWire.frameNorito(message.copyOf().also(edit), IrohaConnectEncoding.unhex(schemaHash), flags)
        return payload.copyOf().also { framed.copyInto(it, frame) }
    }

    @Test
    fun shouldShowTheAmountRecipientAndRouteRevision() {
        val reviewed = IrohaConnectTransactionReviewer.review(payload, taira)
        val review = reviewed.review
        assertEquals(IrohaConnectTransactionReview.Kind.BRIDGE, review.kind)
        val bridge = requireNotNull(review.bridge)
        assertEquals(IrohaConnectReviewAsset("6TEAJqbb8oEPmLncoNiMRbLEK6tw", "XOR"), bridge.asset)
        assertEquals(vector.str("amount"), bridge.quantity)
        assertEquals("0:f101415a7505c377711719add32c5fc417aea031cf61dff699d23d335cda0861", bridge.recipient)
        assertEquals(vector.str("recipient"), bridge.recipient.toUserFriendly(testnet = true))
        assertEquals(vector.str("routeRevision"), bridge.routeRevision)
        assertNull(review.transfer)
        assertNull(review.calls)

        assertEquals(vector.str("accountID"), review.authority)
        assertEquals(vector.str("created"), review.creationTimeMs)
        assertEquals("120000", review.ttlMs)
        assertEquals("authority", review.fee.payer)
        assertEquals(listOf(IrohaConnectReviewFeeLimit("nexus", bridge.asset, "0.25")), review.fee.chargeLimits)
        assertNull(review.fee.gasLimit)
        assertNull(review.metadata)
        // The hash that the wallet signs is the one the site verifies.
        assertEquals(vector.str("signingHash"), review.payloadHashHex)
        assertEquals(vector.str("signingHash"), IrohaConnectEncoding.hex(reviewed.payloadHash))
    }

    @Test
    fun shouldLimitApprovalToAFreshShortLivedBridgeTransfer() {
        val review = IrohaConnectTransactionReviewer.review(payload, taira).review
        val created = review.creationTimeMs.toLong()
        val window = 120_000L
        assertEquals(created + window, review.approvalDeadline(created + window - 1, window))
        assertNull(review.approvalDeadline(created + window, window))
        assertNull(review.approvalDeadline(created - 30_001, window))
        assertEquals(created + window - 30_000, review.approvalDeadline(created - 30_000, window))
        assertEquals(created + window, review.copy(ttlMs = "3600000").approvalDeadline(created, window))
        for (invalid in listOf(null, "0", "3600001", "18446744073709551615")) {
            assertNull(review.copy(ttlMs = invalid).approvalDeadline(created, window))
        }
        assertNull(review.copy(creationTimeMs = "18446744073709551615").approvalDeadline(created, window))
    }

    @Test
    fun shouldRefuseEveryRouteButTheOneToTonTestnet() {
        assertRefused(IrohaConnectTransactionErrorCode.UNSUPPORTED_TRANSACTION, payload("otherRoute"), "the site's other route")
        for (network in (0..255) - TON_TESTNET) {
            val changed = edited { it[NETWORK] = network.toByte() }
            assertRefused(IrohaConnectTransactionErrorCode.UNSUPPORTED_TRANSACTION, changed, "network $network")
        }
        assertRefused(IrohaConnectTransactionErrorCode.UNSUPPORTED_TRANSACTION, edited { it[NETWORK + 1] = 1 }, "network 325")
    }

    @Test
    fun shouldRefuseARecipientTheBridgeCannotPay() {
        for (name in listOf("masterchain", "emptyAccount", "shortRecipient")) {
            assertRefused(IrohaConnectTransactionErrorCode.INVALID_TRANSACTION, payload(name), name)
        }
        for (index in WORKCHAIN until WORKCHAIN + 4) {
            assertRefused(IrohaConnectTransactionErrorCode.INVALID_TRANSACTION, edited { it[index] = 1 }, "workchain byte $index")
        }
    }

    @Test
    fun shouldRefuseAnAmountOrRevisionTheBridgeCannotCarry() {
        // The helper alone changes nothing.
        assertArrayEquals(payload, edited())
        mapOf<String, (ByteArray) -> Unit>(
            "revision 0" to { it[REVISION] = 0 },
            "ten decimals" to { it[SCALE] = 10 },
            "a trailing zero" to { it[MANTISSA] = 0x52 },
            "zero" to { it.fill(0, MANTISSA, MANTISSA + 2) },
            "a negative amount" to { it[MANTISSA + 1] = 0x80.toByte() },
            "a longer number than needed" to { it[MANTISSA + 1] = 0 }
        ).forEach { (what, edit) -> assertRefused(IrohaConnectTransactionErrorCode.INVALID_TRANSACTION, edited(edit = edit), what) }
        val nine = IrohaConnectTransactionReviewer.review(edited { it[SCALE] = 9 }, taira).review
        assertEquals("0.000012375", nine.bridge?.quantity)
    }

    @Test
    fun shouldRefuseEveryAlteredByteOfTheInstruction() {
        val name = String(payload, Charsets.ISO_8859_1).indexOf(WIRE_ID)
        // From the name's length to the message's last byte: no other text, header, checksum or value passes.
        for (index in name - 1 until frame + IrohaConnectWire.NORITO_HEADER_BYTES + MESSAGE_BYTES) for (bit in 0..7) {
            val altered = payload.copyOf().also { it[index] = (it[index].toInt() xor (1 shl bit)).toByte() }
            assertThrows("byte $index, bit $bit", IrohaConnectTransactionException::class.java) {
                IrohaConnectTransactionReviewer.review(altered, taira)
            }
        }
        assertRefused(IrohaConnectTransactionErrorCode.INVALID_TRANSACTION, edited(schemaHash = "a4174c78d6341f8f98fc2adae8ed67b9"), "the schema of a transfer")
        assertRefused(IrohaConnectTransactionErrorCode.INVALID_TRANSACTION, edited(flags = 0), "other flags")
        assertRefused(IrohaConnectTransactionErrorCode.INVALID_TRANSACTION, payload + 0, "a trailing byte")
    }

    @Test
    fun shouldRefuseTheBridgeOnSoraNexus() {
        val nexus = IrohaConnectProfiles.nexus
        val expected = IrohaConnectTransactionExpectation(
            nexus.networkId.literal, nexus.networkPrefix, WebVectors.nexus.accountAddress, WebVectors.nexus.accountPublicKeyHex
        )
        assertEquals(publicKeyHex, expected.signingPublicKeyHex)
        assertRefused(IrohaConnectTransactionErrorCode.WRONG_NETWORK, payload, "Taira's payload", expected)
        // The same payload for SORA Nexus and the same key's account there.
        val tairaId = IrohaConnectProfiles.taira.networkId.toBytes()
        val start = payload.asList().windowed(tairaId.size).indexOf(tairaId.asList())
        val moved = payload.copyOf().also { nexus.networkId.toBytes().copyInto(it, start) }
        assertRefused(IrohaConnectTransactionErrorCode.UNSUPPORTED_TRANSACTION, moved, "the bridge on SORA Nexus", expected)
    }

    @Test
    fun shouldRefuseTheBridgeForAnotherAccountOrKey() {
        val other = WebVectors.taira.root.str("otherAccount")
        assertRefused(IrohaConnectTransactionErrorCode.WRONG_AUTHORITY, payload, "another account", taira.copy(authority = other))
        assertRefused(
            IrohaConnectTransactionErrorCode.INVALID_TRANSACTION, payload, "another key", taira.copy(signingPublicKeyHex = "11".repeat(32))
        )
    }

    private companion object {
        const val WIRE_ID = "iroha.instruction.v1::sccp::RecordSccpMessage"
        const val SCHEMA = "f126bbb2dfdc572548752e32de11607f"
        const val TON_TESTNET = 69

        // The message: network u32, revision u32, the amount's mantissa and scale, then the counted recipient. Every field
        // has a one-byte length before it.
        const val MESSAGE_BYTES = 68
        const val NETWORK = 1
        const val REVISION = 6
        const val MANTISSA = 16
        const val SCALE = 19
        const val WORKCHAIN = 32
    }
}
