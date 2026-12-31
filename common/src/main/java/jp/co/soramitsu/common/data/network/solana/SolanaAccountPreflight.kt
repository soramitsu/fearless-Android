package jp.co.soramitsu.common.data.network.solana

import jp.co.soramitsu.common.data.network.solana.SolanaAccountPreflightException.Code
import org.bouncycastle.math.ec.rfc8032.Ed25519
import java.math.BigInteger
import java.util.Base64

/** Validates signing-capable wallet recipients and exact SPL layouts before composing a payment. */
object SolanaAccountPreflight {
    /** A wallet recipient must be a real signing key and absent or a plain system-owned account. */
    fun requireWallet(address: String, account: SolanaRpcAccountInfo?) {
        val publicKey = try { SolanaPublicKeyCodec.decode(address) } catch (_: IllegalArgumentException) {
            throw SolanaAccountPreflightException(Code.RECIPIENT_CANNOT_SIGN)
        }
        // This is signature-key validation, deliberately different from PDA point decompression.
        if (!Ed25519.validatePublicKeyFull(publicKey, 0)) fail(Code.RECIPIENT_CANNOT_SIGN)
        if (account != null && (account.ownerProgram != SolanaTransferTransactionBuilder.SYSTEM_PROGRAM_ADDRESS ||
                account.executable || account.dataBase64.isNotEmpty())) fail(Code.RECIPIENT_IS_NOT_WALLET)
    }

    /**
     * A SOL recipient is a signing wallet key (absent or a plain System account) or an existing plain System
     * account at any address, such as a funded multisig vault at a program-derived address. Programs, token
     * accounts and other program-owned accounts are refused, as is an off-curve address with no System account:
     * nobody could sign for funds sent there. Token sends keep [requireWallet], which refuses off-curve owners.
     */
    fun requireNativeRecipient(address: String, account: SolanaRpcAccountInfo?) {
        if (account == null) return requireWallet(address, null)
        try { SolanaPublicKeyCodec.decode(address) } catch (_: IllegalArgumentException) { fail(Code.RECIPIENT_CANNOT_SIGN) }
        if (account.ownerProgram != SolanaTransferTransactionBuilder.SYSTEM_PROGRAM_ADDRESS || account.executable ||
            account.dataBase64.isNotEmpty()) fail(Code.RECIPIENT_IS_NOT_WALLET)
    }

    /**
     * Checks an initialized mint, binds its decimals to the reviewed asset and returns what its extensions mean for a
     * send. A Token-2022 mint that cannot be sent as reviewed is refused by [SolanaToken2022Policy].
     */
    internal fun requireMint(account: SolanaRpcAccountInfo?, decimals: Int,
        program: SolanaTokenProgram = SolanaTokenProgram.SplToken): SolanaToken2022Policy.Terms {
        val (bytes, extensions) = tokenData(account, MINT_LENGTH, Code.INVALID_TOKEN_MINT, program)
        if (decimals !in 0..255 || bytes[44].toInt() and 255 != decimals || bytes[45] != 1.toByte() ||
            !validOption(bytes, 0) || !validOption(bytes, 46)) fail(Code.INVALID_TOKEN_MINT)
        return if (program == SolanaTokenProgram.Token2022) SolanaToken2022Policy.mintTerms(extensions) else SolanaToken2022Policy.PLAIN
    }

