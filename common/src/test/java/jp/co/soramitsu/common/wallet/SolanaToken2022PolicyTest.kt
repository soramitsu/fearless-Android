package jp.co.soramitsu.common.wallet

import java.math.BigInteger
import java.util.Base64
import jp.co.soramitsu.common.data.network.solana.SolanaAccountPreflight
import jp.co.soramitsu.common.data.network.solana.SolanaPaymentQuoteException
import jp.co.soramitsu.common.data.network.solana.SolanaPaymentQuoteException.Code
import jp.co.soramitsu.common.data.network.solana.SolanaPublicKeyCodec
import jp.co.soramitsu.common.data.network.solana.SolanaRpcAccountInfo
import jp.co.soramitsu.common.data.network.solana.SolanaTokenProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which Token-2022 mints and accounts a plain transfer may touch: one case for every extension, allowed or refused. */
class SolanaToken2022PolicyTest {
    @Test
    fun `mint extensions that do not change a plain transfer are allowed`() {
        val allowed = mapOf(
            "metadataPointer" to extension(18, ByteArray(64) { 1 }),
            "tokenMetadata" to extension(19, ByteArray(174) { 1 }),
            "groupPointer" to extension(20, ByteArray(64) { 1 }),
            "tokenGroup" to extension(21, ByteArray(80) { 1 }),
            "groupMemberPointer" to extension(22, ByteArray(64) { 1 }),
            "tokenGroupMember" to extension(23, ByteArray(72) { 1 }),
            "mintCloseAuthority" to extension(3, ByteArray(32) { 1 }),
            "permanentDelegate" to extension(12, ByteArray(32) { 1 }),
            "confidentialTransferMint" to extension(4, ByteArray(65) { 1 }),
            "defaultAccountState initialized" to extension(6, byteArrayOf(1))
        )
        for ((name, extensions) in allowed) {
            val terms = requireMint(extensions)
            assertEquals(name, 170, terms.associatedAccountSize)
            assertFalse(name, terms.newAccountsFrozen)
        }
    }

    @Test
    fun `mint extensions that carry their own account data make the new account larger`() {
        assertEquals(182, requireMint(fee()).associatedAccountSize)
        assertEquals(182, requireMint(fee() + extension(16, ByteArray(129))).associatedAccountSize)
        assertEquals(175, requireMint(hook()).associatedAccountSize)
        assertEquals(174, requireMint(pausable(false)).associatedAccountSize)
        assertEquals(191, requireMint(fee() + hook() + pausable(false)).associatedAccountSize)
    }

    @Test
    fun `a mint that starts accounts frozen is allowed and says so`() {
        val terms = requireMint(extension(6, byteArrayOf(2)))
        assertTrue(terms.newAccountsFrozen)
        assertEquals(170, terms.associatedAccountSize)
    }

    @Test
    fun `a transfer fee is refused whether the older or the newer one applies`() {
        assertRefused(Code.TOKEN_CHARGES_FEE, fee(olderBasisPoints = 1))
        assertRefused(Code.TOKEN_CHARGES_FEE, fee(newerBasisPoints = 256))
        assertRefused(Code.TOKEN_CHARGES_FEE, fee(newerBasisPoints = 1) + extension(16, ByteArray(129)))
        // Without a rate, or with a maximum of zero, nothing is taken.
        assertEquals(182, requireMint(fee(newerBasisPoints = 100, maximum = 0)).associatedAccountSize)
        assertEquals(182, requireMint(fee(maximum = 1_000_000)).associatedAccountSize)
    }

