package jp.co.soramitsu.wallet.impl.presentation.balance.detail

import android.content.Context
import android.os.Bundle
import jp.co.soramitsu.account.api.presentation.actions.CopyCallback
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.view.bottomSheet.list.fixed.FixedListBottomSheet
import jp.co.soramitsu.common.view.bottomSheet.list.fixed.item

class BalanceDetailOptionsBottomSheet(
    context: Context,
    val address: String,
    private val onExportAccount: () -> Unit,
    private val onSwitchNode: () -> Unit,
    private val onCopy: CopyCallback,
    private val onClaimReward: (() -> Unit)?,
    private val wrappedBitcoin: WrappedBitcoinOption? = null
) : FixedListBottomSheet(context) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setTitle(R.string.account_option)

        item(R.drawable.ic_share_arrow_white_24, R.string.account_export) {
            onExportAccount()
        }

        item(R.drawable.ic_refresh_white_24, R.string.switch_node) {
            onSwitchNode()
        }

        item(R.drawable.ic_copy_24, R.string.common_copy_address) {
            onCopy(address)
        }

        wrappedBitcoin?.let { option ->
            val action = if (option.enabled) R.string.bitcoin_bip49_disable else R.string.bitcoin_bip49_enable
            item(R.drawable.ic_info_white_24, action) {
                val message = if (option.enabled) R.string.bitcoin_bip49_disable_notice else R.string.bitcoin_bip49_enable_notice
                androidx.appcompat.app.AlertDialog.Builder(context)
                    .setTitle(action)
                    .setMessage(context.getString(message, option.chainName, address))
                    .setPositiveButton(action) { _, _ -> option.confirm() }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        onClaimReward?.let { claimReward ->
            item(R.drawable.ic_info_white_24, R.string.pool_claim_reward) {
                claimReward.invoke()
            }
        }
    }
}

class BalanceDetailEthereumOptionsBottomSheet(
    context: Context,
    val address: String,
    private val onExportAccount: () -> Unit,
    private val onCopy: CopyCallback
) : FixedListBottomSheet(context) {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setTitle(R.string.account_option)

        item(R.drawable.ic_share_arrow_white_24, R.string.account_export) {
            onExportAccount()
        }

        item(R.drawable.ic_copy_24, R.string.common_copy_address) {
            onCopy(address)
        }
    }
}
