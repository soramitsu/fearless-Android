package jp.co.soramitsu.common.data.storage.encrypt

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.StringReader
import java.io.StringWriter

/** Public chain identity committed alongside the roots of a restored wallet. */
data class RestoredChainAccount(
    val chainId: String,
    val publicKey: String,
    val accountId: String,
    val cryptoType: String,
    val name: String,
    val hasSecret: Boolean
) {
    init {
        require(chainId.isNotBlank() && chainId.length <= 256 && name.length <= 256)
        require(publicKey.length in 40..130 && publicKey.length % 2 == 0 && hex.matches(publicKey))
        require(accountId.length in 40..128 && accountId.length % 2 == 0 && hex.matches(accountId))
        require(cryptoType in setOf("SR25519", "ED25519", "ECDSA"))
    }

    fun secretKey(metaId: Long): String = "$metaId:${accountId}:ACCESS_SECRETS"

    fun encode(): String = StringWriter().also { text ->
        JsonWriter(text).use { writer ->
            writer.beginArray()
            listOf(chainId, publicKey, accountId, cryptoType, name).forEach(writer::value)
            writer.value(hasSecret)
            writer.endArray()
        }
    }.toString()

    companion object {
        const val MAX_ROWS = 128
        private val hex = Regex("[0-9a-f]+")

        fun decode(text: String): RestoredChainAccount {
            require(text.length <= 4096)
            return JsonReader(StringReader(text)).use { reader ->
                reader.beginArray()
                val strings = List(5) {
                    require(reader.peek() == JsonToken.STRING)
                    reader.nextString()
                }
                require(reader.peek() == JsonToken.BOOLEAN)
                val result = RestoredChainAccount(strings[0], strings[1], strings[2], strings[3], strings[4], reader.nextBoolean())
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT)
                result
            }
        }
    }
}
