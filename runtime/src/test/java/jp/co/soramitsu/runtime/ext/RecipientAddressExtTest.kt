package jp.co.soramitsu.runtime.ext

import jp.co.soramitsu.common.model.UniversalWalletRegistry
import jp.co.soramitsu.common.utils.IrohaAddressCodec
import jp.co.soramitsu.common.utils.IrohaAddressCodec.RecipientProblem
import jp.co.soramitsu.common.utils.IrohaDataModel
import jp.co.soramitsu.core.utils.isValidAddress
import jp.co.soramitsu.fearless_utils.ss58.SS58Encoder.toAddress
import jp.co.soramitsu.runtime.multiNetwork.chain.nativeWalletChains
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientAddressExtTest {
    private val bitcoin = nativeWalletChains().single { it.id == UniversalWalletRegistry.bitcoinMainnet.id }
    private val solana = nativeWalletChains().single { it.id == UniversalWalletRegistry.solanaMainnet.id }
    private val substrateAddress = ByteArray(32) { 2 }.toAddress(0.toShort())

    @Test
    fun `solana recipients are checked as base58 keys instead of the legacy substrate format`() {
        // The legacy ecosystem value alone rejects every Solana address.
        assertFalse(solana.isValidAddress(SOLANA))
        for (chain in listOf(solana, solana.copy(id = UniversalWalletRegistry.solanaMainnet.chainId))) {
            assertTrue(chain.isValidRecipientAddress(SOLANA))
            assertTrue(chain.isValidRecipientAddress(" $PDA "))
            for (invalid in listOf("", substrateAddress, BITCOIN, SOLANA.take(30), SOLANA + "1", "0" + SOLANA.drop(1), "I" + SOLANA.drop(1))) {
                assertFalse(invalid, chain.isValidRecipientAddress(invalid))
            }
        }
        assertTrue(solana.isAppOwnedPaymentNetwork())
    }

    @Test
    fun `bitcoin recipients must be payable addresses of the chain's own network`() {
        assertFalse(bitcoin.isValidAddress(BITCOIN))
        assertTrue(bitcoin.isValidRecipientAddress(BITCOIN))
        for (invalid in listOf(SOLANA, substrateAddress, "tb1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu", BITCOIN.uppercase().dropLast(1))) {
            assertFalse(invalid, bitcoin.isValidRecipientAddress(invalid))
        }
        val legacy = "112D2adLM3UKy4Z4giRbReR6gjWuvHUqB"
        assertTrue(bitcoin.isValidRecipientAddress(legacy))
        assertFalse(bitcoin.isSameRecipientAddress(legacy, legacy.lowercase()))
        assertFalse(bitcoin.isValidRecipientAddress("mfWyW5fc9NUj75YAnFgoRLrjxgLDn2MMth"))
        assertTrue(bitcoin.isValidRecipientAddress("bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0"))
        assertTrue(bitcoin.isAppOwnedPaymentNetwork())
    }

    @Test
    fun `the same Bitcoin address in either case is the same account and other formats compare exactly`() {
        assertTrue(bitcoin.isSameRecipientAddress(BITCOIN, BITCOIN.uppercase()))
        assertTrue(bitcoin.isSameRecipientAddress(" ${BITCOIN.uppercase()} ", BITCOIN))
        assertFalse(bitcoin.isSameRecipientAddress(BITCOIN, "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"))
        assertTrue(solana.isSameRecipientAddress(SOLANA, SOLANA))
        assertFalse(solana.isSameRecipientAddress(SOLANA, SOLANA.lowercase()))
    }

    @Test
    fun `pending operations render each native network sender without Substrate conversion`() {
        val bitcoinKey = ByteArray(33) { 2 }
        val sender = bitcoin.addressOf(bitcoinKey)
        assertEquals(bitcoin.bitcoinAddressFromPublicKey(bitcoinKey), sender)
        assertTrue(bitcoin.isValidRecipientAddress(sender))
        assertTrue(runCatching { bitcoin.accountIdOf(sender) }.isFailure)
        assertEquals(SOLANA, solana.addressOf(solana.accountIdOf(SOLANA)))
    }

    @Test
    fun `I105 addresses are specific to the ledger and never accept Substrate recipients`() {
        val taira = nativeWalletChains().single { it.id == UniversalWalletRegistry.taira.id }
        val minamoto = nativeWalletChains().single { it.id == UniversalWalletRegistry.nexus.id }
        val key = ByteArray(32) { 1 }
        val test = requireNotNull(taira.irohaAddressFromPublicKey(key))
        val production = requireNotNull(minamoto.irohaAddressFromPublicKey(key))
        assertEquals(test, taira.addressOf(key))
        assertEquals(production, minamoto.addressOf(key))
        assertArrayEquals(key, minamoto.accountIdOf(production))
        if (UniversalWalletRegistry.taira.dataModel == IrohaDataModel.KEYED) {
            assertArrayEquals(key, taira.accountIdOf(test))
        } else {
            // An address of data model 5 commits to the key and does not contain it.
            assertTrue(runCatching { taira.accountIdOf(test) }.isFailure)
        }
        assertTrue(runCatching { minamoto.accountIdOf(test) }.isFailure)
        assertTrue(taira.isValidRecipientAddress(test))
        assertTrue(minamoto.isValidRecipientAddress(production))
        assertFalse(taira.isValidRecipientAddress(production))
        assertFalse(minamoto.isValidRecipientAddress(test))
        assertFalse(minamoto.isValidRecipientAddress(substrateAddress))
        assertFalse(taira.copy(id = "unknown-iroha").isValidRecipientAddress(test))
    }

    @Test
    fun `an address of the network's other format is refused by name`() {
        val taira = nativeWalletChains().single { it.id == UniversalWalletRegistry.taira.id }
        val minamoto = nativeWalletChains().single { it.id == UniversalWalletRegistry.nexus.id }
        val key = "01".repeat(32)
        fun address(network: UniversalWalletRegistry.IrohaNetwork, model: IrohaDataModel) =
            IrohaAddressCodec.encode(key, network.chainDiscriminant, model)
        for ((network, chain, elsewhere) in listOf(
            Triple(UniversalWalletRegistry.taira, taira, minamoto),
            Triple(UniversalWalletRegistry.nexus, minamoto, taira)
        )) {
            val current = address(network, network.dataModel)
            val other = address(network, IrohaDataModel.entries.single { it != network.dataModel })
            val problem = if (network.dataModel == IrohaDataModel.KEYED) RecipientProblem.NEWER else RecipientProblem.RETIRED
            assertNull(chain.irohaRecipientProblem(" $current "))
            assertTrue(chain.isValidRecipientAddress(current))
            assertEquals(problem, chain.irohaRecipientProblem(other))
            assertFalse(chain.isValidRecipientAddress(other))
            assertEquals(RecipientProblem.INVALID, elsewhere.irohaRecipientProblem(other))
            assertEquals(RecipientProblem.INVALID, chain.copy(id = "unknown-iroha").irohaRecipientProblem(current))
            assertNull("other networks have their own checks", solana.irohaRecipientProblem(other))
        }
    }

    @Test
    fun `other chains keep their ecosystem check`() {
        val substrate = solana.copy(id = "polkadot-fixture", externalApi = null, nodes = emptyList())
        assertFalse(substrate.isAppOwnedPaymentNetwork())
        assertTrue(substrate.isValidRecipientAddress(substrateAddress))
        assertFalse(substrate.isValidRecipientAddress(SOLANA))
    }

    private companion object {
        const val SOLANA = "HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk"
        // An associated token account address: a valid key format, judged against the chain only when quoted.
        const val PDA = "J6SUEb4E6DSQWtBpYNMzDsZMGMGdDZ7tPpxbBwFLhb8r"
        const val BITCOIN = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
    }
}
