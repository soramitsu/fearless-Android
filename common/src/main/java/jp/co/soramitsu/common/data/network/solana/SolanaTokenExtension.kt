package jp.co.soramitsu.common.data.network.solana

/**
 * The Token-2022 extensions this app knows, with their type number and exact length (null: variable) in the
 * type-length-value list that follows a mint or token account.
 */
internal enum class SolanaTokenExtension(val type: Int, val length: Int?) {
    TransferFeeConfig(1, 108),
    TransferFeeAmount(2, 8),
    MintCloseAuthority(3, 32),
    ConfidentialTransferMint(4, 65),
    ConfidentialTransferAccount(5, 295),
    DefaultAccountState(6, 1),
    ImmutableOwner(7, 0),
    MemoTransfer(8, 1),
    NonTransferable(9, 0),
    InterestBearingConfig(10, 52),
    CpiGuard(11, 1),
    PermanentDelegate(12, 32),
    NonTransferableAccount(13, 0),
    TransferHook(14, 64),
    TransferHookAccount(15, 1),
    ConfidentialTransferFeeConfig(16, 129),
    MetadataPointer(18, 64),
    TokenMetadata(19, null),
    GroupPointer(20, 64),
    TokenGroup(21, 80),
    GroupMemberPointer(22, 64),
    TokenGroupMember(23, 72),
    ScaledUiAmountConfig(25, 56),
    PausableConfig(26, 33),
    PausableAccount(27, 0);

    companion object {
        /** Every mint and account with extensions is padded to this length, then names its kind in one byte. */
        const val BASE_LENGTH = 165
        const val MINT_KIND: Byte = 1
        const val ACCOUNT_KIND: Byte = 2
        private const val TYPE_LENGTH = 2
        private const val HEADER_LENGTH = 4
        private const val BYTE_MASK = 0xff

        /**
         * Reads the whole extension list of [bytes], whose plain layout is [baseLength] long. Null when any byte is
         * not understood: an unknown or repeated extension, a wrong length, an empty or cut-off list, or data after it.
         */
        fun parse(bytes: ByteArray, baseLength: Int, kind: Byte): Map<SolanaTokenExtension, ByteArray>? {
            if (bytes.size <= BASE_LENGTH || bytes[BASE_LENGTH] != kind) return null
            if ((baseLength until BASE_LENGTH).any { bytes[it] != 0.toByte() }) return null
            val found = LinkedHashMap<SolanaTokenExtension, ByteArray>()
            var offset = BASE_LENGTH + 1
            while (offset < bytes.size) {
                val left = bytes.size - offset
                // Type zero ends the list: the token program pads an account whose length would look like a multisig's.
                if (left >= TYPE_LENGTH && (offset until bytes.size).all { bytes[it] == 0.toByte() }) break
                if (left < HEADER_LENGTH) return null
                val type = bytes.unsignedShort(offset)
                val length = bytes.unsignedShort(offset + TYPE_LENGTH)
                val extension = entries.firstOrNull { it.type == type } ?: return null
                val end = offset + HEADER_LENGTH + length
                val known = extension.length == null || extension.length == length
                if (!known || end > bytes.size || extension in found) return null
                found[extension] = bytes.copyOfRange(offset + HEADER_LENGTH, end)
                offset = end
            }
            return found.takeIf { it.isNotEmpty() }
        }

        private fun ByteArray.unsignedShort(offset: Int): Int =
            (this[offset].toInt() and BYTE_MASK) or ((this[offset + 1].toInt() and BYTE_MASK) shl Byte.SIZE_BITS)
    }
}
