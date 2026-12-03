package jp.co.soramitsu.coredb.model.chain

import java.security.MessageDigest
import jp.co.soramitsu.core.models.Ecosystem
import jp.co.soramitsu.fearless_utils.extensions.toHexString

/** Local-only parent for a recovered account whose network is absent. It has no operational definition or endpoints. */
object OfflineFileChain {
    const val PREFIX = "fearless:offline-file:"
    const val ECOSYSTEM = ChainLocal.UNAVAILABLE_CATALOG_PREFIX + "WalletFile"

    // Native universal chain slots also use the non-EVM Substrate catalog representation.
    enum class SigningFamily { Substrate, Ethereum }

    fun catalogFamily(ecosystem: String, ethereumBased: Boolean): SigningFamily? {
        val network = Ecosystem.entries.firstOrNull { it.name.equals(ecosystem, ignoreCase = true) } ?: return null
        return when {
            ethereumBased || network == Ecosystem.Ethereum || network == Ecosystem.EthereumBased -> SigningFamily.Ethereum
            network == Ecosystem.Substrate -> SigningFamily.Substrate
            else -> null
        }
    }

    fun accepts(family: SigningFamily, ecosystem: String, ethereumBased: Boolean) =
        family == catalogFamily(ecosystem, ethereumBased)

    // The local marker identifies one restored wallet signer throughout catalog changes.
    fun signerBinding(metaId: Long, accountId: String) = "$metaId:$accountId"

    fun parentId(originalId: String, family: SigningFamily, binding: String): String {
        require(!originalId.startsWith(PREFIX))
        val digest = MessageDigest.getInstance("SHA-256").digest("${family.name}:$binding:$originalId".encodeToByteArray())
        return PREFIX + digest.toHexString()
    }

    fun parent(originalId: String, family: SigningFamily, binding: String) = ChainLocal(
        id = parentId(originalId, family, binding), name = binding, ecosystem = ECOSYSTEM, identityChain = family.name,
        icon = "", prefix = 0, isTestNet = false, isEthereumBased = false, isEthereumChain = false,
        paraId = null, parentId = originalId, rank = null, minSupportedVersion = null, externalApi = null,
        hasCrowdloans = false, supportStakingPool = false, isChainlinkProvider = false, supportNft = false,
        isUsesAppId = false, androidMinAppVersion = null, remoteAssetsSource = null, tonBridgeUrl = null, xcm = null
    )
}
