package jp.co.soramitsu.common.wallet

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaAccountId
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.IrohaAddressCodec.Format
import jp.co.soramitsu.common.utils.IrohaAddressCodec.IrohaAddressException
import jp.co.soramitsu.common.utils.IrohaAddressCodec.RecipientProblem
import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.common.utils.IrohaKeyAlgorithm
import org.bouncycastle.util.encoders.Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStreamReader

/** The official vectors of hyperledger-iroha `fixtures/account/`, copied byte for byte. */
class IrohaAccountIdTest {
    private val taira = UniversalWalletRegistry.taira.chainDiscriminant
    private val nexus = UniversalWalletRegistry.nexus.chainDiscriminant
    private val prefixes = listOf("test" to taira, "sora" to nexus)

    @Test
    fun `reproduces every positive vector`() {
        val vectors = cases("id_commitment_vectors", "positive")
        assertEquals((1..10).map { "V$it" }, vectors.map { it.text("case_id") })
        vectors.forEach { vector ->
            val name = vector.text("case_id")
            val id = vector.text("id_hex")
            val canonical = vector.text("canonical_hex")
            val preimage = Hex.decode(vector.text("preimage_hex"))
            val single = vector.text("class") == "single"
            val head = byteArrayOf(preimage[0], if (single) Hex.decode(id)[1] else 0)
            assertEquals(name, id, Hex.toHexString(head + IrohaAccountId.digest(preimage)))
            assertEquals(name, "0x$id", canonical)
            assertEquals(name, vector.text("class"), IrohaAccountId.parseHex(canonical).accountClass.name.lowercase())

            prefixes.forEach { (sentinel, network) ->
                val address = vector.getAsJsonObject("i105").text(sentinel)
                assertEquals(name, vector["i105_chars"].asInt, address.length)
                assertEquals(name, address, IrohaAddressCodec.encodeCanonicalHex(canonical, network))
                val parsed = IrohaAddressCodec.parse(address, network, IrohaDataModel.COMMITTED)
                assertEquals(name, canonical, parsed.canonicalHex)
                assertEquals(name, vector.text("class"), parsed.accountClass.name.lowercase())
                assertNull("$name: nothing can read a key from the address", parsed.publicKeyHex)
            }

            val controller = vector.getAsJsonObject("controller")
            val suite = IrohaKeyAlgorithm.entries.firstOrNull { it.curve == controller?.get("curve_id")?.asInt }
            if (!single || suite == null) return@forEach
            val key = controller.text("public_key_hex")
            assertEquals(name, suite.wireTag, controller["public_key_wire_tag"].asInt)
            assertEquals(name, id, Hex.toHexString(IrohaAccountId.single(suite.curve, Hex.decode(key))))
            assertEquals(
                name, suite, IrohaAddressCodec.parse(vector.getAsJsonObject("i105").text("test"), taira, IrohaDataModel.COMMITTED).algorithm
            )
            if (suite != IrohaKeyAlgorithm.ED25519) return@forEach
            assertEquals(name, canonical, IrohaAddressCodec.canonicalHex(key, IrohaDataModel.COMMITTED))
            prefixes.forEach { (sentinel, network) ->
                assertEquals(
                    name, vector.getAsJsonObject("i105").text(sentinel), IrohaAddressCodec.encode(key, network, IrohaDataModel.COMMITTED)
                )
            }
            // The wallet pays from an account only in the format of the pinned ledger.
            assertEquals(name, tairaCommits, IrohaAddressCodec.accountHasKey(vector.getAsJsonObject("i105").text("test"), key, taira))
        }
    }

    @Test
    fun `handles every negative vector`() {
        val positive = cases("id_commitment_vectors", "positive")
        val refusedByNode = mutableListOf<String>()
        val vectors = cases("id_commitment_vectors", "negative")
        assertEquals(22, vectors.size)
        vectors.forEach { vector ->
            val name = vector.text("case_id")
            if (vector.text("layer") == "admission") {
                // Refusals of a node about a transaction's witness; `IrohaNativeTransferCodec` writes the only one this
                // wallet sends. The wallet never makes the ID that N15 forbids.
                refusedByNode += name
                vector["forbidden_id_hex"]?.let { forbidden ->
                    assertFalse(positive.any { it.text("id_hex") == forbidden.asString })
                }
                return@forEach
            }
            if (vector.text("outcome") == "error") {
                assertEquals(name, vector.text("expected_error"), errorOf { read(vector) })
                return@forEach
            }

            assertEquals(name, "parses", vector.text("outcome"))
            val id = vector.text("input_hex")
            val expected = vector.getAsJsonObject("parsed")
            assertEquals(name, expected.text("class"), IrohaAccountId.parse(Hex.decode(id)).accountClass.name.lowercase())
            assertEquals(name, expected["curve_id"].asInt, Hex.decode(id)[1].toInt() and 0xff)
            // N13 and N14 hash a key under another suite's curve: the key does not control the account they name.
            val address = IrohaAddressCodec.encodeCanonicalHex("0x$id", taira)
            positive.mapNotNull { it.getAsJsonObject("controller")?.get("public_key_hex")?.asString }.forEach { key ->
                assertFalse(name, IrohaAddressCodec.accountHasKey(address, key, taira))
                assertNotEquals(
                    name, address, runCatching { IrohaAddressCodec.encode(key, taira, IrohaDataModel.COMMITTED) }.getOrNull()
                )
            }
        }
        assertEquals(listOf("N15", "N16", "N17", "N18", "N19", "N20"), refusedByNode)
    }

