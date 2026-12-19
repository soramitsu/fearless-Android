package jp.co.soramitsu.common.data.network.solana

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import jp.co.soramitsu.common.model.UniversalWalletEcosystem
import jp.co.soramitsu.common.model.UniversalWalletIndexedOperationType
import jp.co.soramitsu.common.model.UniversalWalletIndexedTransaction
import jp.co.soramitsu.common.model.UniversalWalletIndexedTransactionDirection
import jp.co.soramitsu.common.model.UniversalWalletIndexedTransactionStatus
import jp.co.soramitsu.common.model.UniversalWalletRegistry
import java.math.BigInteger

/** Only a single explicit payment can establish the amount and peer. Rent, swaps and raw deltas cannot. */
internal class SolanaRpcTransferParser(
    private val network: UniversalWalletRegistry.SolanaNetwork,
    private val wallet: String,
    private val assetId: String,
    private val program: SolanaTokenProgram?,
    private val decimals: Int,
    private val now: Long
) {
    private data class Transfer(val sender: String, val recipient: String, val units: BigInteger)
    private data class Balance(val owner: String, val units: BigInteger)

    fun transfer(
        body: JsonObject,
        signature: SolanaRpcHistory.Signature,
        feeds: List<String>,
        sources: List<String>
    ): UniversalWalletIndexedTransaction? {
        val message = body["transaction"].obj()["message"].obj()
        val keys = message["accountKeys"].objects().map { it.address("pubkey") }
        require(keys.isNotEmpty() && keys.distinct().size == keys.size && keys.containsAll(sources))
        // Shared-slot ordering can differ between feeds. Only the first matching feed emits this row.
        if (feeds.first { it in keys } !in sources) return null
        val meta = body["meta"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val error = meta["err"] ?: return null
        val success = error.isJsonNull
        if (!success && !error.isJsonObject && error.text() == null) return null
        val fee = meta["fee"].number() ?: return null
        val timestamp = body["blockTime"].number()?.toString()?.toLongOrNull()
            ?.takeIf { it in 1..Long.MAX_VALUE / 1000 } ?: return null
        val actions = message["instructions"].objects().dropWhile {
            it["programId"].text() == SolanaPaymentMessageBuilder.COMPUTE_BUDGET_PROGRAM
        }
        if (actions.isEmpty() || actions.size > MAX_TOKEN_DEBITS + 1) return null
        val instruction = actions.last()
        val parsed = instruction["parsed"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val info = parsed["info"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val source = info["source"].text()?.takeIf { it in keys } ?: return null
        val destination = info["destination"].text()?.takeIf { it in keys && it != source } ?: return null
        val payment = if (program == null) {
            if (actions.size != 1 || instruction["programId"].text() != SolanaTransferTransactionBuilder.SYSTEM_PROGRAM_ADDRESS ||
                parsed["type"].text() != "transfer") return null
            Transfer(source, destination, info["lamports"].number() ?: return null)
        } else {
            if (instruction["programId"].text() != program.programAddress) return null
            if (wallet !in sources && sources.none { it == source || it == destination }) return null
            try {
                val creates = actions.first()["programId"].text() == SolanaTransferTransactionBuilder.ASSOCIATED_TOKEN_PROGRAM_ADDRESS
                if (actions.size > 2 || (actions.size == 2 && !creates)) {
                    if (!success) return null
                    splitTransfer(actions, keys, message, meta, destination, creates) ?: return null
                } else {
                    tokenTransfer(actions, keys, meta, source, destination, success) ?: return null
                }
            } catch (_: IllegalArgumentException) {
                // A malformed or unrelated token balance cannot establish either ownership or amount.
                return null
            }
        }
        if (payment.units.signum() <= 0 || payment.sender == payment.recipient) return null
        val outgoing = payment.sender == wallet
        if (!outgoing && payment.recipient != wallet) return null
        val status = if (success) UniversalWalletIndexedTransactionStatus.Confirmed else UniversalWalletIndexedTransactionStatus.Failed
        return UniversalWalletIndexedTransaction(
            accountId = network.id, ecosystem = UniversalWalletEcosystem.Solana.id, chainId = network.chainId,
            transactionId = signature.id, status = status, operationType = UniversalWalletIndexedOperationType.Transfer,
            direction = if (outgoing) UniversalWalletIndexedTransactionDirection.Outgoing else UniversalWalletIndexedTransactionDirection.Incoming,
            timestampMillis = timestamp * 1000, amount = payment.units.toString(), assetId = assetId,
            feeAmount = fee.toString().takeIf { keys.first() == wallet }, feeAssetId = network.nativeAsset.id,
            counterpartyAddress = if (outgoing) payment.recipient else payment.sender,
            blockNumber = signature.slot.toString(), cursor = signature.id, syncedAtMillis = now
        ).takeIf { it.validationErrors().isEmpty() }
    }

    /** The planner may fund one payment from several accounts owned by the signer. */
    private fun splitTransfer(
        actions: List<JsonObject>,
        keys: List<String>,
        message: JsonObject,
        meta: JsonObject,
        destination: String,
        creates: Boolean
    ): Transfer? {
        val tokenProgram = program ?: return null
        val legs = if (creates) actions.drop(1) else actions
        if (legs.size !in 2..MAX_TOKEN_DEBITS || assetId !in keys || tokenProgram.programAddress !in keys) return null
        val signer = keys.first()
        val accounts = message["accountKeys"].objects()
        if (accounts.indices.any { index ->
                val flag = accounts[index]["signer"]
                flag == null || !flag.isJsonPrimitive || !flag.asJsonPrimitive.isBoolean || flag.asBoolean != (index == 0)
            }) return null
        val before = meta["preTokenBalances"].objects()
        val after = meta["postTokenBalances"].objects()
        val target = keys.indexOf(destination)
        val recipient = balance(after, target) ?: return null
        val previous = balance(before, target)
        if ((previous == null && !creates) || (previous != null && previous.owner != recipient.owner)) return null
        if (creates) {
            if (!createsDestination(actions.first(), destination, recipient.owner)) return null
            val creation = actions.first()["parsed"].obj()["info"].obj()
            if (creation["source"].text() != signer || creation["tokenProgram"].text() != tokenProgram.programAddress ||
                creation["systemProgram"].text() != SolanaTransferTransactionBuilder.SYSTEM_PROGRAM_ADDRESS) return null
        }
        // Each row must be accounted for. No other asset, account or hidden transfer can explain the credit.
        if (after.size != legs.size + 1 || before.size != legs.size + (if (previous == null) 0 else 1)) return null
        if (!matchesPaymentCosts(meta, keys.size, target, previous == null)) return null
        val creationIndex = if (creates) message["instructions"].asJsonArray.size() - actions.size else null
        if (!matchesInnerActions(meta, creationIndex, destination, signer, recipient.owner)) return null

        var debit = BigInteger.ZERO
        val sources = mutableSetOf<String>()
        for (leg in legs) {
            if (leg["programId"].text() != tokenProgram.programAddress) return null
            val parsed = leg["parsed"].obj()
            val info = parsed["info"].obj()
            if (parsed["type"].text() != "transferChecked" || info["mint"].text() != assetId ||
                info["destination"].text() != destination || info["authority"].text() != signer) return null
            val source = info.address("source")
            if (source == destination || !sources.add(source)) return null
            val index = keys.indexOf(source)
            if (index <= 0) return null
            val start = balance(before, index) ?: return null
            val end = balance(after, index) ?: return null
            val amount = tokenAmount(info["tokenAmount"]) ?: return null
            if (amount.signum() <= 0 || start.owner != signer || end.owner != signer || start.units - end.units != amount) return null
            debit += amount
        }
        val credit = recipient.units - (previous?.units ?: BigInteger.ZERO)
        if (debit.bitLength() > 64 || credit.signum() <= 0 || credit > debit) return null
        if (tokenProgram == SolanaTokenProgram.SplToken && credit != debit) return null
        return Transfer(signer, recipient.owner, if (recipient.owner == wallet) credit else debit)
    }

    private fun matchesPaymentCosts(meta: JsonObject, size: Int, target: Int, creating: Boolean): Boolean {
        val pre = meta["preBalances"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        val post = meta["postBalances"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return false
        if (target <= 0 || pre.size() != size || post.size() != size) return false
        val changes = (0 until size).map { (post[it].number() ?: return false) - (pre[it].number() ?: return false) }
        val rent = if (creating) changes[target] else BigInteger.ZERO
        if (rent.signum() < 0 || -changes.first() != rent + (meta["fee"].number() ?: return false)) return false
        return (1 until size).all { changes[it] == if (it == target) rent else BigInteger.ZERO }
    }

    private fun matchesInnerActions(
        meta: JsonObject,
        creationIndex: Int?,
        destination: String,
        signer: String,
        recipient: String
    ): Boolean {
        val groups = meta["innerInstructions"].objects()
        if (groups.isEmpty()) return true
        val group = groups.singleOrNull() ?: return false
        if (creationIndex == null || group["index"].number() != creationIndex.toBigInteger()) return false
        val tokenProgram = requireNotNull(program).programAddress
        return group["instructions"].objects().all { action ->
            val parsed = action["parsed"].obj()
            val fields = parsed["info"].obj()
            val id = action["programId"].text()
            when (parsed["type"].text()) {
                "getAccountDataSize" -> id == tokenProgram && fields["mint"].text() == assetId
                "initializeImmutableOwner" -> id == tokenProgram && fields["account"].text() == destination
                "initializeAccount3" -> id == tokenProgram && fields["account"].text() == destination &&
                    fields["mint"].text() == assetId && fields["owner"].text() == recipient
                "createAccount" -> id == SolanaTransferTransactionBuilder.SYSTEM_PROGRAM_ADDRESS &&
                    fields["source"].text() == signer && fields["newAccount"].text() == destination && fields["owner"].text() == tokenProgram
                else -> false
            }
        }
    }

    private fun tokenTransfer(
        actions: List<JsonObject>,
        keys: List<String>,
        meta: JsonObject,
        source: String,
        destination: String,
        success: Boolean
    ): Transfer? {
        val parsed = actions.last()["parsed"].obj()
        val info = parsed["info"].obj()
        val amount = when (parsed["type"].text()) {
            "transferChecked" -> {
                if (info["mint"].text() != assetId) return null
                tokenAmount(info["tokenAmount"])
            }
            "transfer" -> info["amount"].text()?.unsigned()
            else -> null
        } ?: return null
        val before = meta["preTokenBalances"].objects()
        val after = meta["postTokenBalances"].objects()
        val sourceIndex = keys.indexOf(source)
        val targetIndex = keys.indexOf(destination)
        val sender = balance(before, sourceIndex) ?: return null
        val remaining = balance(after, sourceIndex) ?: return null
        val recipient = balance(after, targetIndex) ?: return null
        val previous = balance(before, targetIndex)
        if (actions.size == 2 && !createsDestination(actions.first(), destination, recipient.owner)) return null
        if (previous == null && (actions.size != 2 || !success)) return null
        if (sender.owner != remaining.owner || (previous != null && previous.owner != recipient.owner)) return null
        val debit = sender.units - remaining.units
        val credit = recipient.units - (previous?.units ?: BigInteger.ZERO)
        if (success) {
            // Token-2022 transfer fees can reduce the recipient's spendable balance.
            if (debit != amount || credit.signum() <= 0 || credit > amount) return null
            if (program == SolanaTokenProgram.SplToken && credit != amount) return null
        } else if (debit.signum() != 0 || credit.signum() != 0) {
            return null
        }
        return Transfer(sender.owner, recipient.owner, if (success && recipient.owner == wallet) credit else amount)
    }

    private fun createsDestination(action: JsonObject, destination: String, owner: String): Boolean {
        if (action["programId"].text() != SolanaTransferTransactionBuilder.ASSOCIATED_TOKEN_PROGRAM_ADDRESS) return false
        val parsed = action["parsed"].obj()
        val fields = parsed["info"].obj()
        return parsed["type"].text() in setOf("create", "createIdempotent") &&
            fields["mint"].text() == assetId && fields["account"].text() == destination && fields["wallet"].text() == owner &&
            destination == SolanaTransferTransactionBuilder.deriveAssociatedTokenAccountAddress(owner, assetId, requireNotNull(program))
    }

    private fun balance(rows: List<JsonObject>, index: Int): Balance? {
        val matching = rows.filter { requireNotNull(it["accountIndex"].number()) == BigInteger.valueOf(index.toLong()) }
        require(matching.size <= 1)
        val row = matching.firstOrNull() ?: return null
        require(row["mint"].text() == assetId && row["programId"].text() == program?.programAddress)
        return Balance(row.address("owner"), requireNotNull(tokenAmount(row["uiTokenAmount"])))
    }

    private fun tokenAmount(value: JsonElement?): BigInteger? {
        val amount = value.obj()
        if (amount["decimals"].number() != BigInteger.valueOf(decimals.toLong())) return null
        return amount["amount"].text()?.unsigned()
    }

    private fun JsonElement?.objects() = requireNotNull(this?.takeIf { it.isJsonArray }).asJsonArray.map { it.obj() }
    private fun JsonElement?.obj() = requireNotNull(this?.takeIf { it.isJsonObject }).asJsonObject
    private fun JsonElement?.text() = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    private fun JsonObject.address(key: String) = requireNotNull(this[key].text()).also { SolanaPublicKeyCodec.decode(it) }
    private fun JsonElement?.number() = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.unsigned()
    private fun String.unsigned() = takeIf { UNSIGNED.matches(it) }?.toBigInteger()?.takeIf { it.bitLength() <= 64 }

    private companion object {
        const val MAX_TOKEN_DEBITS = 16
        val UNSIGNED = Regex("0|[1-9][0-9]{0,19}")
    }
}
