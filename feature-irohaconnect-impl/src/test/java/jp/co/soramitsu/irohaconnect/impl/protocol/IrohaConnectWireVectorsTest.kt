package jp.co.soramitsu.irohaconnect.impl.protocol

import com.google.gson.JsonObject
import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.common.utils.IrohaKeyAlgorithm
import jp.co.soramitsu.irohaconnect.impl.WebVectors
import jp.co.soramitsu.irohaconnect.impl.WebVectors.array
import jp.co.soramitsu.irohaconnect.impl.WebVectors.bytes
import jp.co.soramitsu.irohaconnect.impl.WebVectors.obj
import jp.co.soramitsu.irohaconnect.impl.WebVectors.objects
import jp.co.soramitsu.irohaconnect.impl.WebVectors.str
import jp.co.soramitsu.irohaconnect.impl.WebVectors.strOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every vector here was produced by the browser wallet's `wire.ts`, on Taira (data model 5) and SORA Nexus (data model 4);
 * the Android port must agree byte for byte on both.
 */
class IrohaConnectWireVectorsTest {

    private val hex = IrohaConnectEncoding::hex

    @Test
    fun shouldComputeNoritoCrc64_whenGivenWebVectors() {
        WebVectors.taira.root.array("crc64").objects().forEach { vector ->
            assertEquals(vector.str("crcHex"), java.lang.Long.toHexString(IrohaConnectCrypto.crc64Xz(vector.bytes("inputHex"))).padStart(16, '0'))
        }
        assertEquals(0x995dc9bbdf1939faUL.toLong(), IrohaConnectCrypto.crc64Xz("123456789".toByteArray()))
    }

    @Test
    fun shouldParseAndPrintNetworkIds_whenLiteralsAreCanonical() {
        WebVectors.ledgers.flatMap { it.root.array("networkIds").objects() }.forEach { vector ->
            val parsed = requireNotNull(IrohaNetworkId.parse(vector.str("literal")))
            assertEquals(vector.str("bytesHex"), hex(parsed.toBytes()))
            assertEquals(vector.str("literal"), IrohaNetworkId.fromBytes(vector.bytes("bytesHex")).literal)
        }
        val taira = IrohaConnectProfiles.TAIRA_NETWORK_ID
        assertNull(IrohaNetworkId.parse(taira.lowercase()))
        assertNull(IrohaNetworkId.parse(taira.replace("#21F5", "#21F6")))
        assertNull(IrohaNetworkId.parse(" $taira"))
        assertNull(IrohaNetworkId.parse(taira.dropLast(1)))
        // The marker bit must be set: an even last byte is not an Iroha hash.
        assertNull(IrohaNetworkId.parse("hash:" + "00".repeat(32) + "#0000"))
    }

    @Test
    fun shouldBindMinamotoToItsOwnPrefixAssetRelayAndSessionId() {
        val minamoto = IrohaConnectProfiles.nexus
        val taira = IrohaConnectProfiles.taira
        val expected = "hash:92BA5E1F9D6327C0CF8591C9F879D9F2F2A87C2B43EFEC86B3717138B6719BD3#FE85"
        assertEquals(minamoto, IrohaConnectProfiles.forNetworkId(requireNotNull(IrohaNetworkId.parse(expected))))
        assertEquals(minamoto, IrohaConnectProfiles.forPrefix(753))
        assertEquals("XOR", IrohaConnectProfiles.assetSymbol(753, "6QkzMtaz7jvBUWnMcuqmR59X4JU2"))
        assertNull(IrohaConnectProfiles.assetSymbol(753, taira.nativeAssetDefinition))
        assertNull(IrohaConnectProfiles.assetSymbol(369, minamoto.nativeAssetDefinition))
        val parsed = IrohaConnectLink.parse(WebVectors.nexus.firstLink())
        assertEquals(minamoto, parsed.profile)
        assertEquals("wss://minamoto.sora.org/v1/connect/ws?sid=${parsed.sid}&role=wallet", IrohaConnectRelay.webSocketUrl(parsed))
        assertEquals(taira, IrohaConnectLink.parse(WebVectors.taira.firstLink()).profile)
    }

