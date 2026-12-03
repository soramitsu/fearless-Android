package jp.co.soramitsu.account.impl.data.repository

import io.mockk.mockk
import io.mockk.verify
import jp.co.soramitsu.common.data.storage.encrypt.RestoredChainAccount
import jp.co.soramitsu.coredb.dao.FileChainNetwork
import jp.co.soramitsu.coredb.model.chain.OfflineFileChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WalletFileMaterialTest {
    private val child = RestoredChainAccount("historic-id", "ab".repeat(32), "ab".repeat(32), "ED25519", "Independent", true)

    @Test fun absentAndRetiredNetworksRemainOfflineAndCompatibleSignersCanActivate() {
        assertEquals(listOf(child.chainId), WalletFileMaterial.unavailableNetworks(listOf(child), emptyList()))
        val retired = FileChainNetwork(child.chainId, "CatalogUnavailable:Substrate", false)
        assertEquals(listOf(child.chainId), WalletFileMaterial.unavailableNetworks(listOf(child), listOf(retired)))
        val substrate = FileChainNetwork(child.chainId, "Substrate", false)
        assertEquals(emptyList<String>(), WalletFileMaterial.unavailableNetworks(listOf(child), listOf(substrate)))
        val ethereum = substrate.copy(ecosystem = "Ethereum", isEthereumBased = true)
        assertThrows(IllegalArgumentException::class.java) { WalletFileMaterial.unavailableNetworks(listOf(child), listOf(ethereum)) }
        assertEquals(listOf(child.chainId), WalletFileMaterial.unavailableNetworks(listOf(child), listOf(ethereum), rejectMismatch = false))
    }

    @Test fun spareEnrollmentRequiresAnAndroidPayloadAndChecksItsSigningMaterial() {
        val coordinator = mockk<WalletSecretMutationCoordinator>(relaxUnitFun = true)
        val store = AndroidFileWalletStore(mockk(), mockk(), mockk(), coordinator)
        assertThrows(Exception::class.java) { store.validateForSpare("""{"mnemonic":"fixture"}""".encodeToByteArray()) }
        verify(exactly = 0) { coordinator.verifyFileMaterial(any()) }
        val encoded = WalletFileMaterial("Fixture", null, null, null, null, null, null, null, null, null,
            emptyList(), emptyMap()).encode()
        store.validateForSpare(encoded)
        verify(exactly = 1) { coordinator.verifyFileMaterial(match { it.name == "Fixture" }) }
    }

    @Test fun anOfflineParentIsNeverAcceptedAsAFileNetwork() {
        val forged = child.copy(chainId = OfflineFileChain.parentId(child.chainId, OfflineFileChain.SigningFamily.Substrate, OfflineFileChain.signerBinding(1L, child.accountId)))
        assertThrows(IllegalArgumentException::class.java) { WalletFileMaterial.signingFamily(forged) }
    }
}
