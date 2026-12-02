package jp.co.soramitsu.backup.file

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.StringReader
import java.io.StringWriter
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Version 1 native Fearless file envelope. The encrypted wallet payload is platform-specific. */
class WalletBackupFile private constructor(
    private val fileSalt: ByteArray,
    private val recipients: List<Recipient>,
    private val ciphertext: ByteArray
) {
    val salt get() = fileSalt.copyOf()
    val credentialIds get() = recipients.filter { it.isKey }.map { it.id.copyOf() }
    val hasPassphrase get() = recipients.any { !it.isKey }

    fun unlockKey(credentialId: ByteArray, secret: ByteArray): ByteArray {
        require(credentialId.isNotEmpty())
        return withContentKey(credentialId, secret, ::plaintext)
    }

    fun unlockPassphrase(passphrase: CharArray) = withPassphraseKey(passphrase, ::plaintext)

    fun draftWithKey(
        credentialId: ByteArray,
        secret: ByteArray,
        validatePayload: (ByteArray) -> Unit = {}
    ): Draft {
        require(credentialId.isNotEmpty())
        return withContentKey(credentialId, secret) { authenticatedDraft(it, validatePayload) }
    }

    fun draftWithPassphrase(passphrase: CharArray, validatePayload: (ByteArray) -> Unit = {}): Draft =
        withPassphraseKey(passphrase) { authenticatedDraft(it, validatePayload) }

    private fun plaintext(key: ByteArray) = open(key, header(fileSalt, recipients), ciphertext)

    private fun authenticatedDraft(key: ByteArray, validatePayload: (ByteArray) -> Unit): Draft {
        val bytes = plaintext(key)
        try {
            validatePayload(bytes)
        } finally {
            bytes.fill(0)
        }
        return Draft(this, key.copyOf())
    }

    private inline fun <T> withPassphraseKey(passphrase: CharArray, use: (ByteArray) -> T): T {
        require(hasPassphrase)
        val secret = derivePassphrase(passphrase, fileSalt)
        return try {
            withContentKey(byteArrayOf(), secret, use)
        } finally {
            secret.fill(0)
        }
    }

    private inline fun <T> withContentKey(
        id: ByteArray,
        secret: ByteArray,
        use: (ByteArray) -> T
    ): T {
        require(secret.size == KEY_BYTES)
        val recipient = requireNotNull(recipients.singleOrNull { it.id.contentEquals(id) })
        val context = context(fileSalt, id)
        val key = withWrappingKey(secret, context) { open(it, context, recipient.wrapped) }
        return try {
            use(key)
        } finally {
            key.fill(0)
        }
    }

    /** A single backup in progress. Closing it erases the content key. */
    class Draft internal constructor(private val original: WalletBackupFile?, private val key: ByteArray) : Closeable {
        private val fileSalt = original?.fileSalt ?: random(KEY_BYTES)
        private val recipients = original?.recipients?.toMutableList() ?: mutableListOf()
        private var closed = false
        val salt get() = fileSalt.copyOf()

        @get:Synchronized
        val credentialIds get() = recipients.filter { it.isKey }.map { it.id.copyOf() }

        @get:Synchronized
        val hasPassphrase get() = recipients.any { !it.isKey }

        @Synchronized
        fun addKey(credentialId: ByteArray, secret: ByteArray) {
            require(credentialId.size in 1..MAX_ID_BYTES && credentialIds.size < MAX_KEYS)
            add(credentialId, secret)
        }

        @Synchronized
        fun addPassphrase(passphrase: CharArray) {
            require(Character.codePointCount(passphrase, 0, passphrase.size) >= MIN_PASSPHRASE_CHARACTERS && !hasPassphrase)
            val secret = derivePassphrase(passphrase, fileSalt)
            try {
                add(byteArrayOf(), secret)
            } finally {
                secret.fill(0)
            }
        }

        private fun add(id: ByteArray, secret: ByteArray) {
            check(!closed)
            require(secret.size == KEY_BYTES && recipients.none { it.id.contentEquals(id) })
            val context = context(fileSalt, id)
            val wrapped = withWrappingKey(secret, context) { wrappingKey ->
                val box = encrypt(wrappingKey, context, key)
                verify(wrappingKey, context, box, key)
                box
            }
            recipients += Recipient(id.copyOf(), wrapped)
        }

        @Synchronized
        fun sealOriginal(): ByteArray {
            check(!closed)
            val payload = checkNotNull(original).plaintext(key)
            return try {
                seal(payload)
            } finally {
                payload.fill(0)
            }
        }

        @Synchronized
        fun seal(payload: ByteArray): ByteArray {
            check(!closed)
            require(recipients.isNotEmpty() && payload.size in 1..MAX_PAYLOAD_BYTES)
            val aad = header(fileSalt, recipients)
            val ciphertext = encrypt(key, aad, payload)
            val out = StringWriter()
            JsonWriter(out).use { json ->
                json.beginObject().name("version").value(1L).name("salt").value(encode(fileSalt))
                json.name("recipients").beginArray()
                recipients.forEach {
                    json.beginObject().name("kind").value(if (it.isKey) "yubikey" else "passphrase")
                    json.name("credential").value(encode(it.id)).name("wrappedKey").value(encode(it.wrapped)).endObject()
                }
                json.endArray().name("ciphertext").value(encode(ciphertext)).endObject()
            }
            val bytes = out.toString().toByteArray(Charsets.UTF_8)
            val file = parse(bytes)
            verify(key, header(file.fileSalt, file.recipients), file.ciphertext, payload)
            return bytes
        }

        @Synchronized
        override fun close() {
            closed = true
            key.fill(0)
        }
    }

    private class Recipient(val id: ByteArray, val wrapped: ByteArray) {
        val isKey get() = id.isNotEmpty()
    }

    companion object {
        const val MAX_FILE_BYTES = 2 * 1024 * 1024
        const val MAX_KEYS = 16
        private const val MAX_PAYLOAD_BYTES = MAX_FILE_BYTES / 2
        private const val MIN_PASSPHRASE_CHARACTERS = 12
        private const val MAX_PASSPHRASE_BYTES = 1024
        private const val PBKDF2_ITERATIONS = 600_000
        private const val BASE64_INPUT_GROUP = 3
        private const val BASE64_OUTPUT_GROUP = 4
        private const val KEY_BYTES = 32
        private const val MAX_ID_BYTES = 1023
        private const val NONCE_BYTES = 12
        private const val TAG_BYTES = 16
        private const val MIN_CIPHERTEXT_BYTES = NONCE_BYTES + TAG_BYTES + 1
        private const val WRAPPED_BYTES = NONCE_BYTES + KEY_BYTES + TAG_BYTES
        private val domain = "Fearless Wallet backup v1".toByteArray()
        private val rng = SecureRandom()

        fun create() = Draft(null, random(KEY_BYTES))

        fun parse(bytes: ByteArray): WalletBackupFile {
            require(bytes.size in 1..MAX_FILE_BYTES)
            JsonReader(StringReader(bytes.toString(Charsets.UTF_8))).use { reader ->
                var salt: ByteArray? = null
                var ciphertext: ByteArray? = null
                var version: Int? = null
                var recipients: List<Recipient>? = null
                readFields(reader) { field ->
                    when (field) {
                        "version" -> {
                            require(reader.peek() == JsonToken.NUMBER)
                            version = reader.nextInt().also { require(it == 1) }
                        }
                        "salt" -> salt = readBytes(reader, KEY_BYTES..KEY_BYTES)
                        "recipients" -> recipients = readRecipients(reader)
                        "ciphertext" -> ciphertext = readBytes(reader, MIN_CIPHERTEXT_BYTES..MAX_FILE_BYTES)
                        else -> throw IllegalArgumentException("Unknown backup field")
                    }
                }
                require(version == 1 && reader.peek() == JsonToken.END_DOCUMENT)
                return WalletBackupFile(requireNotNull(salt), requireNotNull(recipients), requireNotNull(ciphertext))
            }
        }

        private fun readRecipients(reader: JsonReader): List<Recipient> {
            val list = mutableListOf<Recipient>()
            reader.beginArray()
            while (reader.hasNext()) {
                require(list.size < MAX_KEYS + 1)
                var kind: String? = null
                var id: ByteArray? = null
                var wrapped: ByteArray? = null
                readFields(reader) { field ->
                    when (field) {
                        "kind" -> kind = reader.nextString()
                        "credential" -> id = readBytes(reader, 0..MAX_ID_BYTES)
                        "wrappedKey" -> wrapped = readBytes(reader, WRAPPED_BYTES..WRAPPED_BYTES)
                        else -> throw IllegalArgumentException("Unknown recipient field")
                    }
                }
                val recipient = Recipient(requireNotNull(id), requireNotNull(wrapped))
                require(kind == if (recipient.isKey) "yubikey" else "passphrase")
                require(list.none { it.id.contentEquals(recipient.id) })
                list += recipient
            }
            reader.endArray()
            require(list.isNotEmpty() && list.count { it.isKey } <= MAX_KEYS)
            return list
        }

        private inline fun readFields(reader: JsonReader, field: (String) -> Unit) {
            val seen = mutableSetOf<String>()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                require(seen.add(name))
                field(name)
            }
            reader.endObject()
        }

        private fun encode(value: ByteArray): String = Base64.getEncoder().encodeToString(value)

        private fun readBytes(reader: JsonReader, bounds: IntRange): ByteArray {
            require(reader.peek() == JsonToken.STRING)
            val encoded = reader.nextString()
            val encodedGroups = (bounds.last + BASE64_INPUT_GROUP - 1) / BASE64_INPUT_GROUP
            require(encoded.length <= encodedGroups * BASE64_OUTPUT_GROUP)
            return Base64.getDecoder().decode(encoded).also { require(it.size in bounds) }
        }

        private fun random(size: Int) = ByteArray(size).also(rng::nextBytes)

        private fun context(salt: ByteArray, id: ByteArray) =
            domain + salt + byteArrayOf(if (id.isEmpty()) 2 else 1, (id.size ushr Byte.SIZE_BITS).toByte(), id.size.toByte()) + id

        private fun header(salt: ByteArray, recipients: List<Recipient>) = ByteArrayOutputStream().apply {
            write(domain)
            write("/payload".toByteArray())
            write(salt)
            recipients.forEach {
                write(context(salt, it.id))
                write(it.wrapped)
            }
        }.toByteArray()

        private fun derivePassphrase(chars: CharArray, salt: ByteArray): ByteArray {
            require(chars.isNotEmpty() && chars.size <= MAX_PASSPHRASE_BYTES)
            val normalized = Normalizer.normalize(java.nio.CharBuffer.wrap(chars), Normalizer.Form.NFC)
            val utf8 = normalized.toByteArray()
            try {
                require(utf8.size <= MAX_PASSPHRASE_BYTES)
            } finally {
                utf8.fill(0)
            }
            val password = normalized.toCharArray()
            val spec = PBEKeySpec(password, domain + "/passphrase".toByteArray() + salt, PBKDF2_ITERATIONS, KEY_BYTES * Byte.SIZE_BITS)
            return try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
                password.fill('\u0000')
            }
        }

        // RFC 5869 HKDF-SHA256 with empty salt and one expansion block.
        private inline fun <T> withWrappingKey(
            secret: ByteArray,
            context: ByteArray,
            use: (ByteArray) -> T
        ): T {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(ByteArray(KEY_BYTES), "HmacSHA256"))
            val prk = mac.doFinal(secret)
            try {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(context)
                mac.update(1.toByte())
                val wrapping = mac.doFinal()
                return try {
                    use(wrapping)
                } finally {
                    wrapping.fill(0)
                }
            } finally {
                prk.fill(0)
            }
        }

        private fun cipher(
            mode: Int,
            key: ByteArray,
            nonce: ByteArray,
            aad: ByteArray
        ) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * Byte.SIZE_BITS, nonce))
            updateAAD(aad)
        }

        private fun encrypt(
            key: ByteArray,
            aad: ByteArray,
            plain: ByteArray
        ): ByteArray {
            val nonce = random(NONCE_BYTES)
            return nonce + cipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plain)
        }

        private fun open(
            key: ByteArray,
            aad: ByteArray,
            box: ByteArray
        ): ByteArray = cipher(Cipher.DECRYPT_MODE, key, box.copyOfRange(0, NONCE_BYTES), aad)
            .doFinal(box, NONCE_BYTES, box.size - NONCE_BYTES)

        private fun verify(
            key: ByteArray,
            aad: ByteArray,
            box: ByteArray,
            expected: ByteArray
        ) {
            val check = open(key, aad, box)
            try {
                check(MessageDigest.isEqual(expected, check))
            } finally {
                check.fill(0)
            }
        }
    }
}
