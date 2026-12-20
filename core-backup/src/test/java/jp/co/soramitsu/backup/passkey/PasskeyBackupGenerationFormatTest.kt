package jp.co.soramitsu.backup.passkey

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

class PasskeyBackupGenerationFormatTest {
    private val format = PasskeyBackupGenerationFormat

    @Test
    fun `independent Node vector is reproduced and decrypts`() {
        val generation = GenerationFixture.generation()
        val bytes = format.encode(generation)
        assertEquals(527, bytes.size)
        assertEquals("ca21af5ce35bba33ed6b523dfafc0b9b5f28a04391727c037c3f25773066b36b", format.sha256(bytes))
        assertArrayEquals(GenerationFixture.bytes, bytes)
        assertArrayEquals(
            Base64.getUrlDecoder().decode(GenerationFixture.json["wrapperBase64Url"].asString),
            PasskeyBackupCredentialKeyWrapper().encodeRecord(generation.wrappers.single())
        )
        val decoded = format.decode(bytes, generation.context, GenerationFixture.digest, GenerationFixture.wallet)
        assertArrayEquals(bytes, format.encode(decoded))
        assertArrayEquals(generation.envelope.encryptedPayload, decoded.envelope.encryptedPayload)
        val record = decoded.wrappers.single()
        val key = PasskeyBackupCredentialKeyWrapper().unwrap(record, ByteArray(32) { 0x66 }, record.context)
        try {
            assertArrayEquals(ByteArray(32) { 0x77 }, key)
            assertArrayEquals(
                "cross-platform-passkey-backup".toByteArray(),
                AesGcmPasskeyBackupEnvelopeCryptography().decrypt(decoded.envelope.encryptedPayload, decoded.envelope.metadata, key)
            )
        } finally {
            key.fill(0)
        }
    }

