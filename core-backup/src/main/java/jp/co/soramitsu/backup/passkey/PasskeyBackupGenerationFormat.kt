package jp.co.soramitsu.backup.passkey

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64

/**
 * Canonical FPBKGEN2 bytes. They hold no Google account name, storage key or wallet ID: a reader
 * supplies the wallet from its authenticated head. Digest/context validation does not unwrap a key
 * or decrypt a backup.
 */
object PasskeyBackupGenerationFormat {
    const val MAX_BYTES = 512 * 1024
    private const val VERSION = 2
    private const val HEX_RADIX = 16
    private const val IDENTIFIER_BYTES = 32
    private const val SHA256_HEX_LENGTH = 64
    private const val MAX_STRING_BYTES = 2048
    private const val MAX_WRAPPER_BYTES = 8192
    private val MAGIC = "FPBKGEN2".toByteArray(Charsets.US_ASCII)
    private val HEX = Regex("^[0-9a-f]{64}$")
    private val ID = Regex("^[A-Za-z0-9_-]{43}$")

    fun encode(generation: PasskeyBackupGeneration): ByteArray {
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { data ->
            data.write(MAGIC)
            data.writeInt(VERSION)
            data.writeContext(generation.context)
            val envelope = generation.envelope
            data.writeLong(envelope.metadata.createdAtMillis)
            data.writeInt(envelope.metadata.schemaVersion)
            data.writeBytesWithLength(envelope.encryptedPayload)
            data.writeInt(generation.wrappers.size)
            val wrapper = PasskeyBackupCredentialKeyWrapper()
            generation.wrappers.forEach {
                data.writeText(it.context.credentialId)
                data.writeBytesWithLength(wrapper.encodeRecord(it))
            }
        }
        return output.toByteArray().also { require(it.size <= MAX_BYTES) { "Generation is too large" } }
    }

    /**
     * Checks exact canonical bytes against a context and digest. The bytes name no wallet, so the
     * check needs none; a platform-local journal uses it before it holds a wallet identity.
     */
    fun requireCanonical(
        encoded: ByteArray,
        expectedContext: PasskeyBackupGeneration.Context,
        expectedSha256: String
    ) {
        parse(encoded, expectedContext, expectedSha256)
    }

    /**
     * Caller must obtain the context and digest from its authenticated head or durable candidate
     * journal, and [expectedWallet] from that head or its own expected wallet. A wrong wallet still
     * decodes; it fails at unwrap and decryption, which bind it.
     */
    fun decode(
        encoded: ByteArray,
        expectedContext: PasskeyBackupGeneration.Context,
        expectedSha256: String,
        expectedWallet: PasskeyBackupExpectedWalletIdentity
    ): PasskeyBackupGeneration {
        val parsed = parse(encoded, expectedContext, expectedSha256)
        val metadata = PasskeyBackupGenerationEnvelopeMetadata(
            expectedWallet.storageKey, expectedWallet.walletId, parsed.createdAtMillis, parsed.schemaVersion
        )
        val codec = PasskeyBackupCredentialKeyWrapper()
        val wrappers = parsed.wrappers.map { (credentialId, record) ->
            val expected = PasskeyBackupKeyWrapperContext(
                parsed.context.ownerSubject, credentialId, parsed.context.keyEpoch, metadata
            )
            codec.decodeRecord(record, expected)
        }
        return PasskeyBackupGeneration(parsed.context, PasskeyBackupGenerationEnvelope(metadata, parsed.payload), wrappers)
    }

    private class Parsed(
        val context: PasskeyBackupGeneration.Context,
        val createdAtMillis: Long,
        val schemaVersion: Int,
        val payload: ByteArray,
        val wrappers: List<Pair<String, ByteArray>>
    )

