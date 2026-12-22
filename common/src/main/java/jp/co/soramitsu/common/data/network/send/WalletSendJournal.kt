package jp.co.soramitsu.common.data.network.send

import jp.co.soramitsu.common.data.network.bitcoin.BitcoinCoin
import jp.co.soramitsu.common.data.network.bitcoin.BitcoinIndexerRoutes
import jp.co.soramitsu.common.data.network.bitcoin.signedInputs
import jp.co.soramitsu.common.data.network.solana.SolanaPublicKeyCodec
import jp.co.soramitsu.common.data.network.solana.SolanaRpcRoutes
import jp.co.soramitsu.common.data.storage.Preferences
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Exact signed-transaction retention and compare/read-back protection across process restarts. */
class WalletSendJournal(private val preferences: Preferences) {
    @Volatile private var durabilityFailed = false

    /** Serializes quote validation, signing, durable retention and submission for one wallet/network. */
    suspend fun <T> withWalletLock(scope: String, action: suspend () -> T): T =
        locks.getOrPut(scopeHash(scope)) { Mutex() }.withLock { action() }

    /**
     * [withWalletLock], and one sender of [account] at a time in every wallet that has it. The wallet's lock is always
     * taken first, so two wallets of one account wait for each other and never for ever.
     */
    suspend fun <T> withAccountLock(scope: String, account: WalletSendAccount, action: suspend () -> T): T =
        withWalletLock(scope) { withWalletLock(account.lockScope, action) }

    /**
     * The last payments that other wallets than the one of [scope] sent from the same [account]. They are read where
     * they are, never moved or merged. A record names its account in what the user reviewed, which every released
     * version stored; one that names [account] but cannot be read fails, and one that names none belongs only to its
     * own wallet, which still refuses to pay over it.
     */
    fun elsewhere(scope: String, account: WalletSendAccount): List<PendingWalletSend> = synchronized(storageLock) {
        if (durabilityFailed) fail(WalletSendJournalException.Code.STORAGE_UNAVAILABLE)
        val own = PREFIX + scopeHash(scope)
        val payments = mutableListOf<PendingWalletSend>()
        preferences.forEachKeyWithPrefixes(setOf(PREFIX), PREFIX.length + SCOPE_HASH_LENGTH) { key ->
            if (key != own && accountOf(preferences.getString(key).orEmpty()) == account) {
                payments += requireNotNull(readHash(key.removePrefix(PREFIX)))
            }
        }
        payments
    }

    /** Reads the last payment; unknown or malformed durable state must never mean no payment. */
    fun read(scope: String): PendingWalletSend? = readHash(scopeHash(scope))

    private fun readHash(hash: String): PendingWalletSend? {
        if (durabilityFailed) fail(WalletSendJournalException.Code.STORAGE_UNAVAILABLE)
        val value = try { preferences.getString(PREFIX + hash) } catch (_: Exception) {
            fail(WalletSendJournalException.Code.CORRUPT_RECORD)
        } ?: return null
        return try { decode(value).also { require(it.scopeHash == hash) } } catch (_: Exception) {
            fail(WalletSendJournalException.Code.CORRUPT_RECORD)
        }
    }

    /** Retains bytes before network I/O. A retry can only use the same already-retained payment. */
    fun retain(scope: String, payment: PendingWalletSend): PendingWalletSend = synchronized(storageLock) {
        require(payment.scopeHash == scopeHash(scope) && payment.state == PendingWalletSend.State.Pending)
        require(payment.kind != PendingWalletSend.Kind.Solana || payment.solanaNetwork != null)
        val encoded = encode(payment)
        val prior = read(scope)
        if (prior?.kind == PendingWalletSend.Kind.Solana && prior.solanaNetwork == null) {
            throw WalletSendJournalException(WalletSendJournalException.Code.PENDING_PAYMENT, prior.transactionId)
        }
        if (prior != null && (prior.quoteId == payment.quoteId || prior.state == PendingWalletSend.State.Pending)) {
            if (prior.copy(state = payment.state) != payment) {
                throw WalletSendJournalException(WalletSendJournalException.Code.PENDING_PAYMENT, prior.transactionId)
            }
            return prior
        }
        persist(prior, payment.scopeHash, encoded)
        return payment
    }