    @Test
    fun `a copy of the file names no Google account storage key or wallet`() {
        val longName = "é".repeat(120) + "@example.com"
        val files = listOf(GenerationFixture.bytes, format.encode(GenerationFixture.generation(credentials = 32)))
        for (file in files) {
            val text = String(file, Charsets.ISO_8859_1)
            for (secret in listOf(GenerationFixture.json["v1AccountName"].asString, longName, "wallet-1234", "wallet-001")) {
                val utf8 = String(secret.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
                assertFalse("file contains $secret", text.contains(utf8))
            }
        }
        // The v1 file the old encoder wrote, byte for byte, held all three.
        val v1 = String(Base64.getUrlDecoder().decode(GenerationFixture.v1Json["encodedBase64Url"].asString), Charsets.ISO_8859_1)
        listOf("alice@example.com", "wallet-1234", "wallet-001").forEach { assertTrue(v1.contains(it)) }
    }

    @Test
    fun `the reader's wallet is bound by unwrap and decryption`() {
        val bytes = GenerationFixture.bytes
        val right = GenerationFixture.wallet
        for (wrong in listOf(
            PasskeyBackupExpectedWalletIdentity("wallet-9999", right.walletId, right.publicIdentitySha256),
            PasskeyBackupExpectedWalletIdentity(right.storageKey, "wallet-009", right.publicIdentitySha256)
        )) {
            // The bytes name no wallet, so a wrong one still parses; it cannot open the key or the envelope.
            val decoded = format.decode(bytes, GenerationFixture.context, GenerationFixture.digest, wrong)
            assertArrayEquals(bytes, format.encode(decoded))
            val record = decoded.wrappers.single()
            fails { PasskeyBackupCredentialKeyWrapper().unwrap(record, ByteArray(32) { 0x66 }, record.context) }
            fails {
                AesGcmPasskeyBackupEnvelopeCryptography()
                    .decrypt(decoded.envelope.encryptedPayload, decoded.envelope.metadata, ByteArray(32) { 0x77 })
            }
        }
    }

    @Test
    fun `digest and every expected context dimension are bound`() {
        val context = GenerationFixture.context
        val wallet = GenerationFixture.wallet
        val otherId = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 0x12 })
        for (other in listOf(
            context.copy(ownerSubject = "owner:$otherId"), context.copy(backupNamespace = "backup:$otherId"),
            context.copy(generationId = otherId), context.copy(parentHeadRevision = 5),
            context.copy(parentHeadSha256 = "bb".repeat(32)), context.copy(keyEpoch = 8),
            context.copy(storageAccountBinding = "bb".repeat(32))
        )) {
            fails { format.decode(GenerationFixture.bytes, other, GenerationFixture.digest, wallet) }
            fails { format.requireCanonical(GenerationFixture.bytes, other, GenerationFixture.digest) }
        }
        fails { format.decode(GenerationFixture.bytes, context, "00".repeat(32), wallet) }
        fails { format.decode(GenerationFixture.bytes, context, GenerationFixture.digest.uppercase(), wallet) }
    }

    @Test
    fun `all truncations trailing data oversized length and invalid UTF8 reject before use`() {
        val bytes = GenerationFixture.bytes
        val wallet = GenerationFixture.wallet
        for (length in bytes.indices) {
            val truncated = bytes.copyOf(length)
            fails { format.decode(truncated, GenerationFixture.context, format.sha256(truncated), wallet) }
            fails { format.requireCanonical(truncated, GenerationFixture.context, format.sha256(truncated)) }
        }
        val variants = listOf(
            bytes + 0,
            bytes.copyOf().also { it[0] = 0 },
            bytes.copyOf().also { it[11] = 1 },
            bytes.copyOf().also { ByteBuffer.wrap(it, 12, 4).putInt(Int.MAX_VALUE) },
            bytes.copyOf().also { it[16] = 0xff.toByte() },
            bytes.copyOf().also { it[it.size - 136 + 11] = 1 },
            ByteArray(format.MAX_BYTES + 1)
        )
        variants.forEach {
            fails { format.decode(it, GenerationFixture.context, format.sha256(it), wallet) }
            fails { format.requireCanonical(it, GenerationFixture.context, format.sha256(it)) }
        }
    }

    @Test
    fun `an FPBKGEN1 file is refused`() {
        val v1 = Base64.getUrlDecoder().decode(GenerationFixture.v1Json["encodedBase64Url"].asString)
        val digest = GenerationFixture.v1Json["sha256"].asString
        fails { format.decode(v1, GenerationFixture.context, digest, GenerationFixture.wallet) }
        fails { format.requireCanonical(v1, GenerationFixture.context, digest) }
        val v1Wrapper = Base64.getUrlDecoder().decode(GenerationFixture.v1Json["wrapperBase64Url"].asString)
        fails { PasskeyBackupCredentialKeyWrapper().requireCanonicalRecord(v1Wrapper) }
    }

    @Test
    fun `genesis parent invariant canonical IDs and epoch are enforced`() {
        val context = GenerationFixture.context
        val genesis = context.copy(parentHeadRevision = 0, parentHeadSha256 = null, keyEpoch = 1)
        assertEquals(null, genesis.parentHeadSha256)
        val first = PasskeyBackupGeneration(
            genesis, GenerationFixture.generation().envelope,
            listOf(GenerationFixture.wrapper(GenerationFixture.json["credentialId"].asString, epoch = 1))
        )
        val firstBytes = format.encode(first)
        assertEquals(genesis, format.decode(firstBytes, genesis, format.sha256(firstBytes), GenerationFixture.wallet).context)
        listOf(-1L, 0L).forEach { epoch -> fails { context.copy(keyEpoch = epoch) } }
        fails { context.copy(parentHeadRevision = -1) }
        fails { context.copy(parentHeadRevision = 0) }
        fails { context.copy(parentHeadSha256 = null) }
        fails { context.copy(generationId = context.generationId + "=") }
        fails { context.copy(backupNamespace = context.ownerSubject) }
        fails { context.copy(ownerSubject = "owner:" + "_".repeat(43)) }
    }

    @Test
    fun `wrapper list is sorted copied and rejects duplicates or mismatched context`() {
        val one = GenerationFixture.generation()
        val second = GenerationFixture.wrapper("IyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyMjIyM")
        val input = mutableListOf(second, one.wrappers.single())
        val two = PasskeyBackupGeneration(one.context, one.envelope, input)
        input.clear()
        assertEquals(2, two.wrappers.size)
        assertTrue(two.wrappers[0].context.credentialId < two.wrappers[1].context.credentialId)
        fails { (two.wrappers as MutableList).clear() }
        fails { PasskeyBackupGeneration(one.context, one.envelope, listOf(one.wrappers[0], one.wrappers[0])) }
        fails { PasskeyBackupGeneration(one.context, one.envelope, emptyList()) }
        fails { PasskeyBackupGeneration(one.context.copy(keyEpoch = 8), one.envelope, one.wrappers) }
        fails { PasskeyBackupGeneration(one.context, one.envelope, List(33) { one.wrappers[0] }) }
        val otherWallet = GenerationFixture.wrapper(
            GenerationFixture.json["credentialId"].asString, testGenerationMetadata(storageKey = "wallet-9999")
        )
        fails { PasskeyBackupGeneration(one.context, one.envelope, listOf(otherWallet)) }
        val encoded = format.encode(two)
        val entryBytes = 4 + 43 + 4 + 136
        val prefix = encoded.copyOfRange(0, encoded.size - entryBytes * 2)
        val first = encoded.copyOfRange(prefix.size, prefix.size + entryBytes)
        val last = encoded.copyOfRange(prefix.size + entryBytes, encoded.size)
        for (altered in listOf(prefix + last + first, prefix + first + first)) {
            fails { format.decode(altered, one.context, format.sha256(altered), GenerationFixture.wallet) }
            fails { format.requireCanonical(altered, one.context, format.sha256(altered)) }
        }
    }

    @Test
    fun `full envelope and maximum wrapper list fit the generation bound`() {
        val one = GenerationFixture.generation()
        val metadata = one.envelope.metadata
        val plaintext = ByteArray(256 * 1024 - 44) { 1 }
        val envelope = AesGcmPasskeyBackupEnvelopeCryptography().encrypt(plaintext, metadata, ByteArray(32) { 0x77 })
        val maximum = PasskeyBackupGeneration(
            one.context, PasskeyBackupGenerationEnvelope(metadata, envelope), GenerationFixture.generation(credentials = 32).wrappers
        )
        val encoded = format.encode(maximum)
        assertEquals(262_144, envelope.size)
        assertTrue(encoded.size > 262_144 && encoded.size <= 524_288)
        val decoded = format.decode(encoded, one.context, format.sha256(encoded), GenerationFixture.wallet)
        assertArrayEquals(envelope, decoded.envelope.encryptedPayload)
        assertEquals(32, decoded.wrappers.size)
        assertEquals(262_144, GoogleDriveHttpRequest("GET", "https://example.invalid").maxResponseBytes)
        assertEquals(524_288, GoogleDriveHttpRequest("GET", "https://example.invalid", maxResponseBytes = format.MAX_BYTES).maxResponseBytes)
    }

    @Test
    fun `binding is stable subject based and records do not disclose metadata in descriptions`() {
        assertEquals("a5b6fab414ef8a7721025c657815ec11b8723cfdc62ec716623270b6caacb490", format.storageAccountBinding("google-subject-123"))
        assertFalse(format.storageAccountBinding("other-subject") == GenerationFixture.context.storageAccountBinding)
        fails { format.storageAccountBinding("alice@example.com") }
        assertFalse(GenerationFixture.context.toString().contains("owner:"))
        val generation = GenerationFixture.generation()
        for (described in listOf(generation, generation.envelope, generation.envelope.metadata, generation.wrappers.single())) {
            assertFalse(described.toString().contains("wallet-"))
        }
    }

    private fun fails(block: () -> Unit) = assertTrue(runCatching(block).isFailure)
}