    /** Binds a token account to its exact mint, wallet owner and initialized state; one that [receives] must accept a plain transfer. */
    fun tokenBalance(account: SolanaRpcAccountInfo?, mint: String, wallet: String,
        program: SolanaTokenProgram = SolanaTokenProgram.SplToken, receives: Boolean = false): BigInteger {
        val (bytes, extensions) = tokenData(account, SolanaTokenExtension.BASE_LENGTH, Code.INVALID_TOKEN_ACCOUNT, program)
        val expectedMint = SolanaPublicKeyCodec.decode(mint)
        val expectedWallet = SolanaPublicKeyCodec.decode(wallet)
        if (!bytes.copyOfRange(0, 32).contentEquals(expectedMint) || !bytes.copyOfRange(32, 64).contentEquals(expectedWallet) ||
            !validOption(bytes, 72) || !validOption(bytes, 109) || !validOption(bytes, 129)) fail(Code.INVALID_TOKEN_ACCOUNT)
        if (bytes[108] == 2.toByte()) fail(Code.TOKEN_ACCOUNT_FROZEN)
        if (bytes[108] != 1.toByte()) fail(Code.INVALID_TOKEN_ACCOUNT)
        SolanaToken2022Policy.requireAccount(extensions, receives)
        return BigInteger(1, bytes.copyOfRange(64, 72).reversedArray())
    }

    /** The recipient must reach rent exemption; the sender must end at zero or remain exempt. */
    fun requireNativeRent(balance: Long, amount: Long, fee: Long, rent: Long, recipientBalance: Long) {
        require(balance >= 0 && amount > 0 && fee >= 0 && rent >= 0 && recipientBalance >= 0)
        val remaining = BigInteger.valueOf(balance).subtract(BigInteger.valueOf(amount)).subtract(BigInteger.valueOf(fee))
        if (remaining.signum() < 0) fail(Code.INSUFFICIENT_BALANCE)
        if (remaining.signum() > 0 && remaining < BigInteger.valueOf(rent)) fail(Code.SENDER_BELOW_RENT)
        if (BigInteger.valueOf(recipientBalance).add(BigInteger.valueOf(amount)) < BigInteger.valueOf(rent)) fail(Code.RECIPIENT_BELOW_RENT)
    }

    /** Account-creation rent is a debit in addition to the network fee for token sends. */
    fun requireTokenRent(balance: Long, fee: Long, creationRent: Long, walletRent: Long) {
        require(balance >= 0 && fee >= 0 && creationRent >= 0 && walletRent >= 0)
        val remaining = BigInteger.valueOf(balance).subtract(BigInteger.valueOf(fee)).subtract(BigInteger.valueOf(creationRent))
        if (remaining.signum() < 0) fail(Code.INSUFFICIENT_BALANCE)
        if (remaining.signum() > 0 && remaining < BigInteger.valueOf(walletRent)) fail(Code.SENDER_BELOW_RENT)
    }

    /** The account's bytes and, for a Token-2022 account longer than its plain layout, every extension it carries. */
    private fun tokenData(account: SolanaRpcAccountInfo?, length: Int, code: Code,
        program: SolanaTokenProgram): Pair<ByteArray, Map<SolanaTokenExtension, ByteArray>> {
        if (account == null || account.executable || account.ownerProgram != program.programAddress) fail(code)
        val bytes = try { Base64.getDecoder().decode(account.dataBase64) } catch (_: IllegalArgumentException) { fail(code) }
        if (bytes.size == length) return bytes to emptyMap()
        if (program != SolanaTokenProgram.Token2022 || bytes.size < length) fail(code)
        // A list that fills the whole probe may go on past it, so its end was not seen.
        val kind = if (length == MINT_LENGTH) SolanaTokenExtension.MINT_KIND else SolanaTokenExtension.ACCOUNT_KIND
        val extensions = if (bytes.size < SolanaRpcAccountInfo.PROBE_SIZE) SolanaTokenExtension.parse(bytes, length, kind) else null
        return bytes to (extensions ?: throw SolanaPaymentQuoteException(SolanaPaymentQuoteException.Code.UNSUPPORTED_TOKEN))
    }

    private fun validOption(bytes: ByteArray, offset: Int): Boolean = bytes[offset] in 0..1 &&
        bytes[offset + 1] == 0.toByte() && bytes[offset + 2] == 0.toByte() && bytes[offset + 3] == 0.toByte()

    private fun fail(code: Code): Nothing = throw SolanaAccountPreflightException(code)

    private const val MINT_LENGTH = 82
}
