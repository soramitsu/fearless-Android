package jp.co.soramitsu.wallet.impl.presentation.balance.assetActions.buy

import android.content.ClipboardManager
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import jp.co.soramitsu.common.view.PrimaryButton
import jp.co.soramitsu.common.view.bottomSheet.AlertBottomSheet
import jp.co.soramitsu.feature_wallet_impl.R
import jp.co.soramitsu.wallet.impl.WalletTestModels
import jp.co.soramitsu.wallet.impl.data.buyToken.MoonPayProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import jp.co.soramitsu.common.R as CommonR

/** MoonPay asks for the receiving address, so the wallet shows and copies it before the page opens. */
@RunWith(RobolectricTestRunner::class)
class BuyAddressBottomSheetRobolectricTest {

    private val activity: FragmentActivity = Robolectric.buildActivity(FragmentActivity::class.java).also {
        it.get().setTheme(CommonR.style.Theme_Soramitsu_Fearless)
    }.setup().get()
    private val clipboard = activity.getSystemService(ClipboardManager::class.java)
    private val copiedWhenOpened = mutableListOf<String?>()

    @Test
    fun theSheetNamesTheTokenAndShowsTheWholeAddress() {
        val sheet = show()

        assertEquals("Buy DOT with Moonpay", sheet.findViewById<TextView>(CommonR.id.alertTitle)!!.text.toString())
        assertEquals(
            "Moonpay will ask where to send your DOT. Copy your address and paste it there:\n\n$ADDRESS",
            sheet.findViewById<TextView>(CommonR.id.alertMessage)!!.text.toString()
        )
        assertNull(clipboard.primaryClip)
    }

    @Test
    fun continueCopiesTheAddressBeforeThePageOpens() {
        val sheet = show()

        sheet.findViewById<PrimaryButton>(CommonR.id.alertConfirmButton)!!.performClick()
        ShadowLooper.idleMainLooper()

        assertEquals(listOf<String?>(ADDRESS), copiedWhenOpened)
        assertFalse(sheet.isShowing)
    }

    @Test
    fun closingTheSheetCopiesNothingAndOpensNothing() {
        val sheet = show()

        sheet.cancel()
        ShadowLooper.idleMainLooper()

        assertFalse(sheet.isShowing)
        assertTrue(copiedWhenOpened.isEmpty())
        assertNull(clipboard.primaryClip)
    }

    @Test
    @Config(qualifiers = "ja")
    fun theTextsAreTranslated() {
        val sheet = show()

        assertEquals("MoonpayでDOTを購入", sheet.findViewById<TextView>(CommonR.id.alertTitle)!!.text.toString())
        assertTrue(sheet.findViewById<TextView>(CommonR.id.alertMessage)!!.text.endsWith(ADDRESS))
        assertEquals("アドレスをコピーして続ける", activity.getString(R.string.wallet_buy_address_continue))
    }

    @Test
    fun unknownRegionShowsNoticeAndStillAllowsCheckout() {
        val sheet = show("usdt")
        val message = sheet.findViewById<TextView>(CommonR.id.alertMessage)!!.text.toString()
        assertTrue(message.startsWith("MoonPay does not support buying USDT in the European Economic Area (EEA)."))
        assertTrue(message.endsWith(ADDRESS))
        sheet.findViewById<PrimaryButton>(CommonR.id.alertConfirmButton)!!.performClick()
        assertEquals(listOf<String?>(ADDRESS), copiedWhenOpened)
    }

    @Test
    @Config(qualifiers = "ja")
    fun aNewlyRestrictedRegionStopsAnOpenSheetBeforeCopyingTheAddress() {
        var country: String? = null
        val sheet = show("PYUSD") { country }
        val message = sheet.findViewById<TextView>(CommonR.id.alertMessage)!!.text.toString()
        assertTrue(message.startsWith("欧州経済領域（EEA）では、MoonPayでPYUSDを購入できません。"))
        country = "LI"
        sheet.findViewById<PrimaryButton>(CommonR.id.alertConfirmButton)!!.performClick()
        assertTrue(copiedWhenOpened.isEmpty())
        assertNull(clipboard.primaryClip)
    }

    private fun show(symbol: String = "dot", country: () -> String? = { null }): AlertBottomSheet {
        val clock = Clock.fixed(Instant.parse("2027-01-08T00:00:00Z"), ZoneOffset.UTC)
        val payload = BuyMixin.IntegrationPayload(
            provider = MoonPayProvider("buy.moonpay.com", "pk_test", clock, country),
            chainAsset = WalletTestModels.asset(id = symbol, symbol = symbol),
            address = ADDRESS
        )
        val sheet = buyAddressSheet(activity, payload) { copiedWhenOpened += clipboard.primaryClip?.getItemAt(0)?.text?.toString() }
        sheet.show()
        ShadowLooper.idleMainLooper()
        return sheet
    }

    private companion object {
        const val ADDRESS = "15oF4uVJwmo4TdGW7VfQxNLavjCXviqxT9S1MgbjMNHr6Sp5"
    }
}
