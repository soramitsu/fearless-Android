package jp.co.soramitsu.common.data.network.solana

/**
 * Jupiter's keyless holdings answer. It leaves some accounts out (collectibles, for one), so a token it does not name
 * may still be held, and an answer that names nothing at all counts as no answer.
 */
class JupiterTokenAccountListing(private val api: SolanaHoldingsApi) : SolanaTokenAccountListing {
    override val complete = false

    override suspend fun accountAddresses(wallet: String): List<String> {
        val answer = api.holdings("$URL${SolanaRpcRoutes.normalizePublicKey(wallet)}")
        val addresses = try {
            answer["tokens"].asJsonObject.entrySet().flatMap { (_, accounts) ->
                accounts.asJsonArray.map { SolanaRpcRoutes.normalizePublicKey(it.asJsonObject["account"].asString) }
            }
        } catch (_: RuntimeException) {
            throw SolanaTokenAccountListingException("Unreadable token account list")
        }
        if (addresses.isEmpty()) throw SolanaTokenAccountListingException("Empty token account list")
        if (addresses.distinct().size != addresses.size) throw SolanaTokenAccountListingException("Repeated token account")
        return addresses
    }

    companion object {
        const val URL = "https://api.jup.ag/ultra/v1/holdings/"
    }
}
