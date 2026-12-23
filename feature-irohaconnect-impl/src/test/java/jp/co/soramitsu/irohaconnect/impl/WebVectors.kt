package jp.co.soramitsu.irohaconnect.impl

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import jp.co.soramitsu.common.utils.IrohaKeyAlgorithm
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectAccountKey
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectEncoding
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfile
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectProfiles

/**
 * Vectors the browser wallet's implementation (fearless-wallet-web feature/iroha-data-model-5) and the upstream iroha-js
 * 0.0.3 app SDKs produced, one file per ledger; regenerate them with `src/test/vector-generator/generate.sh`.
 */
internal object WebVectors {
    /** One ledger's vectors: Taira writes data model 5 (ML-KEM-768), SORA Nexus data model 4 (X25519). */
    class Ledger(name: String, val profile: IrohaConnectProfile) {
        val root: JsonObject by lazy { load("irohaconnect/web-vectors-$name.json") }
        val accountAddress: String get() = root.obj("account").str("address")
        val accountPublicKeyHex: String get() = root.obj("account").str("publicKeyHex")
        val accountKey get() = IrohaConnectAccountKey(IrohaKeyAlgorithm.ED25519, IrohaConnectEncoding.unhex(accountPublicKeyHex))
        val mnemonic: String get() = root.str("mnemonic")
        val walletEntropy: ByteArray get() = root.obj("keys").bytes("walletEntropyHex")
        override fun toString() = profile.network.name
    }

    val taira = Ledger("taira", IrohaConnectProfiles.taira)
    val nexus = Ledger("nexus", IrohaConnectProfiles.nexus)
    val ledgers = listOf(taira, nexus)

    /** An Open frame of the retired data model 4 Taira ledger, which still shows the X25519 frame layout. */
    val openCapture: JsonObject by lazy { load("irohaconnect/taira-open-frame-20261121.json") }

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