    /** Records only a definitive chain result while preserving the exact signed bytes, in the record of [expected]. */
    fun settle(expected: PendingWalletSend, state: PendingWalletSend.State): PendingWalletSend = synchronized(storageLock) {
        require(state != PendingWalletSend.State.Pending)
        require(expected.kind != PendingWalletSend.Kind.Solana || expected.solanaNetwork != null)
        val current = readHash(expected.scopeHash)
        if (current != expected || (current.state != PendingWalletSend.State.Pending && current.state != state)) {
            fail(WalletSendJournalException.Code.CHANGED_RECORD)
        }
        val updated = current.copy(state = state)
        persist(current, current.scopeHash, encode(updated))
        return updated
    }

    /**
     * Removes a pending payment proven never to land: no node received it, a node refused it before relaying it,
     * or its blockhash expired with no trace on a node final past that point. Nothing else may remove one, except [drop].
     */
    fun discard(expected: PendingWalletSend) = synchronized(storageLock) {
        require(expected.state == PendingWalletSend.State.Pending)
        if (readHash(expected.scopeHash) != expected) fail(WalletSendJournalException.Code.CHANGED_RECORD)
        val key = PREFIX + expected.scopeHash
        val durable = try {
            preferences.replaceStringsDurably(emptyMap(), setOf(key)) && preferences.getString(key) == null
        } catch (_: Exception) { false }
        if (!durable) {
            durabilityFailed = true
            fail(WalletSendJournalException.Code.STORAGE_UNAVAILABLE)
        }
    }

    /**
     * A screen showed the user that [payment] was sent or went through. It stays the last payment of its wallet. A
     * mark that cannot be stored never fails anything: the account's next payment reports this one once more.
     */
    fun markTold(payment: PendingWalletSend): Unit = synchronized(storageLock) {
        try {
            preferences.replaceStringsDurably(mapOf(TOLD_PREFIX + payment.scopeHash to payment.transactionId), emptySet())
        } catch (_: Exception) { /* Not told. */ }
    }

    /**
     * Whether a screen showed the user that [payment] was sent or went through. The mark names one payment, so what an
     * earlier one left behind says nothing. A record without a mark, as earlier versions left it, was not told.
     */
    fun isTold(payment: PendingWalletSend): Boolean = synchronized(storageLock) {
        try {
            preferences.getString(TOLD_PREFIX + payment.scopeHash) == payment.transactionId
        } catch (_: Exception) { false }
    }

    /**
     * The signed bytes of [payment] are about to be offered to the network again at [nowMillis]. False when that could
     * not be stored; they must not be offered then, because a later look would take the payment for older than it is.
     */
    fun markOffered(payment: PendingWalletSend, nowMillis: Long): Boolean = synchronized(storageLock) {
        val key = OFFERED_PREFIX + payment.scopeHash
        val value = "${payment.transactionId}\n$nowMillis"
        try {
            preferences.replaceStringsDurably(mapOf(key to value), emptySet()) && preferences.getString(key) == value
        } catch (_: Exception) { false }
    }

    /** When the signed bytes of [payment] were last offered to the network; when it was signed, if nothing else is stored. */
    fun lastOffered(payment: PendingWalletSend): Long = synchronized(storageLock) {
        val stored = try { preferences.getString(OFFERED_PREFIX + payment.scopeHash) } catch (_: Exception) { null }
        stored?.split('\n')?.takeIf { it.size == 2 && it[0] == payment.transactionId }?.get(1)?.toLongOrNull() ?: payment.createdAtMillis
    }

    /**
     * Moves the pending Bitcoin [payment], which no service has any more, to the dropped payments of its account in one
     * step, so that at no time it holds nothing and is on no list. [account] is the one that found it, for a record that
     * names none. Refused when the payment was settled, or offered again after [offeredAtMillis].
     */
    fun drop(payment: PendingWalletSend, account: WalletSendAccount, offeredAtMillis: Long): Unit = synchronized(storageLock) {
        require(payment.kind == PendingWalletSend.Kind.Bitcoin && payment.state == PendingWalletSend.State.Pending)
        if (readHash(payment.scopeHash) != payment || lastOffered(payment) != offeredAtMillis) {
            fail(WalletSendJournalException.Code.CHANGED_RECORD)
        }
        val owner = payment.reviewed?.let { WalletSendAccount(it.chainId, it.sender) } ?: account
        val entry = DroppedBitcoinSend(payment.transactionId, signedInputs(payment.signedPayload).toSet())
        writeDropped(owner, dropped(owner).filterNot { it.transactionId == entry.transactionId } + entry,
            setOf(PREFIX + payment.scopeHash, OFFERED_PREFIX + payment.scopeHash))
    }

