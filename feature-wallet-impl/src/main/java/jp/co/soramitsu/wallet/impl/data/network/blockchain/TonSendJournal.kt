package jp.co.soramitsu.wallet.impl.data.network.blockchain

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import jp.co.soramitsu.common.data.network.send.WalletSendJournal.Companion.scopeHash
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.common.submission.SendGateDecision
import jp.co.soramitsu.common.submission.ShownSubmissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What [TonSendJournal.admit] decided about a wallet's [record], and the [seqno] it read for that, if it read one. */
data class TonAdmission(val decision: SendGateDecision, val record: TonPendingSend?, val seqno: Int?)

/**
 * Keeps the last external message of each TON wallet and network, wallet send and TON Connect alike, on disk from
 * before it is handed to a node until its outcome is known ([decideTonSend]). While it may still be processed only
 * that exact message goes out again; it holds the public signed message, never a key.
 */
@Singleton
class TonSendJournal(private val preferences: Preferences, private val phoneSeconds: () -> Long) {
    @Inject constructor(preferences: Preferences) : this(preferences, { System.currentTimeMillis() / MILLIS_PER_SECOND })

    private val failedWrites = mutableSetOf<String>()

    /** Whose record a message is, for the messages kept or admitted in this process: a TON Connect broadcast asks by it. */
    private val owners = ConcurrentHashMap<String, Pair<String, String>>()

    private fun key(chainId: String, sender: String) = PREFIX + scopeHash(chainId + "\n" + sender.lowercase())

    /** Serializes every send of one wallet: a decision and the record it leads to are never interleaved. */
    suspend fun <T> withSender(chainId: String, sender: String, block: suspend () -> T): T =
        locks.getOrPut(key(chainId, sender)) { Mutex() }.withLock { block() }

    @Synchronized
    fun read(chainId: String, sender: String): TonPendingSend? {
        val key = key(chainId, sender)
        check(key !in failedWrites) { "TON send storage is unavailable" }
        val encoded = preferences.getString(key) ?: return null
        val fields = encoded.split('\n')
        val released = fields[0] == RELEASED_VERSION
        check(if (released) fields.size == RELEASED_FIELDS else fields[0] == VERSION && fields.size == FIELDS)
        check(HASH.matches(fields[1]) && HASH.matches(fields[2]) && fields[5] in BOOLEANS)
        val boc = fields[6]
        check(BOC.matches(boc) && boc.length <= MAX_BOC)
        return TonPendingSend(
            intent = fields[1],
            hash = fields[2],
            seqno = fields[3].toInt().also { check(it >= 0) },
            validUntil = fields[4].toLong().also { check(it > 0) },
            // Released versions wrote here that a node took the message, which says nothing of what the user saw.
            seen = !released && fields[5].toBooleanStrict(),
            boc = boc,
            recordedAt = fields.getOrNull(RELEASED_FIELDS)?.takeIf { it != NO_TIME }?.toLong()?.also { check(it > 0) }
        )
    }

    /** Keeps [message], signed for [intent], with the phone's time, before it reaches any node or website. */
    fun keep(chainId: String, sender: String, intent: String, message: TonPendingSend) =
        save(chainId, sender, null, message.copy(intent = intent, recordedAt = phoneSeconds(), seen = false))

    /** Saves [record] in place of [expected], before its message reaches any node. */
    @Synchronized
    fun save(chainId: String, sender: String, expected: TonPendingSend?, record: TonPendingSend?) {
        val key = key(chainId, sender)
        check(read(chainId, sender) == expected) { "TON send record changed" }
        val encoded = record?.let(::encode)
        val durable = try {
            preferences.replaceStringsDurably(
                listOfNotNull(encoded?.let { key to it }).toMap(),
                setOfNotNull(key.takeIf { encoded == null })
            ) && preferences.getString(key) == encoded
        } catch (_: Exception) {
            false
        }
        if (!durable) {
            // A record that may or may not be on disk blocks the wallet instead of being guessed.
            failedWrites += key
            error("TON send storage is unavailable")
        }
        expected?.let { owners.remove(it.boc) }
        record?.let { owners[it.boc] = chainId to sender }
    }

