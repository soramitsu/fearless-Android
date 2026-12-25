// Infix bit operations keep explicit grouping, and the fixture decoder mirrors the wire layout step by step.
@file:Suppress("UnnecessaryParentheses", "CommentOverPrivateFunction", "NestedBlockDepth")

package jp.co.soramitsu.irohaconnect.impl.review

import com.google.gson.JsonParser
import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.common.utils.IrohaKeyDerivation
import jp.co.soramitsu.irohaconnect.api.IrohaNativePayments.Payment
import jp.co.soramitsu.irohaconnect.impl.WebVectors
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectCrypto
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectEncoding
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfiles
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Request
import jp.co.soramitsu.irohaconnect.impl.review.IrohaNativeTransferCodec.Terms
import kotlinx.coroutines.runBlocking
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Properties

/** Same public seed fixtures, clock and expected hashes as tests/unit/iroha-native-transfer-parity.spec.ts. */
class IrohaNativeTransferCodecTest {
    // The shared wallet vectors with Taira's addresses in the pinned data model.
    private val vectors = "universal-wallet-v2-vectors${if (commits("taira")) "-model5" else ""}.json".let { file ->
        listOf(File("."), File("..")).map { File(it, "common/src/test/resources/$file") }
            .first { it.isFile }.reader().use { JsonParser.parseReader(it).asJsonObject["vectors"].asJsonArray }
    }

    // The fixture payment's transaction hash, the same in every Fearless app.
    private val transactionHashes = mapOf(
        "taira" to if (commits("taira")) {
            "b30ef0d29b10d8e0090e882a498f1fd07b808ce3edd19a4022c4289b74652efb"
        } else {
            "0d13b33099738791e497d16c64d90115d3ddab50abffff887821ffd3c6d4ccd5"
        },
        "nexus" to "da852fde6ccab6a8b39c4afade04d37d71df4e6038bb8d43964aa0bf3a1dbf93"
    )

    private val clock = 1_797_033_600_000L

    private val digestProvider by lazy { BouncyCastleProvider() }

    /** Whether the pinned ledger's addresses commit to a key (data model 5), so that a transaction carries it. */
    private fun commits(name: String) = profile(name).dataModel == IrohaDataModel.COMMITTED

    private fun profile(name: String) = if (name == "taira") IrohaConnectProfiles.taira else IrohaConnectProfiles.nexus

    private fun fixture(name: String): Pair<Request, Terms> {
        fun address(index: Int) =
            vectors[index].asJsonObject["expected"].asJsonObject["iroha"].asJsonObject[name].asJsonObject
        val sender = address(0)
        val profile = profile(name)
        val expected = IrohaConnectTransactionExpectation(
            profile.networkId.literal, sender["chainDiscriminant"].asInt, sender["i105"].asString, sender["publicKeyHex"].asString
        )
        val request = Request(expected, address(1)["i105"].asString, "0.5", clock)
        // Public /v1/parameters root_fees_v1 on both ledgers, checked on 23 December 2026.
        val terms = Terms(
            profile.networkId.literal, profile.networkPrefix, profile.dataModel.version, "7ab5ff9c572efb316deac478f19209c5",
            profile.nativeAssetDefinition, 9, profile.nativeAssetDefinition, "0", "0", "0.001", "0.00005", senderKeyRecorded = true
        )
        return request to terms
    }