    @Test
    fun shouldFixTheKeyAgreementByLedger_whenALinkNamesOne() {
        val taira = IrohaConnectLink.parse(WebVectors.taira.firstLink())
        val nexus = IrohaConnectLink.parse(WebVectors.nexus.firstLink())
        assertEquals(IrohaDataModel.COMMITTED, taira.profile.dataModel)
        assertEquals(IrohaConnectAgreement.ML_KEM_768, taira.agreement)
        assertEquals(1184, taira.appPublicKey.size)
        assertEquals(IrohaDataModel.KEYED, nexus.profile.dataModel)
        assertEquals(IrohaConnectAgreement.X25519, nexus.agreement)
        assertEquals(32, nexus.appPublicKey.size)
        // The key of one ledger's agreement is refused on the other, even with a sid bound to it.
        listOf(taira to nexus, nexus to taira).forEach { (link, other) ->
            IrohaConnectAgreement.entries.forEach { agreement ->
                val sid = agreement.sessionId(link.networkIdBytes, other.appPublicKey, link.nonce)
                val uri = WebVectors.ledgers.first { it.profile == link.profile }.firstLink()
                    .replace(link.sid, IrohaConnectEncoding.toBase64Url(sid))
                    .replace(IrohaConnectEncoding.toBase64Url(link.appPublicKey), IrohaConnectEncoding.toBase64Url(other.appPublicKey))
                val error = assertThrows(IrohaConnectException::class.java) { IrohaConnectLink.parse(uri) }
                assertEquals(IrohaConnectErrorCode.INVALID_LINK, error.code)
            }
        }
    }

    private fun WebVectors.Ledger.firstLink() =
        root.array("links").objects().first { it.strOrNull("error") == null }.str("uri")

    @Test
    fun shouldParseLinksExactlyLikeTheBrowserWallet_whenGivenWebVectors() {
        val links = WebVectors.ledgers.map { it.root.array("links").objects() }
        assertTrue(links.all { it.size >= 34 })
        links.flatten().forEach { vector ->
            val expectedError = vector.strOrNull("error")
            if (expectedError == null) assertLink(vector) else assertRefusedLink(vector.str("uri"), expectedError)
        }
    }

    private fun assertRefusedLink(uri: String, expectedError: String) {
        val error = assertThrows(uri, IrohaConnectException::class.java) { IrohaConnectLink.parse(uri) }
        // An unknown genesis on Minamoto's own node reads as a mainnet that this version cannot serve yet.
        val onMinamoto = "minamoto.sora.org" in uri && expectedError == "iroha_connect_unknown_network"
        val expected = if (onMinamoto) "NETWORK_UNAVAILABLE" else expectedError.removePrefix("iroha_connect_").uppercase()
        assertEquals(uri, expected, error.code.name)
    }

    private fun assertLink(vector: JsonObject) {
        val uri = vector.str("uri")
        val link = IrohaConnectLink.parse(uri)
        assertEquals(uri, vector.str("scheme"), link.scheme)
        assertEquals(vector.str("sidHex"), hex(link.sidBytes))
        assertEquals(vector.str("appPublicKeyHex"), hex(link.appPublicKey))
        assertEquals(vector.str("nonceHex"), hex(link.nonce))
        assertEquals(vector.str("networkIdHex"), hex(link.networkIdBytes))
        assertEquals(vector.str("token"), link.token)
        assertEquals(vector.str("relayToken"), link.relayToken)
        assertEquals(vector.str("webSocketUrl"), IrohaConnectRelay.webSocketUrl(link))
        assertEquals(vector.str("protocol"), IrohaConnectRelay.tokenProtocol(link.token))
    }

    @Test
    fun shouldRefuseLinksWithControlCharactersOrBadEscapes_whenStricterThanAUrlParser() {
        val good = WebVectors.taira.firstLink()
        listOf(
            good.replace("&v=1", "&v=1\n"),
            good.replace("&v=1", "&v=1\t"),
            good.replace("&v=1", "&v=%"),
            good.replace("&v=1", "&v=%G1"),
            good.replace("&v=1", "&v=%C3%28"),
            good + "&x".repeat(2100)
        ).forEach { uri ->
            val error = assertThrows(IrohaConnectException::class.java) { IrohaConnectLink.parse(uri) }
            assertEquals(IrohaConnectErrorCode.INVALID_LINK, error.code)
        }
    }

