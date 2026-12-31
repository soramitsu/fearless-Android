package jp.co.soramitsu.common.data.network.solana

import jp.co.soramitsu.common.data.network.solana.SolanaPaymentQuoteException.Code

/**
 * Which Token-2022 tokens can be sent with a plain TransferChecked for exactly the reviewed amount. Anything that
 * would change the amount, call another program or be refused by the token itself is refused here, by name, before a
 * signature; an extension that is not listed is refused too.
 */
internal object SolanaToken2022Policy {
    /** What the mint decides about a send: the size of a new recipient account, and whether it would start frozen. */
    data class Terms(val associatedAccountSize: Int, val newAccountsFrozen: Boolean)

    val PLAIN = Terms(PLAIN_ACCOUNT_SIZE, newAccountsFrozen = false)

    fun mintTerms(extensions: Map<SolanaTokenExtension, ByteArray>): Terms {
        extensions.forEach { (extension, value) ->
            when (extension) {
                SolanaTokenExtension.MetadataPointer, SolanaTokenExtension.TokenMetadata, SolanaTokenExtension.GroupPointer,
                SolanaTokenExtension.TokenGroup, SolanaTokenExtension.GroupMemberPointer, SolanaTokenExtension.TokenGroupMember,
                SolanaTokenExtension.MintCloseAuthority, SolanaTokenExtension.PermanentDelegate,
                SolanaTokenExtension.ConfidentialTransferMint -> Unit
                // The fee itself is judged by its own extension, without which this one has no meaning.
                SolanaTokenExtension.ConfidentialTransferFeeConfig ->
                    if (SolanaTokenExtension.TransferFeeConfig !in extensions) refuse(Code.UNSUPPORTED_TOKEN)
                SolanaTokenExtension.TransferFeeConfig -> if (FEE_OFFSETS.any { chargesFee(value, it) }) refuse(Code.TOKEN_CHARGES_FEE)
                SolanaTokenExtension.TransferHook ->
                    if ((PUBLIC_KEY_LENGTH until value.size).any { value[it] != ZERO }) refuse(Code.TOKEN_HAS_TRANSFER_HOOK)
                SolanaTokenExtension.PausableConfig -> if (value[PUBLIC_KEY_LENGTH] != ZERO) refuse(Code.TOKEN_PAUSED)
                SolanaTokenExtension.DefaultAccountState ->
                    if (value[0] != ACCOUNT_INITIALIZED && value[0] != ACCOUNT_FROZEN) refuse(Code.UNSUPPORTED_TOKEN)
                SolanaTokenExtension.NonTransferable -> refuse(Code.TOKEN_NOT_TRANSFERABLE)
                SolanaTokenExtension.InterestBearingConfig, SolanaTokenExtension.ScaledUiAmountConfig -> refuse(Code.TOKEN_AMOUNT_SCALED)
                else -> refuse(Code.UNSUPPORTED_TOKEN)
            }
        }
        return Terms(newAccountSize(extensions.keys), extensions[SolanaTokenExtension.DefaultAccountState]?.get(0) == ACCOUNT_FROZEN)
    }

    /**
     * Extensions of a token account that leave a plain transfer as it is. Its rules for incoming transfers count only
     * when it [receives]: the sender's own account can have them and still send.
     */
    fun requireAccount(extensions: Map<SolanaTokenExtension, ByteArray>, receives: Boolean) = extensions.forEach { (extension, value) ->
        when (extension) {
            SolanaTokenExtension.ImmutableOwner, SolanaTokenExtension.TransferFeeAmount, SolanaTokenExtension.TransferHookAccount,
            SolanaTokenExtension.PausableAccount, SolanaTokenExtension.CpiGuard -> Unit
            SolanaTokenExtension.ConfidentialTransferAccount ->
                if (receives && value[ALLOWS_PLAIN_CREDITS_OFFSET] == ZERO) refuse(Code.TOKEN_ACCOUNT_CONFIDENTIAL_ONLY)
            SolanaTokenExtension.MemoTransfer -> if (receives && value[0] != ZERO) refuse(Code.TOKEN_ACCOUNT_REQUIRES_MEMO)
            SolanaTokenExtension.NonTransferableAccount -> refuse(Code.TOKEN_NOT_TRANSFERABLE)
            else -> refuse(Code.UNSUPPORTED_TOKEN)
        }
    }

    /**
     * The associated-token program gives every Token-2022 account ImmutableOwner, and the token program adds the
     * account side of these mint extensions: type and length (4 bytes) plus the value of each.
     */
    private fun newAccountSize(mint: Set<SolanaTokenExtension>): Int {
        val added = listOfNotNull(
            SolanaTokenExtension.ImmutableOwner,
            SolanaTokenExtension.TransferFeeAmount.takeIf { SolanaTokenExtension.TransferFeeConfig in mint },
            SolanaTokenExtension.TransferHookAccount.takeIf { SolanaTokenExtension.TransferHook in mint },
            SolanaTokenExtension.PausableAccount.takeIf { SolanaTokenExtension.PausableConfig in mint }
        )
        return PLAIN_ACCOUNT_SIZE + 1 + added.sumOf { EXTENSION_HEADER_LENGTH + requireNotNull(it.length) }
    }

    /** One fee entry is epoch (8), maximum fee (8) and basis points (2). No fee when either of the last two is zero. */
    private fun chargesFee(value: ByteArray, offset: Int): Boolean {
        val maximum = value.copyOfRange(offset + LONG_LENGTH, offset + 2 * LONG_LENGTH)
        val basisPoints = value.copyOfRange(offset + 2 * LONG_LENGTH, offset + 2 * LONG_LENGTH + 2)
        return maximum.any { it != ZERO } && basisPoints.any { it != ZERO }
    }

    private fun refuse(code: Code): Nothing = throw SolanaPaymentQuoteException(code)

    private const val PLAIN_ACCOUNT_SIZE = 165
    private const val EXTENSION_HEADER_LENGTH = 4
    private const val PUBLIC_KEY_LENGTH = 32
    private const val LONG_LENGTH = 8
    private const val ZERO: Byte = 0
    private const val ACCOUNT_INITIALIZED: Byte = 1
    private const val ACCOUNT_FROZEN: Byte = 2
    // Two authorities (64) and the withheld amount (8) come first, then the older and the newer fee (18 each).
    private val FEE_OFFSETS = listOf(72, 90)
    // allow_non_confidential_credits follows approved (1), a key (32), three ciphertexts (64 each), the decryptable
    // balance (36) and allow_confidential_credits (1).
    private const val ALLOWS_PLAIN_CREDITS_OFFSET = 262
}
