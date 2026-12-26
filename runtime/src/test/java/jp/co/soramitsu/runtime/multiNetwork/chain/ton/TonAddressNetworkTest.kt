package jp.co.soramitsu.runtime.multiNetwork.chain.ton

import jp.co.soramitsu.common.data.network.ton.AccountStatus
import jp.co.soramitsu.common.data.network.ton.TonAccountData
import jp.co.soramitsu.common.utils.toUserFriendly
import jp.co.soramitsu.common.utils.tonAccountId
import jp.co.soramitsu.common.utils.v4r2tonAddress
import jp.co.soramitsu.runtime.ext.isValidRecipientAddress
import jp.co.soramitsu.runtime.multiNetwork.chain.remote.model.ChainRemote
import jp.co.soramitsu.runtime.multiNetwork.chain.toChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TonAddressNetworkTest {
    private val mainnet = ChainRemote(
        "-239", null, null, "TON", null, emptyList(), emptyList(), null, null, 0, emptyList(), null,
        ecosystem = "ton"
    ).toChain()
    private val testnet = mainnet.copy(id = "-3", isTestNet = true)

    @Test
    fun `testnet only receive addresses preserve flags including in history and fail mainnet entry`() {
        val publicKey = ByteArray(32)
        val raw = publicKey.tonAccountId(true)
        assertEquals(raw, publicKey.tonAccountId(false))
        assertTrue(mainnet.isValidRecipientAddress(raw))
        assertTrue(testnet.isValidRecipientAddress(raw))
        for (bounce in listOf(true, false)) {
            val main = publicKey.v4r2tonAddress(false, bounce)
            val test = publicKey.v4r2tonAddress(true, bounce)
            assertTrue(mainnet.isValidRecipientAddress(main))
            assertTrue(testnet.isValidRecipientAddress(main))
            assertFalse(mainnet.isValidRecipientAddress(test))
            assertTrue(testnet.isValidRecipientAddress(test))
            assertFalse(testnet.isValidRecipientAddress(test.dropLast(1) + if (test.last() == 'A') "B" else "A"))
            assertEquals(test, raw.toUserFriendly(wallet = !bounce, testnet = true))
        }
    }

    @Test
    fun `uninitialized accounts can receive nonbounceable transfers on both networks`() {
        val account = TonAccountData("addr", 0, 0, AccountStatus.uninit, emptyList(), false)
        for (testnet in listOf(true, false)) {
            val bounce = ByteArray(32).v4r2tonAddress(testnet, true)
            val nonBounce = ByteArray(32).v4r2tonAddress(testnet, false)
            assertTrue(isBounce(bounce, account))
            assertFalse(isBounce(nonBounce, account))
            assertTrue(isBounce(nonBounce, account.copy(status = AccountStatus.active)))
        }
    }
}
