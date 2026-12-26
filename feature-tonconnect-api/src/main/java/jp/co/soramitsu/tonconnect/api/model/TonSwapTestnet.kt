package jp.co.soramitsu.tonconnect.api.model

import jp.co.soramitsu.runtime.multiNetwork.chain.model.tonTestnetChainId

/** The wallet opens the swap form without passing an address or creating a connection. */
object TonSwapTestnet {
    private const val ORIGIN = "https://test.tonswap.org"

    val dapp = DappModel(
        identifier = "tonswap-testnet",
        chains = listOf(tonTestnetChainId),
        name = "TONSWAP Testnet",
        url = "$ORIGIN/swap",
        description = null,
        background = null,
        icon = "$ORIGIN/tonswap-icon-180.png",
        metaId = null
    )

    /** Use the verified manifest origin, never the display name or a host suffix. */
    fun isOrigin(url: String?): Boolean = url != null && TonConnectUrlValidator.isSameOrigin(url, ORIGIN)
}