    private fun read(vector: JsonObject) {
        when (vector.text("layer")) {
            "i105" -> IrohaAddressCodec.parse(
                vector.text("input"), vector["chain_discriminant"]?.asInt, IrohaDataModel.COMMITTED
            )
            "hex" -> IrohaAccountId.parseHex(vector.text("input"))
            else -> IrohaAccountId.parse(Hex.decode(vector.text("input_hex")))
        }
    }

    @Test
    fun `moves every earlier single-key address to its new one`() {
        val vectors = cases("rekey_vectors", "positive")
        assertEquals(30, vectors.size)
        var moved = 0
        for (vector in vectors) for ((sentinel, network) in prefixes) {
            val name = vector.text("case_id")
            val retired = vector.getAsJsonObject("retired_i105")?.get(sentinel)?.asString ?: continue
            // Only a single Ed25519 key can be stored in this wallet or paid by it.
            if (runCatching { IrohaAddressCodec.parse(retired, network, IrohaDataModel.KEYED) }.isFailure) {
                assertNull(name, IrohaAddressCodec.committedAddress(retired))
                continue
            }
            val new = vector.getAsJsonObject("new_i105").text(sentinel)
            assertEquals(name, new, IrohaAddressCodec.committedAddress(retired))
            assertEquals(name, new, IrohaAddressCodec.committedAddress(new))
            val commits = network == taira && tairaCommits
            assertEquals(name, if (commits) Format.RETIRED else Format.CURRENT, IrohaAddressCodec.format(retired, network))
            assertEquals(name, if (commits) Format.CURRENT else Format.NEWER, IrohaAddressCodec.format(new, network))
            moved++
        }
        assertTrue(moved > 0)

        // The other refusals are about the network and the form that a ledger remark expects.
        val malformed = setOf("non_canonical_encoding", "invalid_multisig_policy", "unassigned_curve", "malformed_literal", "bad_checksum")
        val refused = cases("rekey_vectors", "negative").filter { it["refusal"]?.asString in malformed }
        assertEquals(13, refused.size)
        refused.forEach { assertNull(it.text("case_id"), IrohaAddressCodec.committedAddress(it.text("i105"))) }
    }

    @Test
    fun `reproduces the address of an account on the data model 5 ledger from its key`() {
        assertEquals(LIVE_ADDRESS, IrohaAddressCodec.encode(LIVE_KEY, taira, IrohaDataModel.COMMITTED))
        assertEquals(
            IrohaAddressCodec.Details(
                chainDiscriminant = taira,
                network = IrohaAddressCodec.NetworkKind.TAIRA,
                canonicalHex = "0x040104a9d5bd5e83192809348457835fdd1381bb36c813f1e3682102e3351217c1766b3f82263ecd0e0cc4e6439fd554a85d",
                publicKeyHex = null,
                i105 = LIVE_ADDRESS,
                dataModel = IrohaDataModel.COMMITTED,
                accountClass = IrohaAccountId.AccountClass.SINGLE,
                algorithm = IrohaKeyAlgorithm.ED25519
            ),
            IrohaAddressCodec.parse(LIVE_ADDRESS, taira, IrohaDataModel.COMMITTED)
        )
    }

