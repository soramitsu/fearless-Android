@file:Suppress("PackageNaming")

package jp.co.soramitsu.runtime.multiNetwork.chain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetiredCatalogEndpointTest {
    @Test
    fun `drops retired history and bridge hosts including cached alternate spellings`() {
        assertTrue(isRetiredCatalogEndpoint("https://tachi.soramitsu.co.jp"))
        assertTrue(isRetiredCatalogEndpoint("https://squid-astar-api.squid.TACHI.soramitsu.co.jp.:443/graphql"))
        assertTrue(isRetiredCatalogEndpoint("https://fearless-ton-bridge.tachi.soramitsu.co.jp/bridge"))
        assertTrue(isRetiredCatalogEndpoint("https://fearless-ton-bridge.odachi.soramitsu.co.jp/bridge"))
    }

    @Test
    fun `leaves replacement services and unrelated hosts alone`() {
        assertFalse(isRetiredCatalogEndpoint(null))
        assertFalse(isRetiredCatalogEndpoint("https://connect.ton.org/bridge"))
        assertFalse(isRetiredCatalogEndpoint("https://subquery-history-astar-prod.novasama-tech.org"))
        assertFalse(isRetiredCatalogEndpoint("https://other.odachi.soramitsu.co.jp"))
        assertFalse(isRetiredCatalogEndpoint("https://tachi.soramitsu.co.jp.example.org"))
        assertFalse(isRetiredCatalogEndpoint("https://example.org/tachi.soramitsu.co.jp"))
    }
}
