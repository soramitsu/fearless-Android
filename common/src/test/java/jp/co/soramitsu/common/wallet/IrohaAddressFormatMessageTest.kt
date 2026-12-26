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

        for (network in listOf(taira, nexus)) {
            val message = if (network.dataModel == IrohaDataModel.KEYED) R.string.iroha_recipient_newer else R.string.iroha_recipient_retired
            assertEquals(message, irohaAddressFormatMessage(address(network, network.otherDataModel)))
            assertEquals(message, irohaAddressFormatMessage(" ${address(network, network.otherDataModel)}\n"))
            assertNull(irohaAddressFormatMessage(address(network, network.dataModel)))
        }
        for (text in listOf("", "test", "alice", address(taira, taira.otherDataModel).dropLast(1), "5CDayXd3cDCWpBkSXVsVfhE5bWKyTZdD3D1XUinR1ezS1sGn")) {
            assertNull(text, irohaAddressFormatMessage(text))
        }
    }

    @Test
    fun `an address of another network than the selected one has no message`() {
        val taira = UniversalWalletRegistry.taira
        val nexus = UniversalWalletRegistry.nexus
        val other = address(taira, taira.otherDataModel)
        val message = if (tairaCommits) R.string.iroha_recipient_retired else R.string.iroha_recipient_newer

        for (chainId in taira.chainIds) assertEquals(chainId, message, irohaAddressFormatMessage(other, chainId))
        for (chainId in nexus.chainIds + "bitcoin:mainnet" + "polkadot") assertNull(chainId, irohaAddressFormatMessage(other, chainId))
    }
}