internal object GenerationFixture {
    val json: JsonObject = load("/passkey-generation-v2.json")
    val v1Json: JsonObject = load("/passkey-generation-v1.json")
    val bytes: ByteArray get() = Base64.getUrlDecoder().decode(json["encodedBase64Url"].asString)
    val digest: String get() = json["sha256"].asString
    val context: PasskeyBackupGeneration.Context get() = json["context"].asJsonObject.let {
        PasskeyBackupGeneration.Context(
            it["ownerSubject"].asString, it["backupNamespace"].asString, it["generationId"].asString,
            it["parentHeadRevision"].asString.toLong(), it["parentHeadSha256"].asString,
            it["keyEpoch"].asString.toLong(), it["storageAccountBinding"].asString
        )
    }
    val wallet: PasskeyBackupExpectedWalletIdentity get() = json["wallet"].asJsonObject.let {
        PasskeyBackupExpectedWalletIdentity(it["storageKey"].asString, it["walletId"].asString, "b".repeat(64))
    }
    val metadata: PasskeyBackupGenerationEnvelopeMetadata get() = PasskeyBackupGenerationEnvelopeMetadata(
        wallet.storageKey, wallet.walletId, json["createdAtMillis"].asString.toLong(), json["schemaVersion"].asInt
    )

    /** The vector's generation, or one whose [credentials] wrappers use IDs of 32 repeated bytes 1, 2, .... */
    fun generation(credentials: Int = 0): PasskeyBackupGeneration {
        val payload = Base64.getUrlDecoder().decode(json["envelopeBase64Url"].asString)
        val envelope = PasskeyBackupGenerationEnvelope(metadata, payload)
        val wrappers = if (credentials == 0) {
            listOf(wrapper(json["credentialId"].asString))
        } else {
            (1..credentials).map { wrapper(identifier(it)) }
        }
        return PasskeyBackupGeneration(context, envelope, wrappers)
    }

    private fun identifier(fill: Int): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { fill.toByte() })

    fun wrapper(
        credential: String,
        metadata: PasskeyBackupGenerationEnvelopeMetadata = this.metadata,
        epoch: Long = context.keyEpoch
    ): PasskeyBackupCredentialKeyWrapperRecord {
        val wrapperContext = PasskeyBackupKeyWrapperContext(context.ownerSubject, credential, epoch, metadata)
        return PasskeyBackupCredentialKeyWrapper().wrapWithParameters(
            ByteArray(32) { 0x77 }, ByteArray(32) { 0x66 }, ByteArray(32) { 0x33 },
            ByteArray(32) { 0x44 }, ByteArray(12) { 0x55 }, wrapperContext
        )
    }

    private fun load(name: String): JsonObject = requireNotNull(javaClass.getResourceAsStream(name))
        .bufferedReader().use { JsonParser.parseReader(it).asJsonObject }
}
