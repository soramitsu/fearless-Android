package jp.co.soramitsu.runtime.multiNetwork.chain

import java.io.File
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.model.Chain
import jp.co.soramitsu.runtime.multiNetwork.configurator.NativeWalletEnvironmentConfigurator
import jp.co.soramitsu.runtime.multiNetwork.selectChainsForBackgroundSync
import kotlinx.coroutines.runBlocking
import jp.co.soramitsu.runtime.multiNetwork.needsRegistryConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeWalletChainsTest {
    @Test
    fun `TON networks retain separate routing and asset scope through Room mapping`() {
        val chains = tonWalletChains().map { mapChainLocalToChain(mapChainToChainLocal(it)) }
        assertEquals(listOf("-239", "-3"), chains.map(Chain::id))
        assertEquals(listOf("the-open-network", null), chains.map { it.assets.single().priceId })
        for (chain in chains) {
            val testnet = chain.id == "-3"
            val endpoint = if (testnet) "https://testnet.tonapi.io" else "https://ti.soramitsu.io"
            assertEquals(jp.co.soramitsu.core.models.Ecosystem.Ton, chain.ecosystem)
            assertEquals(Chain.RemoteAssetsSource.OnChain, chain.remoteAssetsSource)
            assertEquals(testnet, chain.isTestNet)
            assertEquals(endpoint, chain.externalApi?.history?.url)
            assertEquals(endpoint, chain.nodes.single().url)
            assertEquals(testnet, chain.explorers.single().url.startsWith("https://testnet.tonviewer.com/"))
            assertEquals("https://connect.ton.org/bridge", chain.tonBridgeUrl)
            val asset = chain.assets.single()
            assertTrue(asset.isUtility)
            assertEquals(chain.id, asset.chainId)
            assertEquals(testnet, asset.isTestNet)
            assertEquals("TON", asset.symbol)
            assertEquals(9, asset.precision)
            assertEquals("2ba4723a-74b4-4a6f-a888-e51937773807-239", asset.id)
        }
    }

    @Test
    fun `all four native networks configure without a Substrate runtime`() = runBlocking {
        val configurator = NativeWalletEnvironmentConfigurator()
        nativeWalletChains().forEach { configurator.configure(it) }
    }

    @Test
    fun `native icons resolve locally for canonical and retained aliases`() {
        val ids = setOf("bitcoin-mainnet", "bitcoin:mainnet", "solana-mainnet", "solana:mainnet")
        nativeWalletChains(ids).forEach { chain ->
            val expected = "file:///android_asset/native-icons/${chain.assets.single().priceId ?: "xor"}.svg"
            assertEquals(expected, chain.icon)
            assertEquals(expected, chain.assets.single().iconUrl)
            assertEquals(expected, chain.assets.single().chainIcon)
        }
    }

    @Test
    fun `bundled native icons are the network logos, not letter placeholders`() {
        val brandColours = mapOf("bitcoin" to listOf("#F7931A"), "solana" to listOf("#00FFA3", "#DC1FFF"), "xor" to listOf("#EE2233"))
        val names = nativeWalletChains().map { it.icon.substringAfterLast("/").removeSuffix(".svg") }.distinct()
        assertEquals(brandColours.keys.toList(), names)
        names.forEach { name ->
            val svg = listOf("src/main/assets", "runtime/src/main/assets")
                .map { File(it, "native-icons/$name.svg") }
                .firstOrNull(File::isFile)?.readText() ?: error("native-icons/$name.svg is not bundled")
            assertFalse("$name.svg draws letters instead of the logo", svg.contains("<text"))
            brandColours.getValue(name).forEach { assertTrue("$name.svg lacks $it", svg.contains(it, ignoreCase = true)) }
        }
    }

    @Test
    fun `mainnet definitions survive persistence with exact native denomination and HTTP endpoints`() {
        val chains = nativeWalletChains().filter { it.assets.single().symbol in setOf("BTC", "SOL") }.map { mapChainLocalToChain(mapChainToChainLocal(it)) }
        assertEquals(listOf("bitcoin-mainnet", "solana-mainnet"), chains.map(Chain::id))
        val bitcoin = chains.first()
        val solana = chains.last()
        assertEquals(UniversalWalletRegistry.BITCOIN_MAINNET_INDEXER_BASE_URL, bitcoin.externalApi?.history?.url)
        assertTrue(bitcoin.nodes.isEmpty())
        assertEquals(Chain.ExternalApi.Section.Type.BITCOIN, bitcoin.externalApi?.history?.type)
        assertEquals(UniversalWalletRegistry.SOLANA_MAINNET_RPC_URL, solana.nodes.single().url)
        assertEquals(Chain.ExternalApi.Section.Type.SOLANA, solana.externalApi?.history?.type)
        assertEquals(listOf("BTC", "SOL"), chains.map { it.assets.single().id })
        assertEquals(listOf(8, 9), chains.map { it.assets.single().precision })
        assertEquals(listOf("bitcoin", "solana"), chains.map { it.assets.single().priceId })
        chains.forEach {
            assertFalse(it.isTestNet)
            assertTrue(it.assets.single().isUtility)
            assertEquals(true, it.assets.single().isNative)
            assertEquals(null, it.xcm)
        }
    }

    @Test
    fun `native SORA ledgers keep separate identities, endpoints and valuation after Room mapping`() {
        val chains = nativeWalletChains().map { mapChainLocalToChain(mapChainToChainLocal(it)) }
        assertEquals(4, chains.size)
        val taira = chains.single { it.id == "taira-testnet" }
        val minamoto = chains.single { it.id == "sora-nexus-mainnet" }
        assertEquals("SORA Taira Testnet", taira.name)
        assertEquals("SORA Minamoto Mainnet", minamoto.name)
        assertEquals("https://taira.sora.org", taira.externalApi?.history?.url)
        assertEquals("https://minamoto.sora.org", minamoto.externalApi?.history?.url)
        assertEquals("6TEAJqbb8oEPmLncoNiMRbLEK6tw", taira.assets.single().id)
        assertEquals("6QkzMtaz7jvBUWnMcuqmR59X4JU2", minamoto.assets.single().id)
        assertTrue(taira.isTestNet)
        assertFalse(minamoto.isTestNet)
        for (chain in listOf(taira, minamoto)) {
            val xor = chain.assets.single()
            assertEquals("XOR", xor.symbol)
            assertEquals(9, xor.precision)
            assertEquals(chain.isTestNet, xor.isTestNet)
            assertEquals(null, xor.priceId)
            assertTrue(xor.isUtility && xor.isNative == true)
            assertEquals(Chain.ExternalApi.Section.Type.IROHA, chain.externalApi?.history?.type)
            assertTrue(chain.nodes.isEmpty())
            assertFalse(chain.needsRegistryConnection())
            assertEquals(null, chain.xcm)
        }
        assertEquals(listOf(minamoto), selectChainsForBackgroundSync(listOf(taira, minamoto), emptySet()))
        assertTrue(taira in selectChainsForBackgroundSync(chains, setOf(taira.id)))
    }

    @Test
    fun `historical aliases retain their exact chain and asset identity`() {
        val chains = nativeWalletChains(setOf("bitcoin:mainnet", "solana:mainnet", "taira-testnet", "bitcoin-testnet"))
        assertEquals(setOf("bitcoin:mainnet", "solana:mainnet", "taira-testnet", "sora-nexus-mainnet"), chains.map { it.id }.toSet())
        chains.forEach { chain -> assertEquals(chain.id, chain.assets.single().chainId) }
    }

    @Test
    fun `both already stored ids remain independently reachable`() {
        val ids = setOf("bitcoin-mainnet", "bitcoin:mainnet", "solana-mainnet", "solana:mainnet")
        val allIds = ids + UniversalWalletRegistry.taira.chainIds + UniversalWalletRegistry.nexus.chainIds
        assertEquals(allIds, nativeWalletChains(allIds).map { it.id }.toSet())
    }
}
