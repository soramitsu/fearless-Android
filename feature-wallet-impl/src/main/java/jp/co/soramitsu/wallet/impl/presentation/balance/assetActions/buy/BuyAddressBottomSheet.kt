package jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy

import android.content.Context
import jp.co.soramitsu.common.resources.ClipboardManager
import jp.co.soramitsu.common.view.bottomSheet.AlertBottomSheet
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.wallet.impl.data.buyToken.MoonPayProvider

/**
 * A prefilled address needs a signature that only a server can make, so MoonPay's page asks the user for one. This
 * sheet shows the wallet's address, copies it and then opens the page. Closing it copies nothing and opens nothing.
 */
internal fun buyAddressSheet(context: Context, payload: BuyMixin.IntegrationPayload, openProvider: () -> Unit): AlertBottomSheet {
    val seller = payload.provider.name
    val symbol = payload.chainAsset.symbol.uppercase()
    val moonPay = payload.provider as? MoonPayProvider
    val instructions = context.getString(R.string.wallet_buy_address_message, seller, symbol, payload.address)
    val message = if (moonPay?.buyAvailability(symbol) == MoonPayProvider.BuyAvailability.UNKNOWN_REGION) {
        context.getString(R.string.wallet_buy_moonpay_eea_notice, symbol) + "\n\n" + instructions
    } else {
        instructions
    }
    return AlertBottomSheet.Builder(context)
        .setTitle(context.getString(R.string.wallet_buy_address_title, symbol, seller))
        .setMessage(message)
        .setButtonText(R.string.wallet_buy_address_continue)
        .setIcon(payload.provider.icon)
        .callback {
            if (moonPay?.buyAvailability(symbol) == MoonPayProvider.BuyAvailability.EEA_RESTRICTED) return@callback
            ClipboardManager(context.getSystemService(android.content.ClipboardManager::class.java)).addToClipboard(payload.address)
            openProvider()
        }
        .build()
}
