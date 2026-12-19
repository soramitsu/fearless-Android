package jp.co.soramitsu.polkaswap.api.domain

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** The wallet, network and actual signing account shown when opening a swap review. */
@Parcelize
data class SwapScope(val walletId: Long, val chainId: String, val accountHex: String) : Parcelable