    /** The dropped Bitcoin payments of [account], in every wallet that has it. A list that cannot be read never means none. */
    fun dropped(account: WalletSendAccount): List<DroppedBitcoinSend> = synchronized(storageLock) {
        if (durabilityFailed) fail(WalletSendJournalException.Code.STORAGE_UNAVAILABLE)
        try {
            val lines = preferences.getString(DROPPED_PREFIX + scopeHash(account.lockScope))?.split('\n') ?: return@synchronized emptyList()
            require(lines.first() == "1" && lines.size > 1)
            lines.drop(1).map { line ->
                val (txid, coins) = line.split(' ').let { it.first() to it.drop(1) }
                require(HEX_HASH.matches(txid) && coins.isNotEmpty())
                DroppedBitcoinSend(txid, coins.map { coin ->
                    val parts = coin.split(':')
                    require(parts.size == 2 && HEX_HASH.matches(parts[0]))
                    BitcoinCoin(parts[0], parts[1].toLong()).also { require(it.vout in 0..MAX_OUTPUT) }
                }.toSet())
            }
        } catch (_: Exception) { fail(WalletSendJournalException.Code.CORRUPT_RECORD) }
    }

    /** A block has the dropped payment [transactionId] of [account], or another transaction that spent one of its coins. */
    fun forgetDropped(account: WalletSendAccount, transactionId: String): Unit = synchronized(storageLock) {
        writeDropped(account, dropped(account).filterNot { it.transactionId == transactionId }, emptySet())
    }

