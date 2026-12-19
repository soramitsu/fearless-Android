package jp.co.soramitsu.common.wallet

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.JsonParser
import jp.co.soramitsu.common.data.network.solana.RetrofitSolanaRpcClient
import jp.co.soramitsu.common.data.network.solana.SolanaPublicKeyCodec
import jp.co.soramitsu.common.data.network.solana.SolanaRpcApi
import jp.co.soramitsu.common.data.network.solana.SolanaTokenProgram
import jp.co.soramitsu.common.data.network.solana.SolanaTransactionHistorySync
import jp.co.soramitsu.common.data.network.solana.SolanaTransferTransactionBuilder
import jp.co.soramitsu.common.model.UniversalWalletIndexedTransactionDirection
import jp.co.soramitsu.common.model.UniversalWalletIndexedTransactionStatus
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** All responses use synthetic public addresses. No HTTP transport or signing is involved. */
class SolanaRpcHistoryTest {
    @Test
    fun checkedAndLegacyCreditsReachExistingTokenAccountsWithoutWalletKeys() = runBlocking {
        for (program in SolanaTokenProgram.entries) {
            val rpc = Fixture(program)
            rpc.add(1, rpc.token(1, rpc.ata, "transferChecked"), rpc.ata)
            rpc.add(2, rpc.token(2, EXTRA, "transfer"), EXTRA)
            val first = rpc.tokens(limit = 1)
            val next = requireNotNull(first.pageInfo.nextCursor)
            assertTrue(SolanaTransactionHistorySync.isRpcCursor(next))
            val second = rpc.tokens(next, 1)
            assertNull(second.pageInfo.nextCursor)
            assertEquals(listOf(id(2), id(1)), listOf(first, second).map { it.transactions.single().transactionId })
            for (row in listOf(first.transactions.single(), second.transactions.single())) {
                assertEquals(UniversalWalletIndexedTransactionDirection.Incoming, row.direction)
                assertEquals(PEER, row.counterpartyAddress)
                assertEquals(if (program == SolanaTokenProgram.Token2022) "99" else "100", row.amount)
                assertNull(row.feeAmount)
            }
            assertTrue(rpc.checked == rpc.requests && rpc.checked > 0)
            assertEquals(listOf(id(2), id(1)), rpc.bodies)
        }
    }

    @Test
    fun deduplicatesOverlappingFeedsAndUsesFullOutgoingDebitDespiteWithholding() = runBlocking {
        val rpc = Fixture(SolanaTokenProgram.Token2022)
        rpc.add(3, rpc.token(3, rpc.ata, "transferChecked", outgoing = true), WALLET, rpc.ata)
        rpc.add(2, rpc.token(2, EXTRA, "transfer"), EXTRA)
        rpc.add(1, rpc.token(1, rpc.ata, "transferChecked", create = true), WALLET, rpc.ata)
        val rows = rpc.tokens().transactions
        assertEquals(listOf(id(3), id(2), id(1)), rows.map { it.transactionId })
        assertEquals(UniversalWalletIndexedTransactionDirection.Outgoing, rows.first().direction)
        assertEquals("100", rows.first().amount)
        assertEquals(PEER, rows.first().counterpartyAddress)
        assertEquals("99", rows.last().amount)
        assertEquals(3, rpc.bodies.size)
    }

    @Test
    fun rejectsUnprovenTokenCreditsAndUnrelatedTransfers() = runBlocking {
        for (fault in listOf("mint", "owner", "program", "precision", "debit", "credit", "overflow", "duplicate", "wrong-cp")) {
            val rpc = Fixture()
            rpc.add(1, rpc.token(1, rpc.ata, "transfer", fault), rpc.ata)
            assertTrue(fault, rpc.tokens().transactions.isEmpty())
        }
        val rpc = Fixture()
        rpc.add(1, rpc.token(1, rpc.ata, "transferChecked").replace("\"decimals\":6", "\"decimals\":true"), rpc.ata)
        assertTrue(rpc.tokens().transactions.isEmpty())
    }

