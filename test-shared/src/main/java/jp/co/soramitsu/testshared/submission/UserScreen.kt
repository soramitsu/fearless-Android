package jp.co.soramitsu.testshared.submission

import java.util.concurrent.atomic.AtomicBoolean
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.submission.ShownSubmissions

/** The user's screen in a test: what is on it, with the wallet unlocked. */
object UserScreen {
    /** A sheet, dialog or toast shows [text]. */
    suspend fun shows(text: String?) = seen { ShownSubmissions.textShown(requireNotNull(text) { "Nothing to show" }) }

    /** The success sheet, or a message that something was sent, opens for [transactionHash]. */
    suspend fun showsReceipt(transactionHash: String?) =
        seen { ShownSubmissions.receiptShown(requireNotNull(transactionHash) { "No receipt" }) }

    /** A recovery screen shows what became of [transactionHash]. */
    suspend fun showsOutcome(transactionHash: String) = seen { ShownSubmissions.outcomeShown(transactionHash) }

    /** Whether [text] on screen tells the user what became of [transactionHash], so that its record goes. */
    suspend fun tellsOutcome(text: String?, transactionHash: String): Boolean {
        val told = AtomicBoolean()
        ShownSubmissions.whenOutcomeShown(transactionHash) { told.set(true) }
        shows(text)
        return told.get()
    }

    /** The process ends before anything else is shown, and the app starts again. */
    fun restarts() = ShownSubmissions.forgetWaiting()

    private suspend fun seen(report: () -> Unit) {
        WalletSessionLock.unlock()
        report()
        ShownSubmissions.settleShown()
    }
}
