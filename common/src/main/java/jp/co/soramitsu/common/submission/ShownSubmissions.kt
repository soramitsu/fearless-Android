package jp.co.soramitsu.common.submission

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.coroutineScope
import androidx.lifecycle.withResumed
import jp.co.soramitsu.common.data.storage.pin.WalletSessionLock
import jp.co.soramitsu.common.utils.Event
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Drops the record of a transaction that went through, or may have, only once a screen told the user so. The code that
 * learned it keeps the record, registers how to drop it ([whenSentShown], [whenOutcomeShown]) and returns or throws the
 * message. The screen reports what it shows while it is resumed, and every gate waits for those drops before it reads
 * its records ([settleShown]).
 *
 * What a screen shows counts by what it says, never by the hash in it alone: a text counts only when it holds a whole
 * [message], a receipt only for a transaction that was returned as sent. So a sheet that says "outcome unknown" and is
 * still open, or was restored, tells nothing about a transaction that landed since.
 *
 * When the screen was gone, was covered by the PIN, or the process ended first, nothing is dropped: the next send finds
 * the record, decides it again from the network, and says it once more before anything new is signed. A lost message
 * costs one extra stop, never a second payment. A record that proves nothing was sent (refused, expired, replaced,
 * included but failed) needs no screen and never comes here.
 */
object ShownSubmissions {
    private class Waiting {
        val sent = mutableListOf<suspend () -> Unit>()
        val outcome = mutableListOf<suspend () -> Unit>()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val waiting = mutableMapOf<String, Waiting>()
    private val messages = mutableMapOf<String, String>()
    private val drops = mutableSetOf<Job>()

    /**
     * [transactionHash] is being returned as sent: [drop] runs when a receipt for it, or a message about its outcome, is
     * on screen. It must drop only the record of that transaction and do nothing when it is gone, because the same
     * transaction can be registered again before anything about it is seen.
     */
    fun whenSentShown(transactionHash: String, drop: suspend () -> Unit) = await(transactionHash) { sent += drop }

    /** What became of [transactionHash] was learned later: [drop] runs, as above, when a screen says that. */
    fun whenOutcomeShown(transactionHash: String, drop: suspend () -> Unit) = await(transactionHash) { outcome += drop }

    /** Returns [text], which says that [transactionHash] went through or that nobody can tell. Every such text comes from here. */
    fun message(transactionHash: String, text: String): String {
        synchronized(waiting) { messages[text] = key(transactionHash) }
        return text
    }

    /** [text] is on the user's screen now, perhaps with more around a [message]. Any other text changes nothing. */
    fun textShown(text: String) = seen {
        messages.keys.filter { it in text }.forEach { told(messages.getValue(it), ofOutcome = true) }
    }

    /** A receipt says that [transactionHash] was sent. */
    fun receiptShown(transactionHash: String) = seen { told(key(transactionHash), ofOutcome = false) }

    /** A recovery screen says what became of [transactionHash]. */
    fun outcomeShown(transactionHash: String) = seen { told(key(transactionHash), ofOutcome = true) }

    /** Waits until the records of everything shown so far are dropped, so that a message that was seen stops nothing. */
    suspend fun settleShown() = synchronized(waiting) { drops.toList() }.joinAll()

    /** What a restart of the process forgets. */
    @VisibleForTesting
    fun forgetWaiting() = synchronized(waiting) {
        waiting.clear()
        messages.clear()
    }

    private fun await(transactionHash: String, register: Waiting.() -> Unit) {
        val hash = key(transactionHash)
        synchronized(waiting) { waiting.getOrPut(hash) { Waiting() }.register() }
    }

    private fun key(transactionHash: String): String = transactionHash.removePrefix("0x").lowercase()
        .also { require(it.isNotBlank()) { "A transaction hash is empty" } }

    /** The PIN screen covers or closes whatever resumes while the wallet is locked. */
    private fun seen(report: () -> Unit) {
        if (!WalletSessionLock.isLocked()) synchronized(waiting) { report() }
    }

    private fun told(hash: String, ofOutcome: Boolean) {
        val record = waiting[hash] ?: return
        val told = if (ofOutcome) record.sent + record.outcome else record.sent.toList()
        record.sent.clear()
        if (ofOutcome || record.outcome.isEmpty()) waiting -= hash
        told.forEach { drop ->
            // A record that cannot be dropped stays, and the next send says it once more.
            val job = scope.launch { runCatching { drop() } }
            drops += job
            job.invokeOnCompletion { synchronized(waiting) { drops -= job } }
        }
    }
}

/** The message that a transaction was sent, for a text that does not name it. */
class SubmissionMessage(text: String, val transactionHash: String) : Event<String>(text)

/**
 * Shows a view model's messages with [show] and reports what the user saw. A message that arrived in the background is
 * delivered just before the screen resumes, so it counts only when the screen does within the time a toast lasts.
 */
fun messageObserver(lifecycle: Lifecycle, show: (String) -> Unit): Observer<Event<String>?> = Observer { event ->
    val text = event?.getContentIfNotHandled() ?: return@Observer
    show(text)
    val sent = (event as? SubmissionMessage)?.transactionHash
    val report = { if (sent != null) ShownSubmissions.receiptShown(sent) else ShownSubmissions.textShown(text) }
    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
        report()
    } else {
        lifecycle.coroutineScope.launch {
            withTimeoutOrNull(TOAST_MILLIS) { lifecycle.withResumed { report() } }
        }
    }
}

private const val TOAST_MILLIS = 2_000L