    @Test
    fun splitCheckedPaymentCreditsOnlyTheNetUnitsAndChargesTheSenderOnce() = runBlocking {
        for (program in SolanaTokenProgram.entries) {
            val rpc = Fixture(program)
            rpc.add(3, rpc.split(3, outgoing = true).toString(), WALLET, rpc.ata)
            rpc.add(2, rpc.split(2).toString(), rpc.ata)
            rpc.add(1, rpc.split(1, create = true).toString(), WALLET, rpc.ata)
            val page = rpc.tokens(limit = 1)
            val tail = rpc.tokens(requireNotNull(page.pageInfo.nextCursor))
            val rows = page.transactions + tail.transactions
            assertEquals(listOf(id(3), id(2), id(1)), rows.map { it.transactionId })
            assertNull(tail.pageInfo.nextCursor)
            val outgoing = rows.first()
            assertEquals(UniversalWalletIndexedTransactionDirection.Outgoing, outgoing.direction)
            assertEquals("100", outgoing.amount)
            assertEquals("5000", outgoing.feeAmount)
            assertEquals(PEER, outgoing.counterpartyAddress)
            for (incoming in rows.drop(1)) {
                assertEquals(UniversalWalletIndexedTransactionDirection.Incoming, incoming.direction)
                assertEquals(if (program == SolanaTokenProgram.Token2022) "99" else "100", incoming.amount)
                assertNull(incoming.feeAmount)
                assertEquals(PEER, incoming.counterpartyAddress)
            }
        }
    }

    @Test
    fun rejectsSplitPaymentsThatCannotBeBoundToOneSignerAndOneCredit() = runBlocking {
        for (fault in listOf(
            "unsigned", "different authority", "distinct owner", "different mint", "different decimals", "different program",
            "other target", "duplicate source", "alternate action", "debit", "credit", "missing receipt", "extra balance",
            "inner transfer", "unexpected SOL", "extra instruction", "failed", "overflow", "zero", "wrong creation"
        )) {
            val rpc = Fixture()
            val create = fault == "wrong creation"
            val body = rpc.split(1, create = create)
            val message = body["transaction"].asJsonObject["message"].asJsonObject
            val meta = body["meta"].asJsonObject
            val instructions = message["instructions"].asJsonArray
            val first = instructions[0].asJsonObject
            val parsed = first["parsed"].asJsonObject
            val info = parsed["info"].asJsonObject
            val pre = meta["preTokenBalances"].asJsonArray
            val post = meta["postTokenBalances"].asJsonArray
            when (fault) {
                "unsigned" -> message["accountKeys"].asJsonArray[0].asJsonObject.addProperty("signer", false)
                "different authority" -> info.addProperty("authority", EXTRA)
                "distinct owner" -> pre[0].asJsonObject.addProperty("owner", EXTRA)
                "different mint" -> info.addProperty("mint", EXTRA)
                "different decimals" -> info["tokenAmount"].asJsonObject.addProperty("decimals", 9)
                "different program" -> first.addProperty("programId", SolanaTokenProgram.Token2022.programAddress)
                "other target" -> info.addProperty("destination", EXTRA)
                "duplicate source" -> info.addProperty("source", key(6))
                "alternate action" -> parsed.addProperty("type", "transfer")
                "debit" -> pre[0].asJsonObject["uiTokenAmount"].asJsonObject.addProperty("amount", "61")
                "credit" -> post[1].asJsonObject["uiTokenAmount"].asJsonObject.addProperty("amount", "99")
                "missing receipt" -> post.remove(1)
                "extra balance" -> post.add(post[0].deepCopy().asJsonObject.apply { addProperty("accountIndex", 3) })
                "inner transfer" -> meta["innerInstructions"].asJsonArray.add(JsonObject().apply {
                    addProperty("index", 0)
                    add("instructions", instructions.deepCopy())
                })
                "unexpected SOL" -> meta["postBalances"].asJsonArray.set(3, JsonPrimitive(2))
                "extra instruction" -> instructions.add(JsonObject().apply { addProperty("programId", MINT) })
                "failed" -> meta.add("err", JsonObject())
                "overflow" -> info["tokenAmount"].asJsonObject.addProperty("amount", "18446744073709551616")
                "zero" -> info["tokenAmount"].asJsonObject.addProperty("amount", "0")
                "wrong creation" -> info.addProperty("account", EXTRA)
            }
            rpc.add(1, body.toString(), rpc.ata)
            assertTrue(fault, rpc.tokens().transactions.isEmpty())
        }
    }

