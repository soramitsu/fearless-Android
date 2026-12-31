package jp.co.soramitsu.wallet.impl.presentation.send.confirm

import jp.co.soramitsu.common.compose.component.ButtonViewState
import jp.co.soramitsu.common.compose.component.TitleValueViewState
import org.junit.Assert.assertEquals
import org.junit.Test

class ConfirmSendViewStateTest {
    @Test fun `network is the first confirmation fact before sender recipient and amount`() {
        val network = TitleValueViewState("Network", "Polkadot Asset Hub")
        val from = TitleValueViewState("From", "wallet")
        val state = ConfirmSendViewState("", networkInfoItem = network, fromInfoItem = from,
            amountInfoItem = TitleValueViewState("Amount", "7 USDT"), buttonState = ButtonViewState("Confirm", true))
        assertEquals(network, state.tableItems.first())
        assertEquals(from, state.tableItems[1])
    }

    @Test fun `a memo is reviewed next to its recipient`() {
        val to = TitleValueViewState("To", "exchange")
        val memo = TitleValueViewState("Message", "104")
        val amount = TitleValueViewState("Amount", "7 TON")
        val state = ConfirmSendViewState("", toInfoItem = to, memoInfoItem = memo, amountInfoItem = amount,
            buttonState = ButtonViewState("Confirm", true))
        assertEquals(listOf(to, memo, amount), state.tableItems)
    }
}
