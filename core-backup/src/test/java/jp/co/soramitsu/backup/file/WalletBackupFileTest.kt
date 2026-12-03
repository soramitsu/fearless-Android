package jp.co.soramitsu.backup.file

import com.google.gson.JsonParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WalletBackupFileTest {
    private val payload = "public synthetic recovery material".toByteArray()
    private val one = byteArrayOf(1)
    private val two = byteArrayOf(2)
    private val secret = ByteArray(32) { it.toByte() }

    @Test fun independentRecipientsAndPortablePassphrase() {
        val other = secret.reversedArray()
        val file = WalletBackupFile.create().use {
            it.addKey(one, secret)
            it.addKey(two, other)
            it.addPassphrase("Re\u0301cupe\u0301ration du portefeuille".toCharArray())
            assertEquals(2, it.credentialIds.size)
            assertTrue(it.hasPassphrase)
            val bytes = it.seal(payload)
            assertFalse(bytes.toString(Charsets.UTF_8).contains(payload.toString(Charsets.UTF_8)))
            WalletBackupFile.parse(bytes)
        }
        assertEquals(2, file.credentialIds.size)
        assertTrue(file.hasPassphrase)
        assertArrayEquals(payload, file.unlockKey(one, secret))
        assertArrayEquals(payload, file.unlockKey(two, other))
        assertArrayEquals(payload, file.unlockPassphrase("Récupération du portefeuille".toCharArray()))
        assertThrows(Exception::class.java) { file.unlockKey(two, secret) }
        assertThrows(Exception::class.java) { file.unlockPassphrase("Wrong secret here".toCharArray()) }
    }

    @Test fun addingSpareRetainsEveryOriginalMethodAndLeavesOriginalUsable() {
        val passphrase = "Spare key recovery phrase".toCharArray()
        val originalBytes = WalletBackupFile.create().use {
            repeat(WalletBackupFile.MAX_KEYS - 1) { i -> it.addKey(byteArrayOf(i.toByte()), secret) }
            it.addPassphrase(passphrase)
            it.seal(payload)
        }
        val original = WalletBackupFile.parse(originalBytes)
        val spare = byteArrayOf(99)
        val spareSecret = secret.reversedArray()

        original.draftWithKey(one, secret).use {
            assertThrows(Exception::class.java) { it.addKey(one, secret) }
            assertThrows(Exception::class.java) { it.addPassphrase(passphrase) }
        }
        val revised = original.draftWithPassphrase(passphrase).use {
            assertArrayEquals(original.salt, it.salt)
            it.addKey(spare, spareSecret)
            assertThrows(Exception::class.java) { it.addKey(byteArrayOf(100), secret) }
            WalletBackupFile.parse(it.sealOriginal())
        }

        assertEquals(WalletBackupFile.MAX_KEYS, revised.credentialIds.size)
        assertArrayEquals(payload, revised.unlockKey(spare, spareSecret))
        original.credentialIds.forEach { id -> assertArrayEquals(payload, revised.unlockKey(id, secret)) }
        assertArrayEquals(payload, revised.unlockPassphrase(passphrase))
        assertArrayEquals(payload, original.unlockKey(one, secret))
        assertThrows(Exception::class.java) { original.unlockKey(spare, spareSecret) }
    }

    @Test fun editingRequiresWholeFileAuthenticationAndAnOpenOriginal() {
        val original = WalletBackupFile.create().use {
            it.addKey(one, secret)
            it.addKey(two, secret.reversedArray())
            JsonParser.parseString(it.seal(payload).toString(Charsets.UTF_8)).asJsonObject
        }
        val file = WalletBackupFile.parse(original.toString().toByteArray())
        assertThrows(Exception::class.java) { file.draftWithKey(one, secret.reversedArray()) }
        val closed = file.draftWithKey(one, secret)
        closed.close()
        assertThrows(Exception::class.java) { closed.sealOriginal() }
        WalletBackupFile.create().use {
            assertThrows(Exception::class.java) { it.sealOriginal() }
        }
        original.getAsJsonArray("recipients").remove(1)
        val tampered = WalletBackupFile.parse(original.toString().toByteArray())
        assertThrows(Exception::class.java) { tampered.draftWithKey(one, secret) }
    }

    @Test fun spareValidationSeesAuthenticatedPlaintextAndErasesItEvenWhenItRejectsTheFile() {
        val phrase = "Public test passphrase".toCharArray()
        val file = WalletBackupFile.create().use {
            it.addKey(one, secret)
            it.addPassphrase(phrase)
            WalletBackupFile.parse(it.seal(payload))
        }
        val inspected = mutableListOf<ByteArray>()
        val reject: (ByteArray) -> Unit = {
            assertArrayEquals(payload, it)
            inspected.add(it)
            throw IllegalArgumentException("Unsupported wallet")
        }
        assertThrows(IllegalArgumentException::class.java) { file.draftWithKey(one, secret, reject) }
        assertThrows(IllegalArgumentException::class.java) { file.draftWithPassphrase(phrase, reject) }
        assertEquals(2, inspected.size)
        inspected.forEach { assertArrayEquals(ByteArray(payload.size), it) }
        assertArrayEquals(payload, file.unlockPassphrase(phrase))
    }

    @Test fun authenticatesAllRecipientsEvenWhenUsingSurvivingKey() {
        val file = WalletBackupFile.create().use {
            it.addKey(one, secret)
            it.addKey(two, secret.reversedArray())
            JsonParser.parseString(it.seal(payload).toString(Charsets.UTF_8)).asJsonObject
        }
        val rows = file.getAsJsonArray("recipients")
        val second = rows.remove(1)
        fun unlock() = WalletBackupFile.parse(file.toString().toByteArray()).unlockKey(one, secret)
        assertThrows(Exception::class.java) { unlock() }
        val first = rows.remove(0)
        rows.add(second)
        rows.add(first)
        assertThrows(Exception::class.java) { unlock() }
        rows.add(second)
        assertThrows(Exception::class.java) { WalletBackupFile.parse(file.toString().toByteArray()) }
    }

    @Test fun rejectsInvalidOrOverLimitMethodsAndWipesClosedDraft() {
        val draft = WalletBackupFile.create()
        assertThrows(Exception::class.java) { draft.seal(payload) }
        assertThrows(Exception::class.java) { draft.addPassphrase("short".toCharArray()) }
        repeat(WalletBackupFile.MAX_KEYS) { draft.addKey(byteArrayOf(it.toByte()), secret) }
        assertThrows(Exception::class.java) { draft.addKey(byteArrayOf(42), secret) }
        assertEquals(WalletBackupFile.MAX_KEYS, WalletBackupFile.parse(draft.seal(payload)).credentialIds.size)
        draft.close()
        assertThrows(Exception::class.java) { draft.seal(payload) }
        WalletBackupFile.create().use {
            it.addKey(one, secret)
            assertThrows(Exception::class.java) { it.addKey(one.copyOf(), secret) }
            assertThrows(Exception::class.java) { it.addKey(byteArrayOf(), secret) }
            assertThrows(Exception::class.java) { it.addKey(two, byteArrayOf(0)) }
        }
    }

    @Test fun nativeEnvelopeCompatibilityAndParserBounds() {
        // The native Mac encoder generated this file from a public BIP-39 test vector.
        val bytes = javaClass.getResourceAsStream("/native-backup-vector.json")!!.use { it.readBytes() }
        val file = WalletBackupFile.parse(bytes)
        val decoded = file.unlockPassphrase("Encrypted backup fixture".toCharArray())
        assertTrue(decoded.toString(Charsets.UTF_8).contains("abandon"))
        val json = bytes.toString(Charsets.UTF_8).trim()
        assertThrows(Exception::class.java) { WalletBackupFile.parse((json + "{}").toByteArray()) }
        assertThrows(Exception::class.java) { WalletBackupFile.parse(json.replaceFirst("{", "{\"version\":1,").toByteArray()) }
        assertThrows(Exception::class.java) { WalletBackupFile.parse(ByteArray(WalletBackupFile.MAX_FILE_BYTES + 1)) }
    }
}
