package jp.co.soramitsu.common.wallet

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraStats
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTransaction
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraTxStatus
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinEsploraUtxo
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerClient
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinPaymentAddress
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendPlanner
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSelectionException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendRequest
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendService
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinSendServiceException
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinUtxoSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BitcoinSendServiceTest {

    @Test
    fun `prepares signed transaction from selected utxos without broadcasting`() = runBlocking {
        val client = FakeBitcoinIndexerClient()
        val prepared = BitcoinSendService(client).prepare(request())

        assertEquals(282L, prepared.plan.feeSats)
        assertEquals(49_718L, prepared.plan.changeSats)
        assertEquals(EXPECTED_TXID, prepared.transaction.txid)
        assertEquals(EXPECTED_TX_HEX, prepared.transaction.txHex)
        assertNull(client.lastBroadcastTxHex)
    }

    @Test
    fun `quotes sweeps and signs exact standard output scripts without broadening wallet input support`() = runBlocking {
        val client = FakeBitcoinIndexerClient()
        val hash = "000102030405060708090a0b0c0d0e0f10111213"
        val scripts = mapOf(
            "112D2adLM3UKy4Z4giRbReR6gjWuvHUqB" to "76a914${hash}88ac",
            "31h38a54tFMrR8kzBnP2241MFD2EUHtGha" to "a914${hash}87",
            "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3" to
                "00201863143c14c5166804bd19203356da136c985678cd4d27a1b8c6329604903262",
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0" to
                "512079be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
        )
        for ((address, script) in scripts) {
            val recipient = if (address.startsWith("bc")) address.uppercase() else address
            val decoded = BitcoinPaymentAddress.decode(recipient, BitcoinIndexerRoutes.Network.Mainnet)
            val send = request().copy(recipientAddress = recipient)
            val prepared = BitcoinSendService(client).prepare(send)
            val bytes = script.length / 2
            val fee = (11 + 68 + 31 + 9 + bytes) * 2L
            assertEquals(fee, prepared.plan.feeSats)
            assertEquals(fee, prepared.transaction.feeSats)
            assertEquals(address, prepared.plan.recipientAddress)
            assertEquals(true, prepared.transaction.txHex.contains("50c3000000000000" + bytes.toString(16) + script))
            val sweep = BitcoinSendPlanner(client).plan(0, send.sources, recipient, feeRateSatPerVbyte = 2.0, sendMax = true)
            assertEquals(fee - 62, sweep.feeSats)
            assertEquals(100_000 - sweep.feeSats, sweep.amountSats)
            assertNull(sweep.changeAddress)
            val dust = assertThrows(BitcoinUtxoSelectionException::class.java) {
                runBlocking { BitcoinSendService(client).prepare(send.copy(amountSats = decoded.type.dustSats - 1)) }
            }
            assertEquals(BitcoinUtxoSelectionException.Code.AMOUNT_BELOW_DUST, dust.code)
            assertThrows(IllegalArgumentException::class.java) { runBlocking { BitcoinSendService(client).prepare(send.copy(changeAddress = recipient)) } }
            assertThrows(IllegalArgumentException::class.java) { runBlocking {
                BitcoinSendService(client).prepare(send.copy(sources = listOf(BitcoinUtxoSource(recipient))))
            } }
        }
        assertNull(client.lastBroadcastTxHex)
    }

    @Test
    fun `base58 checksums witness checksums padding and chain are mandatory`() {
        val main = BitcoinIndexerRoutes.Network.Mainnet
        val test = BitcoinIndexerRoutes.Network.Testnet
        for (address in listOf("mfWyW5fc9NUj75YAnFgoRLrjxgLDn2MMth", "2MsFFCK16VhsCcvPXruztdzzcTZEQCbNKjJ",
            "tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3q0sl5k7",
            "tb1pqqqqp399et2xygdj5xreqhjjvcmzhxw4aywxecjdzew6hylgvsesf3hn0c")) {
            assertEquals(address, BitcoinPaymentAddress.decode(address, test).address)
            assertThrows(IllegalArgumentException::class.java) { BitcoinPaymentAddress.decode(address, main) }
        }
        for (bad in listOf("112D2adLM3UKy4Z4giRbReR6gjWuvHUqC", "31h38a54tfMrR8kzBnP2241MFD2EUHtGha",
            "1112D2adLM3UKy4Z4giRbReR6gjWuvHUqB", "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kemeawh",
            "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqh2y7hd",
            "tb1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vpggkg4j")) {
            assertThrows(IllegalArgumentException::class.java) { BitcoinPaymentAddress.decode(bad, if (bad.startsWith("tb")) test else main) }
        }
    }

    @Test
    fun `sends signed transaction and requires matching broadcast txid`() = runBlocking {
        val client = FakeBitcoinIndexerClient(broadcastResponse = EXPECTED_TXID.uppercase())
        val result = BitcoinSendService(client).send(request(baseUrl = "https://bitcoin.example/api"))

        assertEquals(EXPECTED_TXID, result.broadcastTxid)
        assertEquals(EXPECTED_TXID, result.prepared.transaction.txid)
        assertEquals(EXPECTED_TX_HEX, client.lastBroadcastTxHex)
        assertEquals(BitcoinIndexerRoutes.Network.Mainnet, client.lastBroadcastNetwork)
        assertEquals("https://bitcoin.example/api", client.lastBroadcastBaseUrl)
    }

    @Test
    fun `rejects broadcast txid mismatches`() {
        val client = FakeBitcoinIndexerClient(broadcastResponse = "22".repeat(32))

        val error = assertThrows(BitcoinSendServiceException::class.java) {
            runBlocking {
                BitcoinSendService(client).send(request())
            }
        }

        assertEquals(BitcoinSendServiceException.Code.BROADCAST_TXID_MISMATCH, error.code)
    }

    private class FakeBitcoinIndexerClient(
        private val broadcastResponse: String = EXPECTED_TXID
    ) : BitcoinIndexerClient {
        var lastBroadcastTxHex: String? = null
            private set
        var lastBroadcastNetwork: BitcoinIndexerRoutes.Network? = null
            private set
        var lastBroadcastBaseUrl: String? = null
            private set

        override suspend fun address(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): BitcoinEsploraAddress {
            return BitcoinEsploraAddress(
                address = address,
                chainStats = BitcoinEsploraStats(0, 0, 0, 0, 0),
                mempoolStats = BitcoinEsploraStats(0, 0, 0, 0, 0)
            )
        }

        override suspend fun utxos(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): List<BitcoinEsploraUtxo> {
            return listOf(
                BitcoinEsploraUtxo(
                    txid = TXID,
                    vout = 1,
                    value = 100_000,
                    status = BitcoinEsploraTxStatus(confirmed = true)
                )
            )
        }

        override suspend fun transactions(
            address: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?,
            lastSeenTxid: String?,
            mempool: Boolean
        ): List<BitcoinEsploraTransaction> = emptyList()

        override suspend fun feeEstimates(
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): Map<String, Double> = emptyMap()

        override suspend fun broadcastTransaction(
            txHex: String,
            network: BitcoinIndexerRoutes.Network,
            baseUrl: String?
        ): String {
            lastBroadcastTxHex = txHex
            lastBroadcastNetwork = network
            lastBroadcastBaseUrl = baseUrl

            return broadcastResponse
        }
    }

    private companion object {
        const val MNEMONIC = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        const val MAINNET_ADDRESS = "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu"
        const val MAINNET_RECIPIENT = "bc1qslk39wvggqa0vl8nd6jckaz54dw3vk45c5w60m"
        val TXID = "11".repeat(32)
        const val EXPECTED_TXID = "7225dc14e8176719d5f9024fd22f596dcbf5f23c1804576f605686558425d012"
        const val EXPECTED_TX_HEX = "0200000000010111111111111111111111111111111111111111111111111111111111111111110100000000fdffffff0250c300000000000016001487ed12b988403af67cf36ea58b7454ab5d165ab436c2000000000000160014c0cebcd6c3d3ca8c75dc5ec62ebe55330ef910e2024830450221008dc992770d2b510992af76230c1328f13aa750a2c846d580c87f7bdbbb8d979b0220379a44c472c8c85ea32e9345db0251a03d08fb5e1d34bc868faa78c836956ff001210330d54fd0dd420a6e5f8d3624f5f3482cae350f79d5f0753bf5beef9c2d91af3c00000000"

        fun request(baseUrl: String? = null): BitcoinSendRequest {
            return BitcoinSendRequest(
                mnemonic = MNEMONIC,
                amountSats = 50_000,
                sources = listOf(BitcoinUtxoSource(MAINNET_ADDRESS)),
                recipientAddress = MAINNET_RECIPIENT,
                changeAddress = MAINNET_ADDRESS,
                feeRateSatPerVbyte = 2.0,
                baseUrl = baseUrl
            )
        }
    }
}
