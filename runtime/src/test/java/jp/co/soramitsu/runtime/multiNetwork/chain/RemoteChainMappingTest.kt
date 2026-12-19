package jp.co.soramitsu.runtime.multiNetwork.chain

import com.google.gson.Gson
import jp.co.soramitsu.coredb.model.chain.ChainLocal
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.model.ChainRemote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteChainMappingTest {

    @Test
    fun `neither a stale remote catalog nor a migration row can restore retired services`() {
        val history = "https://squid-astar-api.squid.tachi.soramitsu.co.jp/graphql"
        val bridge = "https://fearless-ton-bridge.odachi.soramitsu.co.jp/bridge"
        val staking = "https://example.org/staking"
        val chain = remote(
            """{"chainId":"0x01","name":"Chain","addressPrefix":42,"ecosystem":"Substrate",
                "assets":[],"tonBridgeUrl":"$bridge","externalApi":{
                "history":{"type":"giantsquid","url":"$history"},
                "staking":{"type":"subquery","url":"$staking"}}}"""
        ).toChain()
        assertNull(chain.externalApi?.history)
        assertNull(chain.tonBridgeUrl)
        assertEquals(staking, chain.externalApi?.staking?.url)

        val row = mapChainToChainLocal(chain)
        val staleApi = ChainLocal.ExternalApi(
            staking = row.chain.externalApi?.staking,
            history = ChainLocal.ExternalApi.Section(history, "giantsquid"),
            crowdloans = null
        )
        val stale = row.copy(chain = row.chain.copy(externalApi = staleApi, tonBridgeUrl = bridge))
        val mapped = mapChainLocalToChain(stale)
        assertNull(mapped.externalApi?.history)
        assertNull(mapped.tonBridgeUrl)
        assertEquals(staking, mapped.externalApi?.staking?.url)
    }

    @Test
    fun `an asset without a precision is dropped instead of guessed`() {
        val chain = remote(
            """{"chainId":"0x01","name":"Chain","addressPrefix":42,"ecosystem":"Substrate","assets":[
                {"id":"with","symbol":"dot","precision":10},
                {"id":"without","symbol":"ksm"}
            ]}"""
        ).toChain()

        assertEquals(listOf("with"), chain.assets.map { it.id })
        assertEquals(10, chain.assets.single().precision)
    }

    @Test
    fun `a chain without an address prefix is refused instead of given prefix 0`() {
        val chain = remote("""{"chainId":"0x01","name":"Chain","ecosystem":"Substrate","assets":[]}""")

        assertThrows(IllegalArgumentException::class.java) { chain.toChain() }
    }

    @Test
    fun `an explicit address prefix is kept`() {
        val chain = remote("""{"chainId":"0x01","name":"Chain","addressPrefix":0,"ecosystem":"Substrate","assets":[]}""")

        assertEquals(0, chain.toChain().addressPrefix)
    }

    private fun remote(json: String): ChainRemote = Gson().fromJson(json, ChainRemote::class.java)
}
