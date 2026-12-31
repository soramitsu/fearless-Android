package jp.co.soramitsu.common.data.network.solana

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.util.concurrent.atomic.AtomicLong

/**
 * MoltNode's public JSON-RPC endpoint. It needs no key and allows 2,000 requests a day per address; one listing takes
 * two, one for each token program.
 */
class MoltNodeTokenAccountListing(private val api: SolanaRpcApi) : SolanaTokenAccountListing {
    private val nextId = AtomicLong(1)

    override val complete = true

    override suspend fun accountAddresses(wallet: String): List<String> {
        val owner = SolanaRpcRoutes.normalizePublicKey(wallet)
        val addresses = SolanaTokenProgram.entries.flatMap { addresses(owner, it.programAddress) }
        if (addresses.distinct().size != addresses.size) throw SolanaTokenAccountListingException("Repeated token account")
        return addresses
    }

    private suspend fun addresses(owner: String, program: String): List<String> {
        val id = nextId.getAndIncrement()
        val answer = api.postJsonRpc(URL, JsonObject().apply {
            addProperty("id", id)
            addProperty("jsonrpc", "2.0")
            addProperty("method", "getTokenAccountsByOwner")
            add("params", JsonArray().apply {
                add(owner)
                add(JsonObject().apply { addProperty("programId", program) })
                // No account data: it would not be used.
                add(JsonObject().apply {
                    addProperty("commitment", SolanaRpcCommitment.Confirmed.value)
                    addProperty("encoding", "base64")
                    add("dataSlice", JsonObject().apply { addProperty("offset", 0); addProperty("length", 0) })
                })
            })
        })
        val error = answer["error"]
        if (error != null && !error.isJsonNull) throw SolanaTokenAccountListingException("The listing was refused")
        return try {
            require(answer["id"].asLong == id)
            answer["result"].asJsonObject["value"].asJsonArray.map {
                SolanaRpcRoutes.normalizePublicKey(it.asJsonObject["pubkey"].asString)
            }
        } catch (_: RuntimeException) {
            throw SolanaTokenAccountListingException("Unreadable token account list")
        }
    }

    companion object {
        const val URL = "https://moltnode.ag/solana"
    }
}