    /** The hash of [boc] while it is the recorded message of its sender, or null. */
    @Synchronized
    fun recordedHash(boc: String): String? {
        val (chainId, sender) = owners[boc] ?: return null
        return runCatching { read(chainId, sender) }.getOrNull()?.takeIf { it.boc == boc }?.hash
    }

    /**
     * A node took [boc]: once a screen showed the user that it was sent, its record says so and needs no report. It
     * stays until the seqno shows the message processed or expired. Without that mark the wallet's next send reports it.
     */
    fun accepted(boc: String) {
        val (chainId, sender) = owners[boc] ?: return
        val hash = recordedHash(boc) ?: return
        ShownSubmissions.whenSentShown(hash) { markSeen(chainId, sender, boc) }
    }

    @Synchronized
    private fun markSeen(chainId: String, sender: String, boc: String) {
        val record = read(chainId, sender)?.takeIf { it.boc == boc && !it.seen } ?: return
        save(chainId, sender, record, record.copy(seen = true))
    }

    /** Drops the record of [boc], whatever was marked in it since, and no other. */
    @Synchronized
    private fun drop(chainId: String, sender: String, boc: String) {
        val record = read(chainId, sender)?.takeIf { it.boc == boc } ?: return
        save(chainId, sender, record, null)
    }

    /**
     * Reads the wallet's record and decides whether [intent] may be sent at [now] (seconds): see [decideTonSend].
     * [seqno] is read only when a record exists, and a new message must be signed with that very reading
     * ([TonAdmission.seqno]): it can then never be processed besides the one that this reading cleared. A record the
     * decision resolves is dropped here when the user knows that its message was sent, or else once a screen showed what
     * became of it. A caller without a screen therefore never clears one.
     */
    suspend fun admit(
        chainId: String,
        sender: String,
        intent: String,
        now: suspend () -> Long,
        seqno: suspend () -> Int
    ): TonAdmission {
        ShownSubmissions.settleShown()
        val record = read(chainId, sender) ?: return TonAdmission(SendGateDecision.SEND, null, null)
        // After a restart the same message can go out again, and its answer has to find this record.
        owners[record.boc] = chainId to sender
        val time = now()
        val phone = phoneSeconds()
        val lookup = try {
            TonSeqnoLookup.Read(seqno())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TonSeqnoLookup.Failed
        }
        val decision = decideTonSend(record, intent, time, phone, lookup)
        val reported = decision.hash
        if (reported != null) {
            ShownSubmissions.whenOutcomeShown(reported) { drop(chainId, sender, record.boc) }
        } else if (decision.clear) {
            drop(chainId, sender, record.boc)
        }
        return TonAdmission(decision, record, (lookup as? TonSeqnoLookup.Read)?.seqno)
    }

    private fun encode(record: TonPendingSend): String {
        require(record.hash == record.hash.lowercase()) { "A TON message hash is kept in lower case" }
        require(HASH.matches(record.intent) && HASH.matches(record.hash) && record.seqno >= 0 && record.validUntil > 0)
        require(BOC.matches(record.boc) && record.boc.length <= MAX_BOC)
        return listOf(
            VERSION, record.intent, record.hash, record.seqno.toString(), record.validUntil.toString(),
            record.seen.toString(), record.boc, record.recordedAt?.toString() ?: NO_TIME
        ).joinToString("\n")
    }

    companion object {
        private const val PREFIX = "wallet.ton.pending.v1."

        /** The key outlives the format, so that a record of a released version is found where it was written. */
        private const val RELEASED_VERSION = "1"
        private const val RELEASED_FIELDS = 7
        private const val VERSION = "2"
        private const val FIELDS = 8
        private const val NO_TIME = "-"
        private const val MILLIS_PER_SECOND = 1_000L
        private val BOOLEANS = setOf("true", "false")
        private const val MAX_BOC = 64 * 1024
        private val HASH = Regex("[0-9a-f]{64}")
        private val BOC = Regex("[A-Za-z0-9+/]+={0,2}")
        private val locks = ConcurrentHashMap<String, Mutex>()

        /** A digest of what makes two messages the same payment; it holds no address in the clear. */
        fun intentOf(vararg fields: String): String = EvmSendJournal.intentOf(*fields)

        /** [intentOf] over a list, for a message count only known at run time. */
        fun intentOf(fields: List<String>): String = EvmSendJournal.intentOf(*fields.toTypedArray())
    }
}