    @Test
    fun `an account belongs only to its own key on its own network`() {
        for (network in UniversalWalletRegistry.irohaNetworks) {
            val address = IrohaAddressCodec.encode(LIVE_KEY, network.chainDiscriminant)
            val elsewhere = UniversalWalletRegistry.irohaNetworks.single { it != network }
            assertTrue(IrohaAddressCodec.accountHasKey(address, LIVE_KEY, network.chainDiscriminant))
            assertFalse(IrohaAddressCodec.accountHasKey(address, "11".repeat(32), network.chainDiscriminant))
            assertFalse(IrohaAddressCodec.accountHasKey(address, LIVE_KEY, elsewhere.chainDiscriminant))
            assertFalse(IrohaAddressCodec.accountHasKey(address, "not a key", network.chainDiscriminant))
            // The same key's account in the format that this ledger does not have.
            val other = IrohaAddressCodec.encode(LIVE_KEY, network.chainDiscriminant, network.otherDataModel)
            assertFalse(IrohaAddressCodec.accountHasKey(other, LIVE_KEY, network.chainDiscriminant))
        }
    }

    @Test
    fun `writes and reads each network only in the format of its pinned ledger`() {
        for (network in UniversalWalletRegistry.irohaNetworks) {
            val prefix = network.chainDiscriminant
            val present = IrohaAddressCodec.encode(LIVE_KEY, prefix)
            val other = IrohaAddressCodec.encode(LIVE_KEY, prefix, network.otherDataModel)
            val keyed = if (network.dataModel == IrohaDataModel.KEYED) present else other
            val committed = if (network.dataModel == IrohaDataModel.KEYED) other else present
            assertTrue(keyed.drop(4).startsWith("u\uff9b1"))
            assertTrue(committed.drop(4).startsWith("Q"))
            assertEquals(present, IrohaAddressCodec.parse(present, prefix).i105)
            assertEquals("ERR_INVALID_NORM_VERSION", errorOf { IrohaAddressCodec.parse(other, prefix) })
            assertEquals(Format.CURRENT, IrohaAddressCodec.format(present, prefix))
            assertEquals(if (keyed == present) Format.NEWER else Format.RETIRED, IrohaAddressCodec.format(other, prefix))
            assertNull(IrohaAddressCodec.recipientProblem(present, prefix))
            assertEquals(
                if (keyed == present) RecipientProblem.NEWER else RecipientProblem.RETIRED,
                IrohaAddressCodec.recipientProblem(other, prefix)
            )
        }
    }

    @Test
    fun `reads Taira addresses only in its pinned data model`() {
        val keyed = IrohaAddressCodec.encode(LIVE_KEY, taira, IrohaDataModel.KEYED)
        val current = if (tairaCommits) LIVE_ADDRESS else keyed
        val other = if (tairaCommits) keyed else LIVE_ADDRESS
        val main = IrohaAddressCodec.encode(LIVE_KEY, nexus)
        val newer = IrohaAddressCodec.encode(LIVE_KEY, nexus, IrohaDataModel.COMMITTED)
        assertTrue(LIVE_ADDRESS.startsWith("testQ"))
        assertTrue(main.startsWith("sorau\uff9b1"))
        assertEquals(current, IrohaAddressCodec.parse(current, taira).i105)
        assertEquals("ERR_INVALID_NORM_VERSION", errorOf { IrohaAddressCodec.parse(other, taira) })
        assertEquals("ERR_INVALID_NORM_VERSION", errorOf { IrohaAddressCodec.parse(newer, nexus) })
        listOf(main, newer).forEach { address ->
            assertEquals("ERR_UNEXPECTED_NETWORK_PREFIX", errorOf { IrohaAddressCodec.parse(address, taira) })
        }

        assertEquals(newer, IrohaAddressCodec.committedAddress(main))
        assertEquals(LIVE_ADDRESS, IrohaAddressCodec.committedAddress(keyed))
        assertNotEquals("one network's address never names another's account", LIVE_ADDRESS, IrohaAddressCodec.committedAddress(main))
        listOf(main, LIVE_ADDRESS.dropLast(1) + "2", "", "0x0401").forEach { assertNull(IrohaAddressCodec.format(it, taira)) }
    }

    @Test
    fun `says why a payment to an address is refused`() {
        val live = IrohaAddressCodec.encode(LIVE_KEY, taira)
        val main = IrohaAddressCodec.encode(LIVE_KEY, nexus)
        listOf(main to taira, live to nexus, live.dropLast(1) + "1" to taira, "not an address" to taira, live to 0)
            .forEach { (address, network) ->
                assertEquals(RecipientProblem.INVALID, IrohaAddressCodec.recipientProblem(address, network))
            }
        // Before Taira moves to data model 5, every address of that model asks for a newer version of the wallet.
        if (!tairaCommits) cases("id_commitment_vectors", "positive").forEach {
            val address = it.getAsJsonObject("i105").text("test")
            assertEquals(it.text("case_id"), RecipientProblem.NEWER, IrohaAddressCodec.recipientProblem(address, taira))
        }
    }