    private fun markedHash(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("BLAKE2B-256", digestProvider).digest(bytes).also {
            it[it.lastIndex] = (it.last().toInt() or 1).toByte()
        }

    private fun fixedLength(bytes: ByteArray) =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(bytes.size.toLong()).array()

    /** Independent decoder for these small signed fixtures. All lengths fit in at most two ULEB128 bytes. */
    private fun ByteBuffer.field(): ByteArray {
        val first = get().toInt() and 0xff
        val size = if (first < 128) {
            first
        } else {
            val high = get().toInt()
            require(high in 1..127)
            (high shl 7) or (first and 127)
        }
        require(size <= remaining())
        return ByteArray(size).also { get(it) }
    }

    @Test
    fun pinnedSdkDefectUsesFixedWidthLengthOnAnOlderEnvelope() {
        val path = "iroha-sdk-bridge/src/test/resources/iroha-compact-hash-vector.properties"
        val pinned = Properties().apply {
            listOf(File("."), File("..")).map { File(it, path) }.first { it.isFile }.inputStream().use { load(it) }
        }
        assertEquals("v2.0.0-rc.2.1-fearless-mobile-sdk.3", pinned.getProperty("source.tag"))
        val versioned = Base64.getDecoder().decode(pinned.getProperty("versioned.base64"))
        assertEquals(1, versioned.first().toInt())
        val bare = versioned.copyOfRange(1, versioned.size)
        assertEquals(564, bare.size)
        val canonical = markedHash(ByteArray(4) + byteArrayOf(0xb4.toByte(), 4) + bare)
        val defective = markedHash(ByteArray(4) + fixedLength(bare) + bare)
        assertEquals(pinned.getProperty("canonical.hash"), IrohaConnectEncoding.hex(canonical))
        assertEquals(pinned.getProperty("pinned.sdk.defective.hash"), IrohaConnectEncoding.hex(defective))
        assertFalse(canonical.contentEquals(defective))
    }

    @Test
    fun currentWireSignsPayloadAndIdentifiesCompactIntentOnBothLedgers() {
        val signer = IrohaKeyDerivation.deriveAccount(vectors[0].asJsonObject["mnemonic"].asString)
        try {
            val ed25519SubjectKeyPrefix = IrohaConnectEncoding.unhex("302a300506032b6570032100")
            val key = KeyFactory.getInstance("Ed25519", "SunEC").generatePublic(
                X509EncodedKeySpec(ed25519SubjectKeyPrefix + signer.publicKey)
            )
            for (name in listOf("taira", "nexus")) {
                val (request, terms) = fixture(name)
                val quote = IrohaNativeTransferCodec.quote(request, terms)
                val digest = IrohaConnectEncoding.unhex(quote.review.payloadHashHex)
                val signature = IrohaConnectCrypto.ed25519Sign(signer.privateKey, digest)
                val signed = IrohaNativeTransferCodec.finalize(quote, terms, signature, clock)
                val wire = ByteBuffer.wrap(signed.bytes)
                assertEquals(1, wire.get().toInt())
                val signatureField = ByteBuffer.wrap(wire.field())
                val elements = ByteBuffer.wrap(signatureField.field()).order(ByteOrder.LITTLE_ENDIAN)
                assertFalse(signatureField.hasRemaining())
                assertEquals(64L, elements.long)
                val decodedSignature = ByteArray(64) { elements.field().single() }
                assertFalse(elements.hasRemaining())
                assertArrayEquals(signature, decodedSignature)
                val payload = wire.field()
                assertArrayEquals(byteArrayOf(0), wire.field())
                if (commits(name)) {
                    // Data model 5: the authority's key follows, outside the payload and so outside both hashes.
                    val witness = listOf("00000000", "04", "00000000", "28", "2000000000000000", signer.publicKeyHex).joinToString("")
                    assertEquals(witness, IrohaConnectEncoding.hex(wire.field()))
                }
                assertFalse(wire.hasRemaining())
                assertArrayEquals(digest, markedHash(payload))

                // The current intent uses tag 0 and the compact payload. The signature and attachment stay outside it.
                require(payload.size in 128..16_383)
                val size = byteArrayOf(((payload.size and 127) or 128).toByte(), (payload.size ushr 7).toByte())
                val intent = markedHash(ByteArray(4) + size + payload)
                val fixed = markedHash(ByteArray(4) + fixedLength(payload) + payload)
                assertEquals(signed.transactionHashHex, IrohaConnectEncoding.hex(intent))
                assertNotEquals(signed.transactionHashHex, IrohaConnectEncoding.hex(fixed))
                fun verifies(message: ByteArray) = Signature.getInstance("Ed25519", "SunEC").run {
                    initVerify(key)
                    update(message)
                    verify(decodedSignature)
                }
                assertTrue(verifies(digest))
                assertFalse(verifies(intent))
                assertFalse(verifies(fixed))
            }
        } finally {
            signer.privateKey.fill(0)
            signer.chainCode.fill(0)
        }
    }

    @Test
    fun shouldMatchBothBrowserAndAppleNativeTransferHashes() {
        val signedBytesSha256 = mapOf(
            "taira" to if (commits("taira")) {
                "82553f5cc11e454fe7157cb4e62369c0445a687b40370dd5be09511964d0405b"
            } else {
                "dc851263d6f0b45626b82aa40475ca01a2e30beb455c72e78bd8410c3bf7ae38"
            },
            "nexus" to "5162f631cd46186c28a235dab5323c380647e64cc5753a27779eecb1d09b384c"
        )
        val signer = IrohaKeyDerivation.deriveAccount(vectors[0].asJsonObject["mnemonic"].asString)
        try {
            for ((name, sha256) in signedBytesSha256) {
                val (request, terms) = fixture(name)
                val quote = IrohaNativeTransferCodec.quote(request, terms)
                assertEquals("0.01", quote.fee)
                assertEquals("0.5", quote.review.transfer?.quantity)
                assertEquals(request.destination, quote.review.transfer?.destination)
                assertEquals(request.expected.signingPublicKeyHex, signer.publicKeyHex)
                // The frame header, the payload and, on data model 5, the key beside the signature.
                assertEquals(quote.review.payloadBytes + 40 + (if (commits(name)) 50 else 0), quote.frameBytes)
                val digest = IrohaConnectEncoding.unhex(quote.review.payloadHashHex)
                val signature = IrohaConnectCrypto.ed25519Sign(signer.privateKey, digest)
                val signed = IrohaNativeTransferCodec.finalize(quote, terms, signature, clock + 1)
                assertEquals(name, sha256, IrohaConnectEncoding.hex(IrohaConnectCrypto.sha256(signed.bytes)))
                assertEquals(name, transactionHashes[name], signed.transactionHashHex)
                // The isolated candidate SDK check consumes these exact public test bytes.
                val file = requireNotNull(javaClass.getResource("/irohaconnect/iroha-v${terms.dataModelVersion}-$name.b64"))
                assertEquals(Base64.getEncoder().encodeToString(signed.bytes) + "\n", file.readText())
                assertThrows(IllegalArgumentException::class.java) {
                    IrohaNativeTransferCodec.finalize(quote, terms.copy(perInstructionFee = "0.002"), signature, clock)
                }
                assertThrows(IllegalArgumentException::class.java) {
                    IrohaNativeTransferCodec.finalize(quote, terms, signature, clock + 60_000)
                }
                signature[1] = (signature[1].toInt() xor 1).toByte()
                assertThrows(IllegalArgumentException::class.java) {
                    IrohaNativeTransferCodec.finalize(quote, terms, signature, clock)
                }
            }
        } finally {
            signer.privateKey.fill(0)
            signer.chainCode.fill(0)
        }
    }

    @Test
    fun firstPaymentOfAnAccountThatHoldsItsKeyWritesNoRecord() {
        for (name in listOf("taira", "nexus").filterNot(::commits)) {
            val (request, recorded) = fixture(name)
            // An address of data model 4 holds the key, so the ledger writes no record of it.
            val quote = IrohaNativeTransferCodec.quote(request, recorded.copy(senderKeyRecorded = false))
            assertEquals("0.01", quote.fee)
            assertEquals(quote.fee, quote.review.fee.chargeLimits.single().maxAmount)
        }
    }

    @Test
    fun firstPaymentOfACommittedAccountPaysForItsKeyRecord() {
        WebVectors.assumeTairaModel5()
        val (request, recorded) = fixture("taira")
        val quote = IrohaNativeTransferCodec.quote(request, recorded.copy(senderKeyRecorded = false))
        assertEquals("0.01715", quote.fee)
        assertEquals(quote.fee, quote.review.fee.chargeLimits.single().maxAmount)
        assertEquals("0.01", IrohaNativeTransferCodec.quote(request, recorded).fee)
    }

    @Test
    fun feeThatChangesItsOwnFrameSizeIsRefusedOnDataModel5() {
        WebVectors.assumeTairaModel5()
        // The fee is part of the bytes it is charged for. Here 549 bytes cost a fee that takes 550, and the other way round.
        val (request, terms) = fixture("taira")
        assertThrows(IllegalArgumentException::class.java) {
            IrohaNativeTransferCodec.quote(request, terms.copy(perByteFee = "0.000000001"))
        }
    }

    @Test
    fun shouldBindFeesToExactFrameSizeAndRejectWrongLedgerOwnerPrecisionAndSchema() {
        val (request, terms) = fixture("taira")
        val (other, otherTerms) = fixture("nexus")
        for (scale in if (commits("taira")) listOf(6) else listOf(6, 9)) {
            val quote = IrohaNativeTransferCodec.quote(request, terms.copy(perByteFee = BigDecimal.valueOf(1, scale).toPlainString()))
            assertEquals(0, BigDecimal("0.01").add(BigDecimal.valueOf(quote.frameBytes.toLong(), scale)).compareTo(BigDecimal(quote.fee)))
        }
        for (bad in listOf(
            otherTerms, terms.copy(feeAssetDefinition = otherTerms.feeAssetDefinition),
            terms.copy(assetDefinition = otherTerms.assetDefinition), terms.copy(scale = 18), terms.copy(signedTransactionSchema = "old"),
            terms.copy(dataModelVersion = 3), terms.copy(dataModelVersion = 9 - terms.dataModelVersion), terms.copy(prefix = otherTerms.prefix), terms.copy(perGasUnitFee = "-1")
        )) {
            assertThrows(IllegalArgumentException::class.java) { IrohaNativeTransferCodec.quote(request, bad) }
        }
        for (bad in listOf(
            request.copy(amount = "0.0000000001"), request.copy(amount = "0"), request.copy(amount = "1e9"),
            request.copy(destination = other.destination), request.copy(destination = request.expected.authority),
            request.copy(expected = request.expected.copy(signingPublicKeyHex = "00".repeat(32)))
        )) {
            assertThrows(IllegalArgumentException::class.java) { IrohaNativeTransferCodec.quote(bad, terms) }
        }
    }

    @Test
    fun pinnedPublicFactsAndExternalSigningMatchBrowserOnBothLedgers() {
        val signer = IrohaKeyDerivation.deriveAccount(vectors[0].asJsonObject["mnemonic"].asString)
        try {
            for (name in listOf("taira", "nexus")) {
                val (request, terms) = fixture(name)
                val profile = requireNotNull(IrohaConnectProfiles.forPrefix(terms.prefix))
                val payment = Payment(
                    terms.networkId, terms.prefix, request.expected.authority, request.expected.signingPublicKeyHex,
                    request.destination, request.amount, terms.assetDefinition
                )
                var active = terms
                var account: String? = """{"controller":{"status":"recorded"}}"""
                val origins = mutableListOf<String>()
                val adapter = StagedIrohaNativePayments({ url ->
                    val origin = profile.toriiBaseUrl.trimEnd('/')
                    require(url.startsWith(origin + "/"))
                    origins += url
                    val raw: String? = when (url.removePrefix(origin)) {
                        "/v1/accounts/capabilities" -> """{"network_id":"${active.networkId}","network_prefix":${active.prefix}}"""
                        "/v1/node/capabilities" -> """{"data_model_version":${active.dataModelVersion},"signed_transaction_schema_hash_hex":"${active.signedTransactionSchema}"}"""
                        "/v1/assets/definitions/xor%23universal" ->
                            """{"alias":"xor#universal","id":"${active.assetDefinition}","spec":{"scale":${active.scale}}}"""
                        "/v1/parameters" ->
                            """{"custom":{"root_fees_v1":{"id":"root_fees_v1","payload":{
                            "fee_asset_id":"${active.feeAssetDefinition}","base_fee":"0","per_byte_fee":"0",
                            "per_gas_unit_fee":"0.00005","per_instruction_fee":"${active.perInstructionFee}"}}}}"""
                        // Only a verified ledger that records keys is asked about the sender.
                        "/v1/accounts/" + URLEncoder.encode(payment.authority, "UTF-8") -> {
                            assertTrue(commits(name))
                            assertEquals("$origin/v1/accounts/capabilities", origins.takeLast(5).first())
                            account
                        }
                        else -> error("unexpected request")
                    }
                    raw?.let { JsonParser.parseString(it).asJsonObject }
                }, { clock })
                assertEquals("0.01", runBlocking { adapter.quote(payment) })
                val signed = runBlocking {
                    adapter.prepare(payment, "0.01") { IrohaConnectCrypto.ed25519Sign(signer.privateKey, it) }
                }
                assertEquals(transactionHashes[name], signed.hashHex)
                assertEquals(if (commits(name)) 15 else 12, origins.size)
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { adapter.prepare(payment, "0.02") { error("must not sign changed fee") } }
                }
                if (commits(name)) {
                    // Until the ledger holds the sender's key, or knows the sender at all, the payment also writes the key.
                    for (answer in listOf(null, """{"controller":{"status":"absent"}}""")) {
                        account = answer
                        assertEquals("0.01715", runBlocking { adapter.quote(payment) })
                        assertThrows(IllegalArgumentException::class.java) {
                            runBlocking { adapter.prepare(payment, "0.01") { error("the node refuses this fee limit") } }
                        }
                        val first = runBlocking {
                            adapter.prepare(payment, "0.01715") { IrohaConnectCrypto.ed25519Sign(signer.privateKey, it) }
                        }
                        assertEquals("89c14c01804c189e687e0246a57eba4562bacd9ee639689fce4fcbbae4d44103", first.hashHex)
                    }
                    account = """{"controller":{"status":"recorded"}}"""
                }
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking {
                        adapter.prepare(payment, "0.01") {
                            active = terms.copy(scale = 10)
                            IrohaConnectCrypto.ed25519Sign(signer.privateKey, it)
                        }
                    }
                }
                // The pinned genesis with the other data model, or a foreign prefix, is no ledger the wallet signs for.
                for (changed in listOf(terms.copy(prefix = 0), terms.copy(dataModelVersion = 9 - terms.dataModelVersion))) {
                    active = changed
                    assertThrows(IllegalArgumentException::class.java) { runBlocking { adapter.quote(payment) } }
                }
            }
        } finally {
            signer.privateKey.fill(0)
            signer.chainCode.fill(0)
        }
    }

    @Test
    fun minamotoRelayChecksOnlyThePinnedLedgerWithoutSharingAnySessionFields() {
        val expected = IrohaConnectProfiles.nexus
        val other = IrohaConnectProfiles.taira
        fun verify(id: String, prefix: Int): Boolean {
            val service = StagedIrohaNativePayments({ url ->
                assertEquals("https://minamoto.sora.org/v1/accounts/capabilities", url)
                JsonParser.parseString("""{"network_id":"$id","network_prefix":$prefix}""").asJsonObject
            })
            return runBlocking { service.verifyMinamotoRelay() }
        }
        assertEquals(true, verify(expected.networkId.literal, expected.networkPrefix))
        assertEquals(false, verify(other.networkId.literal, expected.networkPrefix))
        assertEquals(false, verify(expected.networkId.literal, other.networkPrefix))
    }
}