    private fun parse(
        encoded: ByteArray,
        expectedContext: PasskeyBackupGeneration.Context,
        expectedSha256: String
    ): Parsed {
        require(encoded.size in 1..MAX_BYTES) { "Invalid generation size" }
        requireSha256(expectedSha256)
        val snapshot = encoded.copyOf()
        require(sha256(snapshot) == expectedSha256) { "Generation digest mismatch" }
        return DataInputStream(ByteArrayInputStream(snapshot)).use { data ->
            require(data.readExact(MAGIC.size).contentEquals(MAGIC) && data.readInt() == VERSION) {
                "Invalid generation format"
            }
            val context = data.readContext()
            require(context == expectedContext) { "Generation context mismatch" }
            val createdAt = PasskeyBackupContract.requireCreatedAtMillis(data.readLong())
            val schema = data.readInt()
            require(schema == PasskeyBackupContract.SCHEMA_VERSION) { "Unsupported passkey backup schemaVersion: $schema" }
            val payload = data.readBytesWithLength(MAX_BYTES)
            PasskeyBackupContract.requireEncryptedPayload(payload)
            PasskeyBackupEnvelopeV1Format.requireCanonical(payload)
            val wrappers = data.readWrapperEntries()
            require(data.read() == -1) { "Trailing generation bytes" }
            Parsed(context, createdAt, schema, payload, wrappers)
        }
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    fun storageAccountBinding(googleSubject: String): String {
        GoogleDriveVerifiedIdentity.requireSubject(googleSubject)
        return sha256("FPBK-GOOGLE-SUB-v1\u0000".toByteArray(Charsets.US_ASCII) + googleSubject.toByteArray(Charsets.US_ASCII))
    }

    internal fun requireSha256(value: String) {
        require(value.length == SHA256_HEX_LENGTH && HEX.matches(value)) { "Invalid generation digest" }
    }

    internal fun requireIdentifier(value: String, prefix: String = "") {
        require(value.startsWith(prefix)) { "Invalid generation identifier" }
        val raw = value.removePrefix(prefix)
        require(ID.matches(raw)) { "Invalid generation identifier" }
        val bytes = Base64.getUrlDecoder().decode(raw)
        require(bytes.size == IDENTIFIER_BYTES && Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) == raw) {
            "Noncanonical generation identifier"
        }
    }

    private fun DataOutputStream.writeContext(context: PasskeyBackupGeneration.Context) {
        writeText(context.ownerSubject)
        writeText(context.backupNamespace)
        writeText(context.generationId)
        writeLong(context.parentHeadRevision)
        writeByte(if (context.parentHeadSha256 == null) 0 else 1)
        context.parentHeadSha256?.let { write(hexBytes(it)) }
        writeLong(context.keyEpoch)
        write(hexBytes(context.storageAccountBinding))
    }

    private fun DataInputStream.readContext(): PasskeyBackupGeneration.Context {
        val owner = readText()
        val namespace = readText()
        val generationId = readText()
        val parentRevision = readLong()
        val parentPresent = readUnsignedByte()
        require(parentPresent in 0..1) { "Invalid generation parent marker" }
        val parent = if (parentPresent == 1) readExact(IDENTIFIER_BYTES).toHex() else null
        return PasskeyBackupGeneration.Context(
            owner, namespace, generationId, parentRevision, parent, readLong(), readExact(IDENTIFIER_BYTES).toHex()
        )
    }

    private fun DataInputStream.readWrapperEntries(): List<Pair<String, ByteArray>> {
        val count = readInt()
        require(count in 1..PasskeyBackupGeneration.MAX_CREDENTIALS) { "Invalid generation wrapper count" }
        val codec = PasskeyBackupCredentialKeyWrapper()
        var previousId: String? = null
        return List(count) {
            val id = requireWrapperCredentialId(readText())
            require(previousId == null || id > requireNotNull(previousId)) { "Noncanonical generation wrapper order" }
            previousId = id
            id to readBytesWithLength(MAX_WRAPPER_BYTES).also(codec::requireCanonicalRecord)
        }
    }

    private fun DataOutputStream.writeText(text: String) {
        val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        val buffer = encoder.encode(CharBuffer.wrap(text))
        require(buffer.remaining() <= MAX_STRING_BYTES) { "Generation string is too long" }
        writeBytesWithLength(ByteArray(buffer.remaining()).also(buffer::get))
    }

    private fun DataInputStream.readText(): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(readBytesWithLength(MAX_STRING_BYTES))).toString()

    private fun DataOutputStream.writeBytesWithLength(bytes: ByteArray) {
        require(bytes.size <= MAX_BYTES) { "Generation field is too large" }
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readBytesWithLength(maximum: Int): ByteArray {
        val count = readInt()
        require(count in 1..maximum && count <= available()) { "Invalid generation field length" }
        return readExact(count)
    }

    private fun DataInputStream.readExact(count: Int): ByteArray = ByteArray(count).also(::readFully)
    private fun hexBytes(value: String): ByteArray = value.chunked(2).map { it.toInt(HEX_RADIX).toByte() }.toByteArray()
    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