    @Test
    fun shouldBuildApprovalAndPlainFrames_whenGivenWebVectors() = WebVectors.ledgers.forEach { ledger ->
        val agreement = ledger.profile.agreement
        val frames = ledger.root.obj("frames")
        val keys = ledger.root.obj("keys")
        val sid = frames.bytes("sidHex")
        val walletShare = frames.bytes("walletShareHex")
        val signature = IrohaConnectWalletSignature(IrohaKeyAlgorithm.ED25519, frames.bytes("signatureHex"))
        fun approval(permissions: ByteArray, share: ByteArray = walletShare) =
            IrohaConnectApproval(agreement, sid, share, ledger.accountAddress, ledger.accountKey, permissions)
        fun approve(approval: IrohaConnectApproval, signed: IrohaConnectWalletSignature = signature) =
            IrohaConnectWire.encodeApproveFrame(approval, 1, signed)
        val noPermissions = approval(byteArrayOf(0))
        assertEquals(frames.str("relayAuthHex"), hex(IrohaConnectWire.relayAuthHash(sid, frames.str("relayToken"))))
        assertEquals(
            frames.str("preimageNoPermissionsHex"),
            hex(
                IrohaConnectWire.approvalPreimage(
                    approval = noPermissions,
                    networkIdBytes = ledger.profile.networkId.toBytes(),
                    appPublicKey = keys.bytes("appPublicHex"),
                    relayToken = frames.str("relayToken")
                )
            )
        )
        assertEquals(frames.str("approveNoPermissionsHex"), hex(approve(noPermissions)))
        assertEquals(frames.str("rejectHex"), hex(IrohaConnectWire.encodeRejectFrame(sid, 2, 4001, "user_rejected", "The wallet user rejected the connection.")))
        assertEquals(frames.str("pingHex"), hex(IrohaConnectWire.encodePingFrame(sid, 3, -2L)))
        assertEquals(frames.str("pongHex"), hex(IrohaConnectWire.encodePongFrame(sid, 4, 5L)))
        // A wallet-originated ping decodes with the wallet direction and keeps the full u64 nonce.
        val ping = IrohaConnectWire.decodeFrame(frames.bytes("pingHex"), sid, agreement) as IrohaConnectFrame.Control
        assertEquals(IrohaConnectDirection.WALLET_TO_APP, ping.direction)
        assertEquals(3L, ping.sequence)
        assertEquals(IrohaConnectControl.Ping(-2L), ping.control)
        assertThrows(IrohaConnectException::class.java) { approve(approval(byteArrayOf(7))) }
        assertThrows(IllegalArgumentException::class.java) {
            approve(noPermissions, IrohaConnectWalletSignature(IrohaKeyAlgorithm.ED25519, ByteArray(63)))
        }
        // A share of the other key agreement never fits this ledger's approval.
        val other = if (ledger === WebVectors.taira) WebVectors.nexus else WebVectors.taira
        assertThrows(IllegalArgumentException::class.java) {
            approve(approval(byteArrayOf(0), other.root.obj("frames").bytes("walletShareHex")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            IrohaConnectWire.encodeRejectFrame(sid, 2, 4001, "1bad", "reason")
        }
        assertThrows(IllegalArgumentException::class.java) { IrohaConnectWire.encodePingFrame(sid, 0, 1) }
    }

    @Test
    fun shouldAgreeKeysAndSealEnvelopes_whenGivenWebVectors() = WebVectors.ledgers.forEach { ledger ->
        val agreement = ledger.profile.agreement
        val keys = ledger.root.obj("keys")
        val sid = keys.bytes("sidHex")
        val share = agreement.agree(keys.bytes("appPublicHex"), sid, ledger.walletEntropy)
        val derived = share.keys
        assertEquals(ledger.root.obj("frames").str("walletShareHex"), hex(share.walletShare))
        assertEquals(keys.str("appKeyHex"), hex(derived.appKey))
        assertEquals(keys.str("walletKeyHex"), hex(derived.walletKey))
        // Without the recording's entropy every session agrees fresh keys.
        val fresh = agreement.agree(keys.bytes("appPublicHex"), sid)
        assertNotEquals(hex(share.walletShare), hex(fresh.walletShare))
        assertNotEquals(hex(derived.walletKey), hex(fresh.keys.walletKey))

        ledger.root.array("envelopes").objects().forEach { assertEnvelope(it, agreement, sid, derived) }
    }

    private fun assertEnvelope(
        vector: JsonObject,
        agreement: IrohaConnectAgreement,
        sid: ByteArray,
        keys: IrohaConnectDirectionKeys
    ) {
        val payload = vector.obj("payload")
        val walletPayload = when (payload.str("type")) {
            "sign_result_ok" -> IrohaConnectWalletPayload.SignResultOk(
                IrohaConnectWalletSignature(IrohaKeyAlgorithm.ED25519, payload.bytes("signatureHex"))
            )
            "sign_result_err" -> IrohaConnectWalletPayload.SignResultErr(payload.str("code"), payload.str("message"))
            else -> IrohaConnectWalletPayload.ControlClose(payload.get("code").asInt, payload.str("reason"))
        }
        val sequence = vector.get("sequence").asLong
        val sealed = IrohaConnectWire.sealEnvelope(agreement, keys.walletKey, sid, sequence, walletPayload)
        assertEquals(vector.str("frameHex"), hex(sealed))
        val frame = IrohaConnectWire.decodeFrame(sealed, sid, agreement) as IrohaConnectFrame.Ciphertext
        assertEquals(IrohaConnectDirection.WALLET_TO_APP, frame.direction)
        assertEquals(sequence, frame.sequence)
        // The wallet opens only app ciphertext, and the wallet key never opens it as app traffic.
        val wrongKey = assertThrows(IrohaConnectException::class.java) {
            IrohaConnectWire.openEnvelope(keys.walletKey, sid, frame)
        }
        assertEquals(IrohaConnectErrorCode.INVALID_FRAME, wrongKey.code)
        val forged = IrohaConnectFrame.Ciphertext(IrohaConnectDirection.APP_TO_WALLET, frame.sequence, frame.aead)
        val wrongDirection = assertThrows(IrohaConnectException::class.java) {
            IrohaConnectWire.openEnvelope(keys.appKey, sid, forged)
        }
        assertEquals(IrohaConnectErrorCode.INVALID_FRAME, wrongDirection.code)
    }

    @Test
    fun shouldDecodeTheOpenFrameCapturedFromTheLiveTairaRelay() {
        // Captured before Taira's reset to data model 5, so it shows the X25519 frames SORA Nexus still uses.
        val agreement = IrohaConnectAgreement.X25519
        val capture = WebVectors.openCapture
        val sid = requireNotNull(IrohaConnectEncoding.fromCanonicalBase64Url(capture.str("sid")))
        val frame = IrohaConnectWire.decodeFrame(capture.bytes("frameHex"), sid, agreement) as IrohaConnectFrame.Control
        assertEquals(IrohaConnectDirection.APP_TO_WALLET, frame.direction)
        assertEquals(1L, frame.sequence)
        val open = frame.control as IrohaConnectControl.Open
        assertEquals(capture.str("appPublicKeyHex"), hex(open.appPublicKey))
        assertEquals(capture.str("networkIdHex"), hex(open.networkIdBytes))
        assertEquals(IrohaConnectAppMeta("Fearless capture", "https://example.org", null), open.appMeta)
        assertEquals(IrohaConnectPermissions(listOf("sign_transaction", "sign_raw"), emptyList(), null), open.permissions)
        assertThrows(IrohaConnectException::class.java) {
            IrohaConnectWire.decodeFrame(capture.bytes("frameHex"), ByteArray(32) { 1 }, agreement)
        }
        assertThrows(IrohaConnectException::class.java) {
            IrohaConnectWire.decodeFrame(capture.bytes("frameHex").copyOf(900), sid, agreement)
        }
        assertThrows(IrohaConnectException::class.java) {
            IrohaConnectWire.decodeFrame(capture.bytes("frameHex") + byteArrayOf(0), sid, agreement)
        }
        assertThrows(IrohaConnectException::class.java) { IrohaConnectWire.decodeFrame(ByteArray(0), sid, agreement) }
        // The same frame is no Open frame of a data model 5 ledger.
        assertThrows(IrohaConnectException::class.java) {
            IrohaConnectWire.decodeFrame(capture.bytes("frameHex"), sid, IrohaConnectAgreement.ML_KEM_768)
        }
    }

    @Test
    fun shouldOpenEveryAppEnvelopeTheUpstreamSdkSealed_whenReplayingTheTranscript() =
        WebVectors.ledgers.forEach { ledger ->
            val agreement = ledger.profile.agreement
            val transcript = ledger.root.array("transcripts").objects().first()
            val sid = transcript.bytes("sidHex")
            val derived = agreement.agree(ledger.root.obj("keys").bytes("appPublicHex"), sid, ledger.walletEntropy).keys
            val payloads = transcript.array("events").objects()
                .filter { it.str("type") == "appFrame" }
                .map { IrohaConnectWire.decodeFrame(it.bytes("hex"), sid, agreement) }
                .filterIsInstance<IrohaConnectFrame.Ciphertext>()
                .map { IrohaConnectWire.openEnvelope(derived.appKey, sid, it) }
            assertEquals(4, payloads.count { it is IrohaConnectAppPayload.SignRequestTx })
            val raw = payloads.filterIsInstance<IrohaConnectAppPayload.SignRequestRaw>().single()
            assertEquals("iroha:torii:canonical-request:v1", raw.domainTag)
            assertArrayEquals(byteArrayOf(1, 2, 3), raw.bytes)
            assertTrue(payloads.last() is IrohaConnectAppPayload.ControlClose)
        }
}
