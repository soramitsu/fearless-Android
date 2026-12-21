package jp.co.soramitsu.wallet.impl.data.repository

import java.math.BigInteger
import jp.co.soramitsu.core.extrinsic.mortality.ExtrinsicValidity
import jp.co.soramitsu.fearless_utils.extensions.fromHex
import kotlin.math.max

/**
 * The nonce in the bytes of a signed extrinsic of [accountId], or null when they are not exactly what the app signs:
 * their length, the version 4 signed prefix, the signer, a signature, the era of [validity] (none for an immortal one)
 * and the nonce. What follows the nonce differs between networks and is not read. The account and the era must match
 * the record, so a layout this does not know gives null.
 */
internal fun signedExtrinsicNonce(signedExtrinsic: String, accountId: String, validity: ExtrinsicValidity?): BigInteger? =
    try {
        val bytes = SignedBytes(signedExtrinsic.fromHex())
        check(bytes.compact() == bytes.remaining.toBigInteger())
        check(bytes.next() == SIGNED_V4)
        bytes.skipSigner(accountId.fromHex())
        check(bytes.eraMatches(validity))
        bytes.compact().takeIf { it.bitLength() <= Long.SIZE_BITS }
    } catch (_: RuntimeException) {
        null
    }

private class SignedBytes(private val bytes: ByteArray) {
    private var position = 0
    val remaining: Int get() = bytes.size - position

    fun next(): Int {
        check(remaining > 0)
        return bytes[position++].toInt() and 0xFF
    }

    /** A SCALE compact integer. */
    fun compact(): BigInteger {
        val first = next()
        val following = when (first and 3) {
            0 -> 0
            1 -> 1
            2 -> 3
            else -> (first shr 2) + 4
        }
        val little = List(following) { next() }
        val high = little.foldRight(BigInteger.ZERO) { byte, sum -> sum.shiftLeft(8) + byte.toBigInteger() }
        return if (first and 3 == 3) high else high.shiftLeft(6) + (first shr 2).toBigInteger()
    }

    /** The account as a MultiAddress or on its own, and its signature: tagged, or on its own for an Ethereum account. */
    fun skipSigner(account: ByteArray) {
        val ethereum = account.size == ETHEREUM_ACCOUNT
        if (!startsWith(account)) check(next() == if (ethereum) MULTI_ADDRESS_20 else MULTI_ADDRESS_ID)
        check(startsWith(account))
        skip(account.size)
        skip(if (ethereum) ECDSA_SIGNATURE else checkNotNull(SIGNATURES.getOrNull(next())))
    }

    fun eraMatches(validity: ExtrinsicValidity?): Boolean {
        val first = next()
        if (first == 0) return validity == null
        val encoded = next() shl 8 or first
        val period = 2 shl (encoded and 0xF)
        val phase = (encoded shr 4) * max(1, period shr 12)
        return validity != null && period == validity.period && phase.toBigInteger() == validity.birthBlock.mod(period.toBigInteger())
    }

    private fun startsWith(prefix: ByteArray) =
        remaining >= prefix.size && prefix.indices.all { bytes[position + it] == prefix[it] }

    private fun skip(count: Int) {
        check(remaining >= count)
        position += count
    }
}

private const val SIGNED_V4 = 0x84
private const val MULTI_ADDRESS_ID = 0
private const val MULTI_ADDRESS_20 = 4
private const val ETHEREUM_ACCOUNT = 20
private const val ECDSA_SIGNATURE = 65

/** By the tag of a MultiSignature: Ed25519, Sr25519, ECDSA. */
private val SIGNATURES = listOf(64, 64, ECDSA_SIGNATURE)