    @Test
    fun walletAndAssociatedAccountRemainUsableWhenOwnerRpcRefused() = runBlocking {
        val rpc = Fixture()
        rpc.refuseInventory = true
        rpc.add(1, rpc.token(1, rpc.ata, "transferChecked"), rpc.ata)
        assertEquals("100", rpc.tokens().transactions.single().amount)
        rpc.cancelInventory = true
        assertTrue(runCatching { rpc.tokens() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun sparsePagesScanAtMostEightSignaturesAndContinuePastPrunedBodies() = runBlocking {
        val rpc = Fixture()
        for (n in 12 downTo 5) rpc.add(n, if (n == 10) "null" else native(n, action = "allocate"), WALLET)
        rpc.add(4, native(4), WALLET)
        rpc.add(3, "null", WALLET)
        rpc.add(2, native(2, incoming = true), WALLET)
        rpc.add(1, native(1, failed = true), WALLET)
        val first = rpc.sync.history(WALLET)
        assertTrue(first.transactions.isEmpty())
        assertEquals(8, rpc.bodies.size)
        val second = rpc.sync.history(WALLET, before = requireNotNull(first.pageInfo.nextCursor))
        assertEquals(listOf(id(4), id(2), id(1)), second.transactions.map { it.transactionId })
        assertNull(second.pageInfo.nextCursor)
        assertEquals("1000000", second.transactions.first().amount)
        assertEquals("5000", second.transactions.first().feeAmount)
        assertEquals(PEER, second.transactions.first().counterpartyAddress)
        assertNull(second.transactions[1].feeAmount)
        assertEquals(UniversalWalletIndexedTransactionStatus.Failed, second.transactions.last().status)
        assertEquals(12, rpc.bodies.distinct().size)
    }

    @Test
    fun rejectsWrongClusterBadCursorUnorderedSlotsAndUnboundBodies() = runBlocking {
        val wrong = Fixture().apply { genesis = UniversalWalletRegistry.solanaDevnet.genesisHash }
        assertTrue(runCatching { wrong.sync.history(WALLET) }.isFailure)
        assertEquals(0, wrong.requests)
        val rpc = Fixture()
        assertTrue(runCatching { rpc.sync.history(WALLET, before = "solrpc1:untrusted") }.isFailure)
        assertTrue(runCatching { rpc.sync.history("../bad") }.isFailure)
        assertEquals(0, rpc.requests)
        rpc.add(1, native(1), WALLET)
        rpc.add(2, native(2), WALLET)
        assertTrue(runCatching { rpc.sync.history(WALLET) }.isFailure)
        for (bad in listOf(native(1).replace(id(1), id(2)), native(1).replace("\"slot\":1", "\"slot\":2"))) {
            val mismatched = Fixture()
            mismatched.add(1, bad, WALLET)
            assertTrue(runCatching { mismatched.sync.history(WALLET) }.isFailure)
        }
    }

    @Test
    fun cursorBoundToWalletMintAndInventoryAndLimitsToFourPayments() = runBlocking {
        val rpc = Fixture()
        for (n in 8 downTo 1) rpc.add(n, rpc.token(n, rpc.ata, "transferChecked"), rpc.ata)
        val page = rpc.tokens()
        assertEquals(4, page.transactions.size)
        val cursor = requireNotNull(page.pageInfo.nextCursor)
        assertFalse(SolanaTransactionHistorySync.isRpcCursor("something-else"))
        assertTrue(runCatching { rpc.sync.history(PEER, before = cursor) }.isFailure)
        rpc.refuseInventory = true
        assertTrue(runCatching { rpc.tokens(cursor) }.isFailure)
        rpc.refuseInventory = false
        val last = rpc.tokens(cursor)
        assertNull(last.pageInfo.nextCursor)
        assertEquals((8 downTo 1).map(::id), rpc.bodies)
    }

    private class Fixture(val program: SolanaTokenProgram = SolanaTokenProgram.SplToken) : SolanaRpcApi {
        val sync = SolanaTransactionHistorySync(RetrofitSolanaRpcClient(this))
        var genesis = UniversalWalletRegistry.solanaMainnet.genesisHash
        val ata = SolanaTransferTransactionBuilder.deriveAssociatedTokenAccountAddress(WALLET, MINT, program)
        private val feeds = mutableMapOf<String, MutableList<Int>>()
        private val transactions = mutableMapOf<String, String>()
        var checked = 0
        var requests = 0
        var refuseInventory = false
        var cancelInventory = false
        val bodies = mutableListOf<String>()

        fun add(n: Int, transaction: String, vararg addresses: String) {
            transactions[id(n)] = transaction
            addresses.forEach { feeds.getOrPut(it) { mutableListOf() } += n }
        }

        suspend fun tokens(cursor: String? = null, limit: Int = 100) =
            sync.history(WALLET, MINT, isNative = false, decimals = 6, before = cursor, limit = limit)

        override suspend fun postJsonRpc(url: String, body: JsonObject): JsonObject {
            assertEquals(UniversalWalletRegistry.solanaMainnet.rpcUrl, url)
            val method = body["method"].asString
            val result = if (method == "getGenesisHash") {
                checked++
                "\"$genesis\""
            } else {
                assertEquals(++requests, checked)
                val params = body["params"].asJsonArray
                val address = params[0].asString
                val config = params[params.size() - 1].asJsonObject
                assertEquals("finalized", config["commitment"].asString)
                when (method) {
                    "getAccountInfo" -> {
                        assertEquals(MINT, address)
                        """{"context":{"slot":50},"value":{"owner":"${program.programAddress}","executable":false,"lamports":5,"data":["","base64"]}}"""
                    }
                    "getTokenAccountsByOwner" -> {
                        if (cancelInventory) throw CancellationException()
                        if (refuseInventory) throw java.io.IOException()
                        assertEquals(program.programAddress, params[1].asJsonObject["programId"].asString)
                        """{"context":{"slot":50},"value":[{"pubkey":"$EXTRA","account":{"owner":"${program.programAddress}","lamports":5,
                            "executable":false,"data":{"parsed":{"type":"account","info":{"mint":"$MINT","owner":"$WALLET",
                            "state":"initialized","tokenAmount":{"amount":"1","decimals":6}}}}}}]}"""
                    }
                    "getSignaturesForAddress" -> {
                        val ids = feeds[address].orEmpty()
                        val before = config["before"]?.asString
                        val offset = if (before == null) 0 else ids.indexOfFirst { id(it) == before }.also { require(it >= 0) } + 1
                        ids.drop(offset).take(config["limit"].asInt).joinToString(",", "[", "]") {
                            """{"signature":"${id(it)}","slot":$it}"""
                        }
                    }
                    "getTransaction" -> {
                        assertEquals("jsonParsed", config["encoding"].asString)
                        assertEquals(0, config["maxSupportedTransactionVersion"].asInt)
                        bodies += address
                        transactions.getValue(address)
                    }
                    else -> error("unexpected RPC")
                }
            }
            return JsonParser.parseString("""{"jsonrpc":"2.0","id":${body["id"]},"result":$result}""").asJsonObject
        }

        fun split(n: Int, outgoing: Boolean = false, create: Boolean = false): JsonObject {
            val body = JsonParser.parseString(token(n, ata, "transferChecked", outgoing = outgoing, create = create)).asJsonObject
            val message = body["transaction"].asJsonObject["message"].asJsonObject
            val keys = message["accountKeys"].asJsonArray
            val second = keys.size()
            for (key in listOf(key(6), program.programAddress)) keys.add(JsonObject().apply { addProperty("pubkey", key) })
            keys.forEachIndexed { index, entry -> entry.asJsonObject.addProperty("signer", index == 0) }
            val instructions = message["instructions"].asJsonArray
            if (create) {
                val creation = instructions[0].asJsonObject["parsed"].asJsonObject["info"].asJsonObject
                creation.addProperty("source", PEER)
                creation.addProperty("tokenProgram", program.programAddress)
                creation.addProperty("systemProgram", SolanaTransferTransactionBuilder.SYSTEM_PROGRAM_ADDRESS)
            }
            val first = instructions.last().asJsonObject
            val info = first["parsed"].asJsonObject["info"].asJsonObject
            info.addProperty("authority", if (outgoing) WALLET else PEER)
            info["tokenAmount"].asJsonObject.addProperty("amount", "60")
            val next = first.deepCopy()
            val other = next["parsed"].asJsonObject["info"].asJsonObject
            other.addProperty("source", key(6))
            other["tokenAmount"].asJsonObject.addProperty("amount", "40")
            instructions.add(next)
            val meta = body["meta"].asJsonObject
            val pre = meta["preTokenBalances"].asJsonArray
            val post = meta["postTokenBalances"].asJsonArray
            pre[0].asJsonObject["uiTokenAmount"].asJsonObject.addProperty("amount", "60")
            pre.add(pre[0].asJsonObject.deepCopy().apply {
                addProperty("accountIndex", second)
                get("uiTokenAmount").asJsonObject.addProperty("amount", "40")
            })
            post.add(post[0].asJsonObject.deepCopy().apply { addProperty("accountIndex", second) })
            val rent = if (create) 2_039_280 else 0
            val balances = MutableList(keys.size()) { 0 }
            balances[0] = 5_000_000
            meta.add("preBalances", JsonParser.parseString(balances.toString()))
            balances[0] -= 5000 + rent
            balances[2] += rent
            meta.add("postBalances", JsonParser.parseString(balances.toString()))
            meta.add("innerInstructions", JsonParser.parseString("[]"))
            return body
        }

        fun token(n: Int, account: String, kind: String, fault: String = "", outgoing: Boolean = false, create: Boolean = false): String {
            val sender = if (outgoing) WALLET else PEER
            val recipient = if (outgoing) PEER else WALLET
            val other = key(9)
            val source = if (outgoing) account else other
            val destination = if (outgoing) other else account
            val programId = program.programAddress
            fun balance(index: Int, owner: String, amount: String): String {
                val mint = if (fault == "mint") EXTRA else MINT
                val prog = if (fault == "program") MINT else programId
                val decimals = if (fault == "precision") 5 else 6
                return """{"accountIndex":$index,"owner":"$owner","mint":"$mint","programId":"$prog",
                    "uiTokenAmount":{"decimals":$decimals,"amount":"$amount"}}"""
            }
            val initial = balance(1, sender, if (fault == "debit") "98" else "100")
            val before = if (create) initial else initial + "," + balance(2, recipient, "0")
            val units = when (fault) {
                "credit" -> "99"
                "overflow" -> "18446744073709551616"
                else -> if (program == SolanaTokenProgram.Token2022) "99" else "100"
            }
            val after = balance(1, if (fault == "wrong-cp") WALLET else sender, "0") + "," +
                balance(2, if (fault == "owner") PEER else recipient, units) + if (fault == "duplicate") ",$initial" else ""
            val fields = if (kind == "transfer") """"amount":"100"""" else
                """"mint":"$MINT","tokenAmount":{"decimals":6,"amount":"100"}"""
            val createKeys = if (create) """,{"pubkey":"$WALLET"}""" else ""
            val createIx = if (create) """{"programId":"${SolanaTransferTransactionBuilder.ASSOCIATED_TOKEN_PROGRAM_ADDRESS}",
                "parsed":{"type":"createIdempotent","info":{"account":"$destination","wallet":"$recipient","mint":"$MINT"}}},""" else ""
            return """{"slot":$n,"blockTime":1710000000,"transaction":{"signatures":["${id(n)}"],"message":{
                "accountKeys":[{"pubkey":"$sender"},{"pubkey":"$source"},{"pubkey":"$destination"},{"pubkey":"$MINT"}$createKeys],
                "instructions":[$createIx{"programId":"$programId","parsed":{"type":"$kind","info":{"source":"$source",
                "destination":"$destination",$fields}}}]}},"meta":{"fee":5000,"err":null,"preTokenBalances":[$before],"postTokenBalances":[$after]}}"""
        }
    }

    private companion object {
        fun key(n: Int) = SolanaPublicKeyCodec.encode(ByteArray(32) { n.toByte() })
        val WALLET = key(1)
        val PEER = key(2)
        val MINT = key(3)
        val EXTRA = key(4)
        fun id(n: Int) = "1".repeat(63) + "123456789ABCDEFGHJKLMNPQRSTUVWXYZ"[n]
        fun native(n: Int, action: String = "transfer", incoming: Boolean = false, failed: Boolean = false): String {
            val sender = if (incoming) PEER else WALLET
            val recipient = if (incoming) WALLET else PEER
            return """{"slot":$n,"blockTime":1710000000,"transaction":{"signatures":["${id(n)}"],"message":{
                "accountKeys":[{"pubkey":"$sender"},{"pubkey":"$recipient"}],"instructions":[
                {"programId":"${SolanaTransferTransactionBuilder.SYSTEM_PROGRAM_ADDRESS}","parsed":{"type":"$action",
                "info":{"source":"$sender","destination":"$recipient","lamports":1000000}}}]}},
                "meta":{"fee":5000,"err":${if (failed) "{}" else "null"}}}"""
        }
    }
}
