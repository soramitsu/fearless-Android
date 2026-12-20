package jp.co.soramitsu.fearless_utils.encrypt

import jp.co.soramitsu.fearless_utils.encrypt.keypair.ECDSAUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigInteger

/**
 * Static check over every module's production sources (src/main): an ECDSA private key is never turned into
 * hex text on its way to signing. A String cannot be wiped, so a key that passes through one stays in memory
 * after the caller wipes its bytes.
 *
 * - web3j's Credentials.create(String) parses a hex key; signing paths build the credentials from the key
 *   bytes with ECKeyPair.create(ByteArray) instead.
 * - BigInteger(hex, 16) over a key's hex text; ECDSAUtils.privateKeyAsInt reads the bytes directly.
 *
 * Export screens and backup files that show or store a key as text are not signing paths and are not
 * covered here.
 */
class PrivateKeyTextGuardTest {

    private val forbidden = listOf(
        Regex("""\bCredentials\.create\((?!\s*ECKeyPair\.create\()""") to
            "web3j credentials parsed from a hex key; use Credentials.create(ECKeyPair.create(bytes))",
        Regex("""\bBigInteger\(\s*(?:Hex\.toHexString\(|[\w.]+\.toHexString\()""") to
            "a key read through hex text; use ECDSAUtils.privateKeyAsInt"
    )

    @Test
    fun `production signing paths never turn a private key into hex text`() {
        val root = repositoryRoot()
        val sources = root.listFiles().orEmpty()
            .filter { module -> File(module, "build.gradle").isFile || File(module, "build.gradle.kts").isFile }
            .flatMap { module -> File(module, "src").listFiles().orEmpty().filter(::isProductionSourceSet) }
            .flatMap { sourceSet -> sourceSet.walkTopDown().filter(::isSourceFile).toList() }
        assertTrue("found only ${sources.size} production sources under $root", sources.size > 1000)

        val violations = sources.flatMap { file ->
            val text = file.readText()
            forbidden.mapNotNull { (pattern, reason) ->
                pattern.find(text)?.let { "${file.relativeTo(root)}: ${it.value} ($reason)" }
            }
        }
        assertEquals("", violations.joinToString("\n"))
    }

    @Test
    fun `the guard recognizes each conversion and allows the byte forms`() {
        listOf(
            "Credentials.create(privateKey)",
            "Credentials.create(keypair.privateKey.toHexString())",
            "Credentials.create(keypair.privateKey.toHexString(true))",
            "BigInteger(Hex.toHexString(keypair.privateKey), 16)",
            "BigInteger(privateKeyOrSeed.toHexString(), 16)"
        ).forEach { sample -> assertTrue(sample, forbidden.any { (pattern, _) -> pattern.containsMatchIn(sample) }) }
        listOf(
            "Credentials.create(ECKeyPair.create(privateKey))",
            "BigInteger(1, privateKey)",
            "Hex.toHexString(byteArrayOf(0x00) + decompressedArray).toBigInteger(16)",
            "BigInteger.valueOf(5)"
        ).forEach { allowed -> assertTrue(allowed, forbidden.none { (pattern, _) -> pattern.containsMatchIn(allowed) }) }
    }

    @Test
    fun `a private key is read from its bytes as the same unsigned integer`() {
        val keys = listOf(
            ByteArray(32) { 0xff.toByte() },
            ByteArray(32) { if (it == 0) 0 else (it + 1).toByte() },
            ByteArray(32) { (0x80 + it).toByte() }
        )
        keys.forEach { key ->
            assertEquals(BigInteger(key.joinToString("") { "%02x".format(it) }, 16), ECDSAUtils.privateKeyAsInt(key))
        }
        assertThrows(IllegalArgumentException::class.java) { ECDSAUtils.privateKeyAsInt(ByteArray(0)) }
    }

    private fun isProductionSourceSet(directory: File): Boolean =
        directory.name == "main" || directory.name.endsWith("Main")

    private fun isSourceFile(file: File): Boolean = file.isFile && (file.extension == "kt" || file.extension == "java")

    private fun repositoryRoot(): File {
        var directory: File? = File("").absoluteFile
        while (directory != null && !File(directory, "settings.gradle").isFile) {
            directory = directory.parentFile
        }
        return requireNotNull(directory) { "Run from inside the repository" }
    }
}
