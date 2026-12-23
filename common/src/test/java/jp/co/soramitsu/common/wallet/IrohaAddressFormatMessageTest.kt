package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.common.utils.irohaAddressFormatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IrohaAddressFormatMessageTest {
    private fun address(network: UniversalWalletRegistry.IrohaNetwork, model: IrohaDataModel) =
        IrohaAddressCodec.encode("11".repeat(32), network.chainDiscriminant, model)

    @Test
    fun `only an address in another format of its network has a message`() {
        val taira = UniversalWalletRegistry.taira
        val nexus = UniversalWalletRegistry.nexus

        assertEquals(R.string.iroha_recipient_retired, irohaAddressFormatMessage(address(taira, IrohaDataModel.KEYED)))
        assertEquals(R.string.iroha_recipient_newer, irohaAddressFormatMessage(" ${address(nexus, IrohaDataModel.COMMITTED)}\n"))
        assertNull(irohaAddressFormatMessage(address(taira, IrohaDataModel.COMMITTED)))
        assertNull(irohaAddressFormatMessage(address(nexus, IrohaDataModel.KEYED)))
        for (text in listOf("", "test", "alice", address(taira, IrohaDataModel.KEYED).dropLast(1), "5CDayXd3cDCWpBkSXVsVfhE5bWKyTZdD3D1XUinR1ezS1sGn")) {
            assertNull(text, irohaAddressFormatMessage(text))
        }
    }

    @Test
    fun `an address of another network than the selected one has no message`() {
        val taira = UniversalWalletRegistry.taira
        val nexus = UniversalWalletRegistry.nexus
        val retired = address(taira, IrohaDataModel.KEYED)

        for (chainId in taira.chainIds) assertEquals(chainId, R.string.iroha_recipient_retired, irohaAddressFormatMessage(retired, chainId))
        for (chainId in nexus.chainIds + "bitcoin:mainnet" + "polkadot") assertNull(chainId, irohaAddressFormatMessage(retired, chainId))
    }
}
