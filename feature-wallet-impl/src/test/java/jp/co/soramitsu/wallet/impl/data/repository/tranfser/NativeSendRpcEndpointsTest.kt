package jp.co.soramitsu.wallet.impl.data.repository.tranfser

import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.core.models.ChainNode
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.wallet.impl.WalletTestModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeSendRpcEndpointsTest {

    @Test
    fun `sends use the selected node and the public nodes and never a token listing service`() {
        val endpoints = NativeSendRpcEndpoints.resolve(solana(node(SELECTED, active = true), node(OTHER)), buildProvider = null)

        assertEquals(SELECTED, endpoints.first())
        assertEquals(OTHER, endpoints.last())
        assertTrue(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL in endpoints)
        assertTrue(endpoints.none { "moltnode" in it || "jup.ag" in it })
    }

    @Test
    fun `sends need exactly one selected node and a Solana network`() {
        assertThrows(IllegalArgumentException::class.java) { NativeSendRpcEndpoints.resolve(solana(node(OTHER)), buildProvider = null) }
        assertThrows(NativeSendException::class.java) {
            NativeSendRpcEndpoints.resolve(WalletTestModels.chain().copy(nodes = listOf(node(SELECTED, active = true))), buildProvider = null)
        }
    }

    private fun solana(vararg nodes: ChainNode): Chain =
        WalletTestModels.chain(id = UniversalWalletRegistry.solanaMainnet.chainId).copy(nodes = nodes.toList())

    private fun node(url: String, active: Boolean = false) = ChainNode(url = url, name = url, isActive = active, isDefault = true)

    private companion object {
        const val SELECTED = "https://selected.invalid"
        const val OTHER = "https://other.invalid"
    }
}
