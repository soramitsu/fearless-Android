package jp.co.soramitsu.common.utils

import androidx.annotation.StringRes
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.model.UniversalWalletRegistry

/**
 * What to tell someone who entered an address in another format of its SORA network, or null for any other text. The
 * address is never converted: only its owner can say which account they use now. With a selected [chainId], only an
 * address of that network has a message: a new address would not help someone who is sending on another one.
 */
@StringRes
fun irohaAddressFormatMessage(address: String, chainId: String? = null): Int? =
    UniversalWalletRegistry.irohaNetworks.filter { chainId == null || chainId in it.chainIds }.firstNotNullOfOrNull { network ->
        when (IrohaAddressCodec.format(address.trim(), network.chainDiscriminant)) {
            IrohaAddressCodec.Format.RETIRED -> R.string.iroha_recipient_retired
            IrohaAddressCodec.Format.NEWER -> R.string.iroha_recipient_newer
            IrohaAddressCodec.Format.CURRENT, null -> null
        }
    }
