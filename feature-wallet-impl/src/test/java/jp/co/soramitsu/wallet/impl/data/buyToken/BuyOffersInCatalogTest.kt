package jp.co.soramitsu.wallet.impl.data.buyToken

import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import jp.co.soramitsu.core.models.Asset
import jp.co.soramitsu.feature_wallet_impl.BuildConfig
import jp.co.soramitsu.runtime.multiNetwork.ChainRegistry
import jp.co.soramitsu.runtime.multiNetwork.chain.mapChainLocalToChain
import jp.co.soramitsu.runtime.multiNetwork.chain.mapChainToChainLocal
import jp.co.soramitsu.runtime.multiNetwork.chain.model.kusamaChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.model.polkadotChainId
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.model.ChainRemote
import jp.co.soramitsu.runtime.multiNetwork.chain.toChain
import jp.co.soramitsu.wallet.impl.di.WalletFeatureModule
import jp.co.soramitsu.wallet.impl.domain.model.BuyTokenRegistry
import jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy.BuyMixinProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Who sells the tokens of the shipped network lists. The app registers MoonPay only when the build has its publishable
 * key, and the key is a constant of the build. [thisBuild] is what the app's own module registers here. [withKey] is the
 * same registry when this build has the key, and otherwise MoonPay as a build with the key registers it.
 */
class BuyOffersInCatalogTest {

    @get:Rule
    val instantTaskExecutorRule = InstantTaskExecutorRule()

    private val hasMoonPayKey = BuildConfig.MOONPAY_PUBLIC_KEY.isNotBlank()
    private val thisBuild = WalletFeatureModule().provideBuyTokenIntegration()
    private val withKey = if (hasMoonPayKey) {
        thisBuild
    } else {
        BuyTokenRegistry(listOf(MoonPayProvider(host = BuildConfig.MOONPAY_HOST, publicKey = "pk_test_public")))
    }
    private val bothCases = listOf(thisBuild, withKey)
    private val published = "../remote-config/production/chains/v13/chains.json"
    private val bundled = "../runtime/src/main/assets/local_chains.json"

    private fun offers(asset: Asset, registry: BuyTokenRegistry = withKey): List<String> = registry.availableProviders(asset).map { it.name }

    private fun mixinFor(asset: Asset, registry: BuyTokenRegistry = withKey) = BuyMixinProvider(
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
    fun `bundled USDT offers and stale choices stop when the country becomes known to be in the EEA`(): Unit = runBlocking {
        val clock = Clock.fixed(Instant.parse("2027-01-08T00:00:00Z"), ZoneOffset.UTC)
        val assets = assetsWithASeller(bundled).filter { it.symbol.equals("usdt", ignoreCase = true) && "Moonpay" in offers(it) }
        assertTrue(assets.isNotEmpty())
        for (asset in assets) {
            var country: String? = null
            val provider = MoonPayProvider("buy.moonpay.com", "pk_test", clock) { country }
            val mixin = mixinFor(asset, BuyTokenRegistry(listOf(provider)))
            assertTrue(mixin.isBuyEnabled(asset.chainId, asset.id))
            country = "NO"
            assertFalse(mixin.isBuyEnabled(asset.chainId, asset.id))
            mixin.buyClicked(asset.chainId, asset.id, ADDRESS)
            mixin.providerChosen(provider, asset, ADDRESS)
            assertNull(mixin.integrateWithBuyProviderEvent.value)
            assertNull(mixin.showProviderChooserEvent.value)
        }
    }

    @Test
    fun `ramp is offered for no token of either list`() {
        listOf(published, bundled).forEach { path ->
            val offered = (assetsWithASeller(path) + relayDot(path, "ramp")).filter { asset -> bothCases.any { "Ramp" in offers(asset, it) } }

            assertEquals(path, emptyList<String>(), offered.map { "${it.chainName} ${it.symbol}" })
        }
    }

    @Test
    fun `a token that names only ramp has no buy button`(): Unit = runBlocking {
        listOf(published, bundled).forEach { path ->
            val rampOnly = assetsWithASeller(path).filter { it.purchaseProviders == listOf("ramp") }

            (rampOnly + relayDot(path, "ramp")).forEach { asset ->
                bothCases.forEach { assertFalse("${asset.chainName} ${asset.symbol}", mixinFor(asset, it).isBuyEnabled(asset.chainId, asset.id)) }
            }
        }
    }

    @Test
    fun `KSM has no buy button on any network`(): Unit = runBlocking {
        listOf(published, bundled).forEach { path ->
            val ksm = networks(path).filter { "\"ksm\"" in it.toString().lowercase() }.flatMap(::assetsOf).filter { it.symbol.lowercase() == "ksm" }

            assertTrue(path, ksm.any { it.chainId == kusamaChainId })
            ksm.forEach { asset ->
                bothCases.forEach { assertFalse("$path ${asset.chainName}", mixinFor(asset, it).isBuyEnabled(asset.chainId, asset.id)) }
            }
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

    /**
     * MoonPay's link cannot be built without the key, and the app closed when it tried ("Invalid MoonPay public key").
     * Such a build registers nothing, so no token of either list has a Buy button and nothing leads to the link.
     */
    @Test
    fun `a build without the moonpay key offers no token of either list`(): Unit = runBlocking {
        assumeTrue("this build has a MoonPay key", !hasMoonPayKey)

        assertEquals(emptyList<BuyTokenRegistry.Provider<*>>(), thisBuild.availableProviders)
        listOf(published, bundled).forEach { path ->
            val sold = assetsWithASeller(path) + relayDot(path) + relayDot(path, "moonpay", "ramp", "coinbase")

            assertEquals(path, emptyList<String>(), sold.filter { offers(it, thisBuild).isNotEmpty() }.map { "${it.chainName} ${it.symbol}" })
            sold.forEach { assertFalse("$path ${it.chainName} ${it.symbol}", mixinFor(it, thisBuild).isBuyEnabled(it.chainId, it.id)) }
        }
    }

    private companion object {
        const val ADDRESS = "5GrwvaEF5zXb26Fz9rcQpDWS57CtERHpNehXCPcNoHGKutQY"
    }
}