    @Test
    fun `distinguishes unsupported recipients from addresses of another data model`() {
        val keyed = IrohaAddressCodec.encode(LIVE_KEY, taira, IrohaDataModel.KEYED)
        val main = IrohaAddressCodec.encode(LIVE_KEY, nexus)
        val newer = IrohaAddressCodec.encode(LIVE_KEY, nexus, IrohaDataModel.COMMITTED)
        assertEquals(if (tairaCommits) null else RecipientProblem.NEWER, IrohaAddressCodec.recipientProblem(LIVE_ADDRESS, taira))
        assertNull(IrohaAddressCodec.recipientProblem(main, nexus))
        assertEquals(if (tairaCommits) RecipientProblem.RETIRED else null, IrohaAddressCodec.recipientProblem(keyed, taira))
        assertEquals(RecipientProblem.NEWER, IrohaAddressCodec.recipientProblem(newer, nexus))
        listOf(main to taira, LIVE_ADDRESS to nexus, keyed.dropLast(1) + "1" to taira, "not an address" to taira, LIVE_ADDRESS to 0)
            .forEach { (address, network) ->
                assertEquals(RecipientProblem.INVALID, IrohaAddressCodec.recipientProblem(address, network))
            }
        // A shared account, an account of the protocol and a key of another suite are real accounts this wallet cannot pay.
        cases("id_commitment_vectors", "positive")
            .filter { it.getAsJsonObject("controller")?.get("algorithm")?.asString != "ed25519" }
            .also { assertTrue(it.size >= 3) }
            .forEach {
                val address = it.getAsJsonObject("i105").text("test")
                val problem = if (tairaCommits) RecipientProblem.UNSUPPORTED else RecipientProblem.NEWER
                assertEquals(it.text("case_id"), problem, IrohaAddressCodec.recipientProblem(address, taira))
            }
    }

    @Test
    fun `asks for the data model of a network the wallet does not pin`() {
        for (network in UniversalWalletRegistry.irohaNetworks) {
            assertEquals(network.dataModel, IrohaAddressCodec.dataModel(network.chainDiscriminant))
        }
        assertNull(IrohaAddressCodec.dataModel(0))
        assertEquals("ERR_UNKNOWN_DATA_MODEL", errorOf { IrohaAddressCodec.encode(LIVE_KEY, 0) })
        val dev = IrohaAddressCodec.encode(LIVE_KEY, 0, IrohaDataModel.COMMITTED)
        assertEquals("ERR_UNKNOWN_DATA_MODEL", errorOf { IrohaAddressCodec.parse(dev) })
        assertEquals(IrohaDataModel.COMMITTED, IrohaAddressCodec.parse(dev, 0, IrohaDataModel.COMMITTED).dataModel)
        assertNull(IrohaAddressCodec.format(dev, 0))
    }

    @Test
    fun `refuses overlong text before doing work on it`() {
        listOf(16_385 to "ERR_DECODE_RESOURCE_LIMIT", 16_384 to "ERR_CHECKSUM_MISMATCH").forEach { (count, code) ->
            assertEquals(code, errorOf { IrohaAddressCodec.parse("test" + "1".repeat(count), taira) })
        }
    }

    @Test
    fun `an account ID is made only from a key of the right size`() {
        assertEquals(IrohaAccountId.BYTES, IrohaAccountId.ed25519(Hex.decode(LIVE_KEY)).size)
        listOf(0, 31, 33, 64).forEach { size ->
            assertEquals("ERR_INVALID_LENGTH", errorOf { IrohaAccountId.ed25519(ByteArray(size)) })
        }
    }

    private fun errorOf(action: () -> Unit): String {
        val error = runCatching(action).exceptionOrNull() ?: return "no error"
        return (error as? IrohaAddressException)?.code?.name ?: error.toString()
    }

    private fun JsonObject.text(key: String): String = get(key).asString

    private fun cases(file: String, name: String): List<JsonObject> {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("iroha/$file.json"))
        return stream.use { JsonParser.parseReader(InputStreamReader(it, Charsets.UTF_8)).asJsonObject.getAsJsonArray(name).map { case -> case.asJsonObject } }
    }

    private companion object {
        /** An account of Taira's data model 5 ledger and its recorded key, read from GET /v1/accounts on 2026-12-23. */
        const val LIVE_ADDRESS = "testQﾏｽjｺaｲヰ3ﾘYJzySdｴｺﾇﾒｸKjｱﾐﾄｼfkｴﾃcMSuiVヰ3jAAｼﾑﾀﾊｦDPﾀmykﾏNｳｸusLCCHMY"
        const val LIVE_KEY = "28d8e89aedb292a7e5e4b5494122653600f27e9fe8d7ed9eb8800c5b9259b7d2"
    }
}
