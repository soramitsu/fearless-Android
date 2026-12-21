package jp.co.soramitsu.common.submission

import java.math.BigInteger
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.UUID
import jp.co.soramitsu.common.data.storage.Preferences
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.fearless_utils.extensions.toHexString

/**
 * At most one extrinsic per network and account whose outcome the user does not know, on disk from before it is
 * broadcast until it proves unsent or a screen told the user what became of it ([ShownSubmissions]). The record belongs
 * to the account, not to a wallet or a feature: the same account in two wallets, or two different operations, share it.
 */
class AccountHoldJournal(private val preferences: Preferences) {
    private val failedScopes = synchronized(storageLock) {
        failedStores.getOrPut(preferences.durableStorageIdentity) { mutableSetOf() }
    }

    fun read(scope: Scope): Hold? = synchronized(storageLock) {
        check(scope.key !in failedScopes) { UNAVAILABLE }
        val encoded = preferences.getString(scope.key) ?: return@synchronized null
        decode(encoded).also { check(it.scope == scope) { "The account's transaction record is for another account" } }
    }

    fun retain(scope: Scope, transactionHash: String, nonce: BigInteger, validity: ExtrinsicValidity): Hold =
        synchronized(storageLock) {
            val hold = Hold(scope, UUID.randomUUID().toString(), transactionHash, nonce, validity)
            persist(scope, null, hold)
            hold
        }

    /** Drops exactly [expected]: the user was told about it, it never left the wallet, or it can no longer change anything. */
    fun release(expected: Hold) = synchronized(storageLock) { persist(expected.scope, expected, null) }

    /** Drops the record of [scope] only when it is [transactionHash]. */
    fun release(scope: Scope, transactionHash: String) = synchronized(storageLock) {
        val current = read(scope)
        if (current?.transactionHash == transactionHash) release(current)
    }

    private fun persist(scope: Scope, expected: Hold?, replacement: Hold?) {
        check(read(scope) == expected) { "The account's transaction record changed" }
        val encoded = replacement?.let(::encode)
        val durable = try {
            preferences.replaceStringsDurably(
                encoded?.let { mapOf(scope.key to it) }.orEmpty(),
                if (encoded == null) setOf(scope.key) else emptySet()
            ) && preferences.getString(scope.key) == encoded
        } catch (_: Exception) {
            false
        }
        if (!durable) {
            // A record that may or may not be on disk blocks the account instead of being guessed.
            failedScopes += scope.key
            error(UNAVAILABLE)
        }
    }

    private fun encode(hold: Hold): String = listOf(
        VERSION,
        hold.scope.chainId,
        hold.scope.accountId,
        hold.attemptId,
        hold.transactionHash,
        hold.nonce.toString(),
        hold.validity.birthBlock.toString(),
        hold.validity.period.toString()
    ).joinToString("\n")

    private fun decode(encoded: String): Hold {
        require(encoded.length <= MAX_RECORD_LENGTH) { "The account's transaction record is too large" }
        val fields = encoded.split('\n')
        require(fields.size == FIELD_COUNT && fields[0] == VERSION) { "Unknown transaction record" }
        return Hold(
            scope = Scope(fields[1], fields[2]),
            attemptId = fields[3],
            transactionHash = fields[4],
            nonce = fields[5].toBigInteger(),
            validity = ExtrinsicValidity(fields[6].toBigInteger(), fields[7].toInt())
        )
    }

    /** An account on a network: lower-case hex of the genesis hash and of the account id, without prefixes. */
    data class Scope(val chainId: String, val accountId: String) {
        constructor(chainId: String, accountId: ByteArray) :
            this(chainId.removePrefix("0x").lowercase(), accountId.toHexString(withPrefix = false))

        init {
            require(HASH.matches(chainId) && ACCOUNT.matches(accountId)) { "Invalid account scope" }
        }

        val key: String = PREFIX + MessageDigest.getInstance("SHA-256")
            .digest("$chainId\n$accountId".toByteArray(Charsets.UTF_8)).toHexString(withPrefix = false)
    }

    data class Hold(
        val scope: Scope,
        val attemptId: String,
        val transactionHash: String,
        val nonce: BigInteger,
        val validity: ExtrinsicValidity
    ) {
        init {
            require(UUID.fromString(attemptId).toString() == attemptId) { "Invalid transaction attempt" }
            require(transactionHash.startsWith("0x") && HASH.matches(transactionHash.removePrefix("0x"))) { "Invalid transaction hash" }
            require(nonce.signum() >= 0 && nonce.bitLength() <= Long.SIZE_BITS) { "Invalid transaction nonce" }
        }

        val pending: SubstratePendingSend
            get() = SubstratePendingSend(transactionHash, nonce, validity.deathBlock - BigInteger.ONE, acknowledged = false)
    }

    private companion object {
        const val VERSION = "1"
        const val FIELD_COUNT = 8
        const val MAX_RECORD_LENGTH = 1_024
        const val PREFIX = "account.extrinsic.hold.v1."
        const val UNAVAILABLE = "The account's transaction storage is unavailable"
        val HASH = Regex("[0-9a-f]{64}")
        val ACCOUNT = Regex("(?:[0-9a-f]{2}){20,32}")
        val storageLock = Any()
        val failedStores = IdentityHashMap<Any, MutableSet<String>>()
    }
}
