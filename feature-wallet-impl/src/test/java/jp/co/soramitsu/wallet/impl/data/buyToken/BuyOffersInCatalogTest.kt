package jp.co.soramitsu.wallet.impl.data.buyToken

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.mapChainLocalToChain
import jp.co.soramitsu.runtime.multiNetwork.chain.mapChainToChainLocal
import jp.co.soramitsu.runtime.multiNetwork.chain.model.kusamaChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.polkadotChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.model.ChainRemote
import jp.co.soramitsu.runtime.multiNetwork.chain.toChain
import jp.co.soramitsu.wallet.impl.di.WalletFeatureModule
import jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy.BuyMixinProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Who sells the tokens of the shipped network lists, as the app's own provider registry answers. */
class BuyOffersInCatalogTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val registry = WalletFeatureModule().provideBuyTokenIntegration()
    private val published = "../remote-config/production/chains/v13/chains.json"
    private val bundled = "../runtime/src/main/assets/local_chains.json"

    private fun offers(asset: Asset): List<String> = registry.availableProviders(asset).map { it.name }

    private fun mixinFor(asset: Asset) = BuyMixinProvider(
        registry,
        mockk<ChainRegistry> { coEvery { getAsset(asset.chainId, asset.id) } returns asset }
    )

    private fun networks(path: String): List<JsonObject> {
        val file = File(path)
        assertTrue("run from the module directory: ${file.absolutePath}", file.isFile)
        return JsonParser.parseString(file.readText()).asJsonArray.map { it.asJsonObject }
    }

    /** The assets of one network, read the way the app reads them: from the list into its database and back. */
    private fun assetsOf(network: JsonObject): List<Asset> =
        mapChainLocalToChain(mapChainToChainLocal(Gson().fromJson(network, ChainRemote::class.java).toChain())).assets

    private fun assetsWithASeller(path: String): List<Asset> =
        networks(path).filter { "purchaseProviders" in it.toString() }.flatMap(::assetsOf).filter { !it.purchaseProviders.isNullOrEmpty() }

    private fun relayDot(path: String, vararg sellers: String): Asset {
        val network = networks(path).single { it["chainId"].asString == polkadotChainId }
        if (sellers.isNotEmpty()) {
            network["assets"].asJsonArray.map { it.asJsonObject }.single { it["symbol"].asString.lowercase() == "dot" }
                .add("purchaseProviders", JsonArray().apply { sellers.forEach { add(it) } })
        }
        return assetsOf(network).single { it.symbol.lowercase() == "dot" }
    }

    @Test
    fun `ramp is offered for no token of either list`() {
        listOf(published, bundled).forEach { path ->
            val offered = (assetsWithASeller(path) + relayDot(path, "ramp")).filter { "Ramp" in offers(it) }

            assertEquals(path, emptyList<String>(), offered.map { "${it.chainName} ${it.symbol}" })
        }
    }

    @Test
    fun `a token that names only ramp has no buy button`(): Unit = runBlocking {
        listOf(published, bundled).forEach { path ->
            val rampOnly = assetsWithASeller(path).filter { it.purchaseProviders == listOf("ramp") }

            (rampOnly + relayDot(path, "ramp")).forEach { assertFalse("${it.chainName} ${it.symbol}", mixinFor(it).isBuyEnabled(it.chainId, it.id)) }
        }
    }

    @Test
    fun `KSM has no buy button on any network`(): Unit = runBlocking {
        listOf(published, bundled).forEach { path ->
            val ksm = networks(path).filter { "\"ksm\"" in it.toString().lowercase() }.flatMap(::assetsOf).filter { it.symbol.lowercase() == "ksm" }

            assertTrue(path, ksm.any { it.chainId == kusamaChainId })
            ksm.forEach { assertFalse("$path ${it.chainName}", mixinFor(it).isBuyEnabled(it.chainId, it.id)) }
        }
    }

    @Test
    fun `only moonpay is offered, and only for DOT, while coinbase needs a server`() {
        val offered = assetsWithASeller(published).filter { offers(it).isNotEmpty() }

        assertEquals(setOf("dot"), offered.map { it.symbol.lowercase() }.toSet())
        assertEquals(setOf(listOf("Moonpay")), offered.map(::offers).toSet())
    }

    @Test
    fun `moonpay sells DOT on the Polkadot relay chain in both lists`(): Unit = runBlocking {
        listOf(published, bundled).forEach { path ->
            val dot = relayDot(path)

            assertTrue(path, "Moonpay" in offers(dot))
            assertTrue(path, mixinFor(dot).isBuyEnabled(dot.chainId, dot.id))
        }
    }

    @Test
    fun `moonpay opens without a choice when ramp is the only other seller`(): Unit = runBlocking {
        val dot = relayDot(published, "moonpay", "ramp")
        val mixin = mixinFor(dot)

        mixin.buyClicked(dot.chainId, dot.id, ADDRESS)

        assertTrue(mixin.integrateWithBuyProviderEvent.value!!.peekContent().provider is MoonPayProvider)
        assertNull(mixin.showProviderChooserEvent.value)
    }

    @Test
    fun `an unknown seller does not remove the known ones`() {
        assertEquals(listOf("Moonpay"), offers(relayDot(published, "newseller", "moonpay", "ramp", "coinbase")))
        assertEquals(listOf("Moonpay"), offers(relayDot(published, "moonpay", "newseller")))
        assertEquals(emptyList<String>(), offers(relayDot(published, "newseller")))
    }

    private companion object {
        const val ADDRESS = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY"
    }
}
