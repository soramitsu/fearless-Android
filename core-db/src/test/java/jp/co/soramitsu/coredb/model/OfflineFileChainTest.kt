package jp.co.soramitsu.coredb.model

import jp.co.soramitsu.coredb.model.chain.OfflineFileChain
import jp.co.soramitsu.coredb.model.chain.OfflineFileChain.SigningFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineFileChainTest {
    @Test fun offlineParentRetainsTheExactNetworkIdWithoutEnablingAnEndpoint() {
        val original = "retired:test/é"
        val binding = OfflineFileChain.signerBinding(221L, "ab".repeat(32))
        val parent = OfflineFileChain.parent(original, SigningFamily.Substrate, binding)
        assertEquals(OfflineFileChain.ECOSYSTEM, parent.ecosystem)
        assertEquals(original, parent.parentId)
        assertEquals(binding, parent.name)
        assertNull(parent.externalApi)
        assertEquals(parent.id, OfflineFileChain.parentId(original, SigningFamily.Substrate, binding))
        assertNotEquals(parent.id, OfflineFileChain.parentId(original, SigningFamily.Ethereum, binding))
        assertNotEquals(parent.id, OfflineFileChain.parentId("retired:test/e", SigningFamily.Substrate, binding))
        assertFalse(OfflineFileChain.accepts(SigningFamily.Substrate, parent.ecosystem, false))
    }

    @Test fun offlineKeysRequireACompatibleSupportedCatalogDefinition() {
        assertTrue(OfflineFileChain.accepts(SigningFamily.Substrate, "Substrate", false))
        assertTrue(OfflineFileChain.accepts(SigningFamily.Ethereum, "Ethereum", false))
        assertTrue(OfflineFileChain.accepts(SigningFamily.Ethereum, "Substrate", true))
        assertFalse(OfflineFileChain.accepts(SigningFamily.Substrate, "EthereumBased", false))
        assertFalse(OfflineFileChain.accepts(SigningFamily.Substrate, "Ton", false))
        assertFalse(OfflineFileChain.accepts(SigningFamily.Ethereum, "Unrecognized", true))
    }
}
