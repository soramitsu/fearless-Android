package jp.co.soramitsu.wallet.impl.data.repository

import java.io.InputStream
import java.math.BigInteger
import java.util.zip.GZIPInputStream
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.core.network.JsonFactory
import jp.co.soramitsu.core.runtime.RuntimeFactory
import jp.co.soramitsu.fearless_utils.encrypt.EncryptionType
import jp.co.soramitsu.fearless_utils.encrypt.MultiChainEncryption
import jp.co.soramitsu.fearless_utils.encrypt.keypair.BaseKeypair
import jp.co.soramitsu.fearless_utils.extensions.toHexString
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.generics.Era
import jp.co.soramitsu.fearless_utils.runtime.definitions.types.generics.multiAddressFromId
import jp.co.soramitsu.fearless_utils.runtime.extrinsic.ExtrinsicBuilder
import jp.co.soramitsu.fearless_utils.wsrpc.request.runtime.chain.RuntimeVersion
import jp.co.soramitsu.wallet.impl.data.network.blockchain.OldTransferRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SignedExtrinsicNonceTest {
    private val validity = ExtrinsicValidity(BigInteger.valueOf(1_000), 64)

    @Test
    fun `the nonce and era of what the app's own encoder signs are read back`() {
        for ((chain, version) in listOf("polkadot" to 2_005_000, "kusama" to 2_003_002, "westend" to 1_025_001)) {
            val metadata = resource("parity/${chain}_metadata_v14.hex.gz", ::GZIPInputStream).trim()
            val runtime = RuntimeFactory(JsonFactory.create())
                .constructRuntime(metadata, resource("parity/${chain}_parity_types.json") { it }, version).runtime
            for (nonce in listOf("0", "63", "64", "16383", "16384", "1073741824", "4294967295").map(::BigInteger)) {
                for (window in listOf(validity, null)) {
                    val signed = ExtrinsicBuilder(
                        runtime = runtime,
                        keypair = KEYPAIR,
                        nonce = nonce,
                        runtimeVersion = RuntimeVersion(version, 1),
                        genesisHash = ByteArray(32),
                        multiChainEncryption = MultiChainEncryption.Substrate(EncryptionType.ED25519),
                        accountIdentifier = multiAddressFromId(KEYPAIR.publicKey),
                        era = window?.let { Era.getEraFromBlockPeriod(it.birthBlock.toInt(), it.period) } ?: Era.Immortal
                    ).call("System", "remark", mapOf("remark" to ByteArray(3))).build()

                    assertEquals("$chain $nonce $window", nonce, signedExtrinsicNonce(signed, ACCOUNT, window))
                }
            }
        }
    }

    @Test
    fun `accounts without an address tag and Ethereum accounts are read too`() {
        val tail = "8502" + "14" + "0004"
        assertEquals(BigInteger.valueOf(5), signedExtrinsicNonce(sized("84$ACCOUNT" + "00" + SIGNATURE + tail), ACCOUNT, validity))
        assertEquals(BigInteger.valueOf(5), signedExtrinsicNonce(sized("8400$ACCOUNT" + "02" + SIGNATURE + "01" + tail), ACCOUNT, validity))
        val ethereum = "ab".repeat(20)
        assertEquals(BigInteger.valueOf(5), signedExtrinsicNonce(sized("84$ethereum" + SIGNATURE + "01" + tail), ethereum, validity))
    }

    @Test
    fun `bytes that differ from the record or from what the app signs give no nonce`() {
        val signed = OldTransferRecord.signedBytes(ACCOUNT, nonce = 5, birthBlock = 1_000)
        assertEquals(BigInteger.valueOf(5), signedExtrinsicNonce(signed, ACCOUNT, validity))

        assertNull("another account", signedExtrinsicNonce(signed, "02".repeat(32), validity))
        assertNull("another block", signedExtrinsicNonce(signed, ACCOUNT, validity.copy(birthBlock = BigInteger.valueOf(1_001))))
        assertNull("another period", signedExtrinsicNonce(signed, ACCOUNT, validity.copy(period = 128)))
        assertNull("an era without a window", signedExtrinsicNonce(signed, ACCOUNT, null))
        assertNull("a window without an era", signedExtrinsicNonce(OldTransferRecord.signedBytes(ACCOUNT, 5, null), ACCOUNT, validity))
        assertNull("unsigned", signedExtrinsicNonce(signed.replaceFirst("84", "04"), ACCOUNT, validity))
        assertNull("a longer body than it says", signedExtrinsicNonce(signed + "00", ACCOUNT, validity))
        assertNull("another signature kind", signedExtrinsicNonce(sized("8400$ACCOUNT" + "03" + SIGNATURE + "85021400"), ACCOUNT, validity))
        for (cut in 1..signed.length / 2 - 2) assertNull("cut $cut", signedExtrinsicNonce(signed.dropLast(2 * cut), ACCOUNT, validity))
        for (size in 0 until 102) assertNull("only $size bytes", signedExtrinsicNonce(sized(signed.drop(6).take(2 * size)), ACCOUNT, validity))
        assertNull("not hex", signedExtrinsicNonce("0xzz", ACCOUNT, validity))
    }

    private fun sized(body: String): String {
        val length = (body.length / 2 shl 2) or 1
        return "0x%02x%02x".format(length and 0xFF, length shr 8) + body
    }

    private fun resource(path: String, decode: (InputStream) -> InputStream): String =
        decode(requireNotNull(javaClass.classLoader!!.getResourceAsStream(path)) { path }).bufferedReader().use { it.readText() }

    private companion object {
        val KEYPAIR = BaseKeypair(ByteArray(32) { 7 }, ByteArray(32) { 1 })
        val ACCOUNT = KEYPAIR.publicKey.toHexString(withPrefix = false)
        val SIGNATURE = "5e".repeat(64)
    }
}
