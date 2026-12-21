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

/**
 * Keeps the last external message of each TON wallet and network, wallet send and TON Connect alike, on disk from
 * before it is handed to a node until its outcome is known ([decideTonSend]). While it may still be processed only
 * that exact message goes out again; it holds the public signed message, never a key.
 */
@Singleton
class TonSendJournal @Inject constructor(private val preferences: Preferences) {
    private val failedWrites = mutableSetOf<String>()

    /** Which sender signed a message of this process, so a TON Connect broadcast can find its record. */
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
        check(fields.size == FIELDS && fields[0] == VERSION && HASH.matches(fields[1]) && HASH.matches(fields[2]))
        check(fields[5] == "true" || fields[5] == "false")
        check(BOC.matches(fields[6]) && fields[6].length <= MAX_BOC)
        return TonPendingSend(
            intent = fields[1],
            hash = fields[2],
            seqno = fields[3].toInt().also { check(it >= 0) },
            validUntil = fields[4].toLong().also { check(it > 0) },
            accepted = fields[5].toBooleanStrict(),
            boc = fields[6]
        )
    }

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
        ShownSubmissions.whenSentShown(hash) { markAccepted(chainId, sender, boc) }
    }

    @Synchronized
    private fun markAccepted(chainId: String, sender: String, boc: String) {
        val record = read(chainId, sender)?.takeIf { it.boc == boc && !it.accepted } ?: return
        save(chainId, sender, record, record.copy(accepted = true))
    }

    /**
     * Reads the wallet's record and decides whether [intent] may be sent at [now] (seconds): see [decideTonSend].
     * [seqno] is read only when a record exists. A record the decision resolves is dropped here, or once a screen
     * showed that its message was processed.
     */
    suspend fun admit(
        chainId: String,
        sender: String,
        intent: String,
        now: suspend () -> Long,
        seqno: suspend () -> Int
    ): Pair<SendGateDecision, TonPendingSend?> {
        ShownSubmissions.settleShown()
        val record = read(chainId, sender) ?: return SendGateDecision.SEND to null
        val time = now()
        val lookup = try {
            TonSeqnoLookup.Read(seqno())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TonSeqnoLookup.Failed
        }
        val decision = decideTonSend(record, intent, time, lookup)
        if (decision.action == SendGateDecision.Action.ALREADY_SENT) {
            ShownSubmissions.whenOutcomeShown(record.hash) { save(chainId, sender, record, null) }
        } else if (decision.clear) {
            save(chainId, sender, record, null)
        }
        return decision to record
    }

    private fun encode(record: TonPendingSend): String {
        require(record.hash == record.hash.lowercase()) { "A TON message hash is kept in lower case" }
        require(HASH.matches(record.intent) && HASH.matches(record.hash) && record.seqno >= 0 && record.validUntil > 0)
        require(BOC.matches(record.boc) && record.boc.length <= MAX_BOC)
        return listOf(
            VERSION, record.intent, record.hash, record.seqno.toString(), record.validUntil.toString(),
            record.accepted.toString(), record.boc
        ).joinToString("\n")
    }

    companion object {
        private const val PREFIX = "wallet.ton.pending.v1."
        private const val VERSION = "1"
        private const val FIELDS = 7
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