    @Test
    fun `each refused mint extension names its reason`() {
        assertRefused(Code.TOKEN_HAS_TRANSFER_HOOK, hook(program = true))
        assertRefused(Code.TOKEN_PAUSED, pausable(true))
        assertRefused(Code.TOKEN_NOT_TRANSFERABLE, extension(9, ByteArray(0)))
        assertRefused(Code.TOKEN_AMOUNT_SCALED, extension(10, ByteArray(52)))
        assertRefused(Code.TOKEN_AMOUNT_SCALED, extension(25, ByteArray(56)))
        // Confidential fees without a fee configuration, an account state that does not exist, account-only extensions
        // on a mint, confidential mint-and-burn, and types nobody has published yet.
        assertRefused(Code.UNSUPPORTED_TOKEN, extension(16, ByteArray(129)))
        assertRefused(Code.UNSUPPORTED_TOKEN, extension(6, byteArrayOf(0)))
        assertRefused(Code.UNSUPPORTED_TOKEN, extension(7, ByteArray(0)))
        assertRefused(Code.UNSUPPORTED_TOKEN, extension(24, ByteArray(196)))
        assertRefused(Code.UNSUPPORTED_TOKEN, extension(28, ByteArray(32)))
        assertRefused(Code.UNSUPPORTED_TOKEN, extension(900, ByteArray(1)))
        // One allowed extension does not excuse a refused one after it.
        assertRefused(Code.TOKEN_NOT_TRANSFERABLE, extension(18, ByteArray(64)) + extension(9, ByteArray(0)))
    }

    @Test
    fun `an extension list that cannot be read to its end is refused`() {
        val pointer = extension(18, ByteArray(64))
        val broken = listOf(
            pointer.dropLast(1).toByteArray(), pointer + 1, pointer + 0, pointer + byteArrayOf(0, 0, 0, 1), pointer + pointer,
            extension(18, ByteArray(63)), extension(6, ByteArray(2) { 1 })
        )
        broken.forEach { assertRefused(Code.UNSUPPORTED_TOKEN, it) }
        val marked = SolanaTokenFixtures.mint(extensions = pointer)
        assertRefused(Code.UNSUPPORTED_TOKEN) { requireMintBytes(marked.copyOf().also { it[165] = 2 }) }
        assertRefused(Code.UNSUPPORTED_TOKEN) { requireMintBytes(marked.copyOf().also { it[120] = 1 }) }
        assertRefused(Code.UNSUPPORTED_TOKEN) { requireMintBytes(marked.copyOf(166)) }
        // Data as long as what was asked for may go on: its end was not seen.
        assertRefused(Code.UNSUPPORTED_TOKEN, extension(19, ByteArray(4_096 - 170) { 1 }))
        assertEquals(170, requireMint(extension(19, ByteArray(4_095 - 170) { 1 })).associatedAccountSize)
        // The token program's own two-byte padding ends a list.
        assertEquals(170, requireMint(pointer + byteArrayOf(0, 0)).associatedAccountSize)
    }

    @Test
    fun `live mints are judged as their parsed answers describe them`() {
        // Zero fee and an empty hook: 187 bytes is also the size of every PYUSD account on chain.
        assertEquals(187, requireMintBytes(SolanaTokenFixtures.PYUSD).associatedAccountSize)
        assertRefused(Code.TOKEN_CHARGES_FEE) { requireMintBytes(SolanaTokenFixtures.BERN, decimals = 5) }
        assertRefused(Code.TOKEN_AMOUNT_SCALED) { requireMintBytes(SolanaTokenFixtures.TSLAX, decimals = 8) }
    }

    @Test
    fun `the classic token program has no extensions`() {
        val spl = SolanaTokenProgram.SplToken
        assertEquals(165, SolanaAccountPreflight.requireMint(info(SolanaTokenFixtures.mint(), spl), 6, spl).associatedAccountSize)
        assertThrows(IllegalArgumentException::class.java) {
            SolanaAccountPreflight.requireMint(info(SolanaTokenFixtures.mint(extensions = hook()), spl), 6, spl)
        }
    }

    @Test
    fun `account extensions that leave a transfer alone are allowed and the balance is read`() {
        val allowed = mapOf(
            "immutableOwner" to extension(7, ByteArray(0)),
            "transferFeeAmount" to extension(2, ByteArray(8)),
            "transferHookAccount" to extension(15, ByteArray(1)),
            "pausableAccount" to extension(27, ByteArray(0)),
            "cpiGuard" to extension(11, byteArrayOf(1)),
            "confidentialTransferAccount" to extension(5, ByteArray(295) { 1 }),
            "memoTransfer off" to extension(8, byteArrayOf(0))
        )
        for (receives in listOf(false, true)) {
            for ((name, extensions) in allowed) assertEquals(name, BigInteger.valueOf(77), tokenBalance(extensions, receives))
            assertEquals(BigInteger.valueOf(77), tokenBalance(allowed.values.reduce(ByteArray::plus), receives))
        }
    }

