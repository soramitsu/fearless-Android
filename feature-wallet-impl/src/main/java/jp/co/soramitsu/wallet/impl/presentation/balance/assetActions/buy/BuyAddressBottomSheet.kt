package jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy

import android.content.Context
import jp.co.soramitsu.common.resources.ClipboardManager
import jp.co.soramitsu.common.view.bottomSheet.AlertBottomSheet
import jp.co.soramitsu.feature_wallet_impl.R

/**
 * MoonPay takes a prefilled address only with a server's signature, so its page asks the user for one. This sheet shows
 * the wallet's address, copies it and then opens the page. Closing the sheet copies nothing and opens nothing.
 */
internal fun buyAddressSheet(context: Context, payload: BuyMixin.IntegrationPayload, openProvider: () -> Unit): AlertBottomSheet {
    val seller = payload.provider.name
    val symbol = payload.chainAsset.symbol.uppercase()
    return AlertBottomSheet.Builder(context)
        .setTitle(context.getString(R.string.wallet_buy_address_title, symbol, seller))
        .setMessage(context.getString(R.string.wallet_buy_address_message, seller, symbol, payload.address))
        .setButtonText(R.string.wallet_buy_address_continue)
        .setIcon(payload.provider.icon)
        .callback {
            ClipboardManager(context.getSystemService(android.content.ClipboardManager::class.java)).addToClipboard(payload.address)
            openProvider()
        }
        .build()
}
