package jp.co.soramitsu.common.data.network.solana

import jp.co.soramitsu.common.model.UniversalWalletEcosystem
import jp.co.soramitsu.common.model.UniversalWalletIndexedAssetBalance
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import kotlinx.coroutines.CancellationException
import java.math.BigDecimal

/**
 * Reads every balance from cluster RPC; unavailable metadata never blocks ownership or sends. The [listings] only name
 * mainnet token accounts when the nodes refuse to, see [SolanaTokenInventory].
 */
class SolanaRpcBalanceSource(
    private val client: SolanaRpcClient,
    listings: List<SolanaTokenAccountListing> = emptyList(),
    private val nowMillis: () -> Long = System::currentTimeMillis
) : SolanaBalanceSource {
    private val inventory = SolanaTokenInventory(listings, nowMillis)

    override fun knownTokenAccounts(wallet: String, network: UniversalWalletRegistry.SolanaNetwork, mint: String): List<String> =
        inventory.knownAccounts(SolanaRpcRoutes.normalizePublicKey(wallet), network.genesisHash, mint)

    override suspend fun balances(
        wallet: String,
        network: UniversalWalletRegistry.SolanaNetwork,
        baseUrl: String?,
        includeTokenMetadata: Boolean,
        fallbackUrls: List<String>,
        heldMints: Set<String>
    ): SolanaBalanceSyncResult {
        val address = SolanaRpcRoutes.normalizePublicKey(wallet)
        // Ordered endpoints of one cluster; each request is genesis-bound and fails over in this order.
        val endpoints = (listOf(baseUrl ?: network.rpcUrl) + fallbackUrls).distinct()
        val client = client.withGenesisHash(network.genesisHash).withEndpoints(endpoints)
        val lamports = client.balance(address)
        require(lamports >= 0) { "Invalid RPC native balance" }
        val timestamp = nowMillis().also { require(it > 0) }
        val native = normalized(UniversalWalletIndexedAssetBalance(
            accountId = network.id, ecosystem = UniversalWalletEcosystem.Solana, chainId = network.chainId,
            assetId = network.nativeAsset.id, amount = lamports.toString(), decimals = network.nativeAsset.decimals,
            isNative = true, symbol = network.nativeAsset.symbol, name = network.name,
            uiAmountString = BigDecimal.valueOf(lamports, network.nativeAsset.decimals).toPlainString(), syncedAtMillis = timestamp
        ))
        // Token accounts can be unreadable while SOL is readable. Then no token is listed, and the result says that
        // nothing is known about them, so none can be zeroed by omission.
        val reading = try {
            inventory.read(client, address, network.genesisHash, heldMints)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            SolanaTokenInventory.Reading(emptyList(), complete = false)
        }
        val tokens = reading.accounts.map { tokenBalance(it, network, timestamp) }
        return SolanaBalanceSyncResult(address, network.id, network.chainId, timestamp, native, tokens, listOf(native) + tokens,
            reading.accounts.filter { it.frozen }.mapTo(mutableSetOf()) { it.address }, tokensAvailable = reading.complete)
    }

    private fun tokenBalance(row: SolanaRpcTokenAccount, network: UniversalWalletRegistry.SolanaNetwork, timestamp: Long) =
        normalized(UniversalWalletIndexedAssetBalance(
            accountId = network.id, ecosystem = UniversalWalletEcosystem.Solana, chainId = network.chainId,
            assetId = row.mint, amount = row.amount.toString(), decimals = row.decimals, isNative = false,
            symbol = "${row.mint.take(4)}…${row.mint.takeLast(4)}", name = row.mint,
            uiAmountString = BigDecimal(row.amount, row.decimals).toString(), tokenAccountId = row.address,
            contractAddress = row.mint, tokenProgram = if (row.ownerProgram == SolanaTransferTransactionBuilder.SPL_TOKEN_PROGRAM_ADDRESS) {
                "spl-token"
            } else "token-2022", syncedAtMillis = timestamp
        ))

    private fun normalized(row: UniversalWalletIndexedAssetBalance): UniversalWalletIndexedAssetBalance {
        require(row.validationErrors().isEmpty()) { "Invalid RPC balance" }
        return row
    }
}
