package jp.co.soramitsu.irohaconnect.impl

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.common.utils.IrohaKeyAlgorithm
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectAccountKey
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectEncoding
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectNetwork
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfile
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfiles
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaNetworkId
import org.junit.Assume.assumeTrue

/**
 * Vectors the browser wallet's implementation and the upstream iroha-js 0.0.3 app SDKs produced, one file per ledger; see
 * `src/test/vector-generator/README.md`. Taira has two: its live ledger and the data model 5 ledger of 22 December 2026.
 */
internal object WebVectors {
    /** One ledger's vectors: data model 4 agrees keys with X25519, data model 5 with ML-KEM-768. */
    class Ledger(name: String, network: IrohaConnectProfile) {
        val root: JsonObject = load("irohaconnect/web-vectors-$name.json")

        /** The recorded ledger. The wallet pairs with it only when [isPinned]. */
        val profile = network.copy(
            networkId = requireNotNull(IrohaNetworkId.parse(root.obj("network").str("networkId"))),
            dataModel = IrohaDataModel.entries.single { it.version == root.get("dataModel").asInt }
        )
        val isPinned: Boolean get() = profile in IrohaConnectProfiles.all
        val accountAddress: String get() = root.obj("account").str("address")
        val accountPublicKeyHex: String get() = root.obj("account").str("publicKeyHex")
        val accountKey get() = IrohaConnectAccountKey(IrohaKeyAlgorithm.ED25519, IrohaConnectEncoding.unhex(accountPublicKeyHex))
        val mnemonic: String get() = root.str("mnemonic")
        val walletEntropy: ByteArray get() = root.obj("keys").bytes("walletEntropyHex")
        override fun toString() = "${profile.network.name} data model ${profile.dataModel.version}"
    }

    val tairaModel5 = Ledger("taira-v5", IrohaConnectProfiles.taira)
    val nexus = Ledger("nexus", IrohaConnectProfiles.nexus)

    /** Every recording. The frames, keys and envelopes of one need no pinned ledger. */
    val recorded = listOf(Ledger("taira", IrohaConnectProfiles.taira), tairaModel5, nexus)

    /** The recordings of the ledgers that the wallet pins. */
    val ledgers = recorded.filter { it.isPinned }
    val taira = ledgers.single { it.profile.network == IrohaConnectNetwork.TAIRA }

    /** An Open frame of Taira's live ledger of data model 4, captured on 21 November 2026. */
    val openCapture: JsonObject by lazy { load("irohaconnect/taira-open-frame-20261121.json") }

    /** Skips a test of the wallet on Taira's data model 5 ledger. It runs again when the pin moves there. */
    fun assumeTairaModel5() = assumeTrue("Taira is pinned to data model 4", tairaModel5.isPinned)

    fun load(resource: String): JsonObject {
        val stream = requireNotNull(WebVectors::class.java.classLoader!!.getResourceAsStream(resource)) { "missing $resource" }
        return stream.reader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
    }

    fun JsonObject.str(name: String): String = get(name).asString
    fun JsonObject.strOrNull(name: String): String? = get(name)?.takeUnless(JsonElement::isJsonNull)?.asString
    fun JsonObject.bytes(name: String): ByteArray = IrohaConnectEncoding.unhex(str(name))
    fun JsonObject.obj(name: String): JsonObject = getAsJsonObject(name)
    fun JsonObject.array(name: String): JsonArray = getAsJsonArray(name)
    fun JsonArray.objects(): List<JsonObject> = map { it.asJsonObject }
}