    @Test
    fun `an account that needs a memo or carries anything else is refused by name`() {
        // Rules for incoming transfers: the sender's own account can have them and still send.
        val memo = extension(7, ByteArray(0)) + extension(8, byteArrayOf(1))
        assertRefused(Code.TOKEN_ACCOUNT_REQUIRES_MEMO) { tokenBalance(memo, receives = true) }
        assertEquals(BigInteger.valueOf(77), tokenBalance(memo))
        val confidentialOnly = extension(5, ByteArray(295) { if (it == 262) 0 else 1 })
        assertRefused(Code.TOKEN_ACCOUNT_CONFIDENTIAL_ONLY) { tokenBalance(confidentialOnly, receives = true) }
        assertEquals(BigInteger.valueOf(77), tokenBalance(confidentialOnly))
        // Every other byte of that extension, such as an account not yet approved, leaves a plain transfer alone.
        val plainOnly = extension(5, ByteArray(295) { if (it == 262) 1 else 0 })
        assertEquals(BigInteger.valueOf(77), tokenBalance(plainOnly, receives = true))
        assertRefused(Code.TOKEN_NOT_TRANSFERABLE) { tokenBalance(extension(13, ByteArray(0))) }
        assertRefused(Code.UNSUPPORTED_TOKEN) { tokenBalance(extension(17, ByteArray(64))) }
        assertRefused(Code.UNSUPPORTED_TOKEN) { tokenBalance(extension(18, ByteArray(64))) }
        assertRefused(Code.UNSUPPORTED_TOKEN) { tokenBalance(extension(8, ByteArray(0))) }
    }

    private fun requireMint(extensions: ByteArray) = requireMintBytes(SolanaTokenFixtures.mint(extensions = extensions))

    private fun requireMintBytes(bytes: ByteArray, decimals: Int = 6) =
        SolanaAccountPreflight.requireMint(info(bytes), decimals, SolanaTokenProgram.Token2022)

    private fun tokenBalance(extensions: ByteArray, receives: Boolean = false): BigInteger {
        val account = ByteArray(165).also {
            SolanaPublicKeyCodec.decode(MINT).copyInto(it)
            SolanaPublicKeyCodec.decode(WALLET).copyInto(it, 32)
            it[64] = 77
            it[108] = 1
        }
        return SolanaAccountPreflight.tokenBalance(info(account + 2 + extensions), MINT, WALLET, SolanaTokenProgram.Token2022, receives)
    }

    private fun assertRefused(code: Code, extensions: ByteArray) = assertRefused(code) { requireMint(extensions) }

    private fun assertRefused(code: Code, action: () -> Unit) {
        assertEquals(code, assertThrows(SolanaPaymentQuoteException::class.java) { action() }.code)
    }

    private fun info(bytes: ByteArray, program: SolanaTokenProgram = SolanaTokenProgram.Token2022) =
        SolanaRpcAccountInfo(program.programAddress, 1, false, Base64.getEncoder().encodeToString(bytes))

    private fun extension(type: Int, value: ByteArray) = SolanaTokenFixtures.extension(type, value)

    /** Two authorities and the withheld amount, then epoch, maximum and basis points of the older and the newer fee. */
    private fun fee(olderBasisPoints: Int = 0, newerBasisPoints: Int = 0, maximum: Int = 1): ByteArray {
        val value = ByteArray(108) { if (it < 72) 9 else 0 }
        for ((offset, points) in listOf(72 to olderBasisPoints, 90 to newerBasisPoints)) {
            value[offset] = 5
            for (index in 0..3) value[offset + 8 + index] = (maximum shr (8 * index)).toByte()
            value[offset + 16] = points.toByte()
            value[offset + 17] = (points shr 8).toByte()
        }
        return extension(1, value)
    }

    private fun hook(program: Boolean = false) = extension(14, ByteArray(64) { if (it < 32 || (program && it == 63)) 1 else 0 })

    private fun pausable(paused: Boolean) = extension(26, ByteArray(33) { if (it < 32 || paused) 1 else 0 })

    private companion object {
        const val WALLET = "AKnL4NNf3DGWZJS6cPknBuEGnVsV4A4m5tgebLHaRSZ9"
        const val MINT = "2b1kV6DkPAnxd5ixfnxCpjxmKwqjjaYmCZfHsFu24GXo"
    }
}
