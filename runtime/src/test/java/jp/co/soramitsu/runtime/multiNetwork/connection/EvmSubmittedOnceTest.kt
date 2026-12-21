package jp.co.soramitsu.runtime.multiNetwork.connection

import jp.co.soramitsu.testshared.network.DroppingServer
import jp.co.soramitsu.testshared.network.DroppingServer.Reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class EvmSubmittedOnceTest {
    private val blockNumber = Reply(200, """{"jsonrpc":"2.0","id":0,"result":"0x10"}""")

    @Test
    fun `a transaction whose answer was lost goes to an http node once`() {
        val refusal = """{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"insufficient funds for gas * price + value"}}"""
        listOf(Reply(200, refusal), Reply(429, "slow down"), Reply(400, "bad request")).forEach { second ->
            DroppingServer({ _, body -> "eth_sendRawTransaction" in body }, { _, _ -> blockNumber }) { second }.use { server ->
                val connection = EVMConnection.HTTP(server.url) {}
                connection.web3j.ethBlockNumber().send()
                assertThrows(IOException::class.java) { connection.web3j.ethSendRawTransaction("0x02aa").send() }
                assertEquals(1, server.submissions.size)
                connection.close()
                assertThrows(IOException::class.java) { connection.web3j.ethSendRawTransaction("0x02aa").send() }
                assertEquals("A closed connection reaches no node", 1, server.submissions.size)
            }
        }
    }

    @Test
    fun `a read whose answer was lost is still asked again`() {
        // Only the second block number is dropped, on the connection the first one left open.
        DroppingServer({ _, body -> "eth_blockNumber" in body }, { _, _ -> Reply(200, """{"jsonrpc":"2.0","id":0,"result":"0x1"}""") }) { blockNumber }
            .use { server ->
                val connection = EVMConnection.HTTP(server.url) {}
                connection.web3j.ethChainId().send()
                assertEquals(0x10L, connection.web3j.ethBlockNumber().send().blockNumber.toLong())
                assertEquals(2, server.submissions.size)
                connection.close()
            }
    }
}