    private fun writeDropped(account: WalletSendAccount, payments: List<DroppedBitcoinSend>, removedKeys: Set<String>) {
        require(payments.all { it.coins.isNotEmpty() })
        val key = DROPPED_PREFIX + scopeHash(account.lockScope)
        val value = payments.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "1\n") { payment ->
            (listOf(payment.transactionId) + payment.coins.map { "${it.txid}:${it.vout}" }).joinToString(" ")
        }
        val durable = try {
            preferences.replaceStringsDurably(if (value == null) emptyMap() else mapOf(key to value),
                if (value == null) removedKeys + key else removedKeys) &&
                preferences.getString(key) == value && removedKeys.all { preferences.getString(it) == null }
        } catch (_: Exception) { false }
        if (!durable) {
            durabilityFailed = true
            fail(WalletSendJournalException.Code.STORAGE_UNAVAILABLE)
        }
    }

    private fun persist(expected: PendingWalletSend?, hash: String, encoded: String) {
        if (readHash(hash) != expected) fail(WalletSendJournalException.Code.CHANGED_RECORD)
        val key = PREFIX + hash
        val durable = try {
            preferences.replaceStringsDurably(mapOf(key to encoded), emptySet()) && preferences.getString(key) == encoded
        } catch (_: Exception) { false }
        if (!durable) {
            durabilityFailed = true
            fail(WalletSendJournalException.Code.STORAGE_UNAVAILABLE)
        }
    }

    private fun encode(payment: PendingWalletSend): String {
        validate(payment)
        val fields = mutableListOf(if (payment.solanaNetwork != null) "3" else if (payment.reviewed == null) "1" else "2", payment.scopeHash, payment.quoteId,
            payment.fingerprint, payment.kind.name, payment.transactionId, payment.feeUnits, payment.accountRentUnits,
            payment.lastValidBlockHeight?.toString().orEmpty(), payment.createdAtMillis.toString(), payment.state.name, payment.signedPayload)
        payment.solanaNetwork?.let { fields += listOf(it.registryGenesisHash, it.executionGenesisHash) }
        payment.reviewed?.let { review ->
            fields += listOf(review.chainId, review.networkName, review.assetId, review.currencyId.orEmpty(), review.symbol,
                review.precision.toString(), review.sender, review.recipient, review.amountUnits).map {
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray())
            }
        }
        return fields.joinToString("\n")
    }

    /** The account a record names, readable even when the rest of it is not; null for one that names none. */
    private fun accountOf(value: String): WalletSendAccount? {
        val fields = value.split('\n', limit = MAX_FIELDS)
        val review = fields.size - REVIEW_FIELDS
        if (review !in listOf(12, 14)) return null
        fun text(index: Int) = String(java.util.Base64.getUrlDecoder().decode(fields[review + index]), Charsets.UTF_8)
        return try { WalletSendAccount(text(0), text(6)) } catch (_: IllegalArgumentException) { null }
    }

    private fun decode(value: String): PendingWalletSend {
        require(value.length <= MAX_RECORD_LENGTH)
        val fields = value.split('\n', limit = MAX_FIELDS)
        require(fields.size == 12 && fields[0] == "1" || fields.size == 21 && fields[0] == "2" ||
            fields[0] == "3" && fields.size in listOf(14, 23))
        val network = if (fields[0] == "3") SolanaSendNetworkIdentity(fields[12], fields[13]) else null
        val reviewed = if (fields[0] == "2" || fields.size == 23) {
            val detail = fields.drop(if (network == null) 12 else 14).map { String(java.util.Base64.getUrlDecoder().decode(it), Charsets.UTF_8) }
            ReviewedWalletSend(detail[0], detail[1], detail[2], detail[3].takeIf { it.isNotEmpty() }, detail[4], detail[5].toInt(),
                detail[6], detail[7], detail[8])
        } else null
        return PendingWalletSend(fields[1], fields[2], fields[3], PendingWalletSend.Kind.valueOf(fields[4]), fields[5], fields[11],
            fields[6], fields[7], fields[8].takeIf { it.isNotEmpty() }?.toLong(), fields[9].toLong(),
            PendingWalletSend.State.valueOf(fields[10]), reviewed, network).also(::validate)
    }

    private fun validate(payment: PendingWalletSend) {
        require(HEX_HASH.matches(payment.scopeHash) && HEX_HASH.matches(payment.fingerprint))
        require(UUID.fromString(payment.quoteId).toString() == payment.quoteId)
        require(UNITS.matches(payment.feeUnits) && UNITS.matches(payment.accountRentUnits) && payment.createdAtMillis > 0)
        require(payment.signedPayload.length <= 1_000_000)
        payment.reviewed?.let { detail ->
            require(detail.precision in 0..30 && UNITS.matches(detail.amountUnits) && detail.amountUnits != "0")
            require(listOf(detail.chainId, detail.networkName, detail.assetId, detail.symbol, detail.sender, detail.recipient)
                .all { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) })
            require(detail.currencyId == null || detail.currencyId.length <= 256 && detail.currencyId.none(Char::isISOControl))
        }
        when (payment.kind) {
            PendingWalletSend.Kind.Bitcoin -> {
                require(payment.solanaNetwork == null)
                require(HEX_HASH.matches(payment.transactionId) && payment.lastValidBlockHeight == null && payment.accountRentUnits == "0")
                require(BitcoinIndexerRoutes.normalizeBroadcastTransactionBody(payment.signedPayload) == payment.signedPayload)
            }
            PendingWalletSend.Kind.Solana -> {
                SolanaPublicKeyCodec.decodeFixedSize(payment.transactionId, 64)
                require(payment.lastValidBlockHeight != null && payment.lastValidBlockHeight >= 0)
                require(SolanaRpcRoutes.normalizeTransactionBase64(payment.signedPayload) == payment.signedPayload)
            }
        }
    }

    companion object {
        private const val PREFIX = "wallet.send.pending.v1."
        private const val TOLD_PREFIX = "wallet.send.told.v1."
        private const val OFFERED_PREFIX = "wallet.send.offered.v1."
        private const val DROPPED_PREFIX = "wallet.send.dropped.v1."
        private const val MAX_OUTPUT = 0xFFFF_FFFFL
        private const val MAX_RECORD_LENGTH = 1_005_000
        private const val MAX_FIELDS = 24
        private const val REVIEW_FIELDS = 9
        private const val SCOPE_HASH_LENGTH = 64
        private val locks = ConcurrentHashMap<String, Mutex>()
        private val storageLock = Any()
        private val HEX_HASH = Regex("^[0-9a-f]{64}$")
        private val UNITS = Regex("^(0|[1-9][0-9]{0,19})$")

        /** Hashes a canonical wallet/network scope; preference keys do not expose account addresses. */
        fun scopeHash(scope: String): String {
            require(scope.isNotEmpty() && scope.length <= 2048)
            return MessageDigest.getInstance("SHA-256").digest(scope.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        }

        private fun fail(code: WalletSendJournalException.Code): Nothing = throw WalletSendJournalException(code)
    }
}
