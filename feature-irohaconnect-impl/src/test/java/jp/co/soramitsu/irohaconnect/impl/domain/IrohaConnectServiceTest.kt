package jp.co.soramitsu.irohaconnect.impl.domain

import jp.co.soramitsu.common.utils.IrohaKeyDerivation
import jp.co.soramitsu.irohaconnect.impl.WebVectors
import jp.co.soramitsu.irohaconnect.impl.WebVectors.array
import jp.co.soramitsu.irohaconnect.impl.WebVectors.bytes
import jp.co.soramitsu.irohaconnect.impl.WebVectors.objects
import jp.co.soramitsu.irohaconnect.impl.WebVectors.str
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectControl
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectCrypto
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectEncoding
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectFrame
import jp.co.soramitsu.irohaconnect.impl.protocol.IrohaConnectWire
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Session behaviour around the recorded transcripts: failures, timers, ordering and refusals. */
@OptIn(ExperimentalCoroutinesApi::class)
class IrohaConnectServiceTest {

    private val ledger = WebVectors.taira
    private val transcript = ledger.root.array("transcripts").objects().first()
    private val events = transcript.array("events").objects()
    private val sid = transcript.bytes("sidHex")
    private val uri = transcript.str("uri")
    private val appFrames = events.filter { it.str("type") == "appFrame" }.map { it.bytes("hex") }

    private class Socket : IrohaConnectSocket {
        val sent = mutableListOf<ByteArray>()
        var closed = false
        var accepting = true
        override fun send(frame: ByteArray): Boolean = accepting.also { if (it) sent += frame }
        override fun close(code: Int, reason: String) {
            closed = true
        }
    }

    private class Accounts(
        private val failure: IrohaConnectActionError? = null,
        private val signingDelayMs: Long = 0,
        var signingError: Exception? = null
    ) : IrohaConnectAccountProvider {
        private val derived = IrohaKeyDerivation.deriveAccount(WebVectors.taira.mnemonic)
        val account = IrohaConnectAccount(1, WebVectors.taira.accountAddress, "Sakura", derived.publicKeyHex)
        var signatures = 0
        var onSigned: () -> Unit = {}
        override suspend fun accounts(networkPrefix: Int) = listOf(account)
        override suspend fun sign(
            account: IrohaConnectAccount,
            networkPrefix: Int,
            message: ByteArray
        ): IrohaConnectSignature {
            failure?.let { throw IrohaConnectActionException(it) }
            signingError?.let { throw it }
            if (signingDelayMs > 0) delay(signingDelayMs)
            signatures += 1
            onSigned()
            return IrohaConnectSignature(derived.publicKeyHex, IrohaConnectCrypto.ed25519Sign(derived.privateKey, message))
        }
    }

    private class Harness(
        scope: TestScope,
        val accounts: Accounts = Accounts(),
        verifyMinamoto: suspend () -> Boolean = { false }
    ) {
        val socket = Socket()
        var listener: IrohaConnectSocketListener? = null
        val service = IrohaConnectService(
            scope = scope.backgroundScope,
            socketFactory = { _, _, socketListener ->
                listener = socketListener
                socketListener.onOpen()
                socket
            },
            accountProvider = accounts,
            now = { scope.testScheduler.currentTime },
            makeRequestId = { "request" },
            agreementEntropy = { WebVectors.taira.walletEntropy },
            makePingNonce = { 41 },
            verifyMinamoto = verifyMinamoto
        )
    }

    private suspend fun TestScope.act(block: suspend () -> Unit) {
        // A failed action must reach the caller, not the background scope (which would fail the test on its own).
        val job = backgroundScope.async { runCatching { block() } }
        runCurrent()
        job.await().getOrThrow()
    }

    private suspend fun TestScope.connected(harness: Harness) {
        act { assertNull(harness.service.connect(uri)) }
        harness.listener!!.onBinary(appFrames[0])
        runCurrent()
        act { harness.service.approveSession(ledger.accountAddress) }
        assertEquals(IrohaConnectPhase.CONNECTED, harness.service.snapshot.value.phase)
    }

    @Test
    fun minamotoVerifiesItsOwnLedgerBeforeOpeningTheRelay() = runTest {
        val invitation = WebVectors.nexus.root.array("transcripts").objects().first().str("uri")
        val mismatch = Harness(this) { false }
        assertEquals(IrohaConnectFailure.NETWORK_UNAVAILABLE, mismatch.service.connect(invitation))
        assertNull(mismatch.listener)
        val unavailable = Harness(this) { error("unavailable") }
        assertEquals(IrohaConnectFailure.NETWORK_UNAVAILABLE, unavailable.service.connect(invitation))
        assertNull(unavailable.listener)
        val verified = Harness(this) { true }
        act { assertNull(verified.service.connect(invitation)) }
        assertTrue(verified.listener != null)
        assertEquals("SORA Minamoto Mainnet", verified.service.snapshot.value.session?.networkName)
    }

    @Test
    fun shouldRefuseBadLinksWithoutTouchingTheSession() = runTest {
        val harness = Harness(this)
        act { assertEquals(IrohaConnectFailure.INVALID_LINK, harness.service.connect("iroha://connect?sid=x")) }
        act {
            assertEquals(IrohaConnectFailure.RETIRED_LINK, harness.service.connect(ledger.root.array("links").objects()[3].str("uri")))
        }
        act {
            assertEquals(IrohaConnectFailure.WRONG_NODE, harness.service.connect(ledger.root.array("links").objects()[4].str("uri")))
        }
        act {
            assertEquals(IrohaConnectFailure.UNKNOWN_NETWORK, harness.service.connect(ledger.root.array("links").objects()[6].str("uri")))
        }
        act {
            assertEquals(IrohaConnectFailure.NETWORK_UNAVAILABLE, harness.service.connect(ledger.root.array("links").objects()[7].str("uri")))
        }
        assertEquals(IrohaConnectPhase.IDLE, harness.service.snapshot.value.phase)
        assertNull(harness.listener)
    }

    @Test
    fun shouldKeepTheJoinedSession_whenTheSameLinkArrivesAgain() = runTest {
        val harness = Harness(this)
        connected(harness)
        val socket = harness.socket
        act { assertNull(harness.service.connect(uri)) }
        assertEquals(IrohaConnectPhase.CONNECTED, harness.service.snapshot.value.phase)
        assertTrue(!socket.closed)
    }

    @Test
    fun shouldFailWhenTheDappNeverOpensTheSession() = runTest {
        val harness = Harness(this)
        act { harness.service.connect(uri) }
        assertEquals(IrohaConnectPhase.CONNECTING, harness.service.snapshot.value.phase)
        advanceTimeBy(IrohaConnectService.CONNECT_TIMEOUT_MS)
        runCurrent()
        assertEquals(IrohaConnectPhase.ERROR, harness.service.snapshot.value.phase)
        assertEquals(IrohaConnectFailure.OPEN_TIMEOUT, harness.service.snapshot.value.failure)
        assertTrue(harness.socket.closed)
        act { harness.service.clearMessages() }
        assertEquals(IrohaConnectSnapshot(), harness.service.snapshot.value)
    }

    @Test
    fun shouldCloseTheSessionOnTextFramesRelayFailuresAndClosedSockets() = runTest {
        listOf<(IrohaConnectSocketListener) -> Unit>(
            { it.onText() },
            { it.onFailure(IllegalStateException("down")) },
            { it.onClosed(1006) }
        ).zip(listOf(IrohaConnectFailure.PROTOCOL_ERROR, IrohaConnectFailure.RELAY_UNREACHABLE, IrohaConnectFailure.SESSION_ENDED))
            .forEach { (event, failure) ->
                val harness = Harness(this)
                act { harness.service.connect(uri) }
                event(harness.listener!!)
                runCurrent()
                assertEquals(failure, harness.service.snapshot.value.failure)
                assertTrue(harness.socket.closed)
            }
    }

    @Test
    fun shouldCloseTheSessionOnReplayedOutOfOrderOrForeignFrames() = runTest {
        // Data before the Open frame.
        Harness(this).let { harness ->
            act { harness.service.connect(uri) }
            harness.listener!!.onBinary(appFrames[1])
            runCurrent()
            assertEquals(IrohaConnectFailure.PROTOCOL_ERROR, harness.service.snapshot.value.failure)
        }
        // The Open frame replayed.
        Harness(this).let { harness ->
            connected(harness)
            harness.listener!!.onBinary(appFrames[0])
            runCurrent()
            assertEquals(IrohaConnectFailure.PROTOCOL_ERROR, harness.service.snapshot.value.failure)
        }
        // A gap in the app's sequence.
        Harness(this).let { harness ->
            connected(harness)
            harness.listener!!.onBinary(appFrames[2])
            runCurrent()
            assertEquals(IrohaConnectFailure.PROTOCOL_ERROR, harness.service.snapshot.value.failure)
        }
        // A wallet-direction frame echoed back by a hostile relay.
        Harness(this).let { harness ->
            connected(harness)
            harness.listener!!.onBinary(IrohaConnectWire.encodePingFrame(sid, 1, 1))
            runCurrent()
            assertEquals(IrohaConnectFailure.PROTOCOL_ERROR, harness.service.snapshot.value.failure)
        }
    }

    @Test
    fun shouldSendSequencedConnectPings_andFailWhenThePingCannotBeSent() = runTest {
        val harness = Harness(this)
        connected(harness)
        advanceTimeBy(IrohaConnectService.KEEP_ALIVE_INTERVAL_MS)
        runCurrent()
        val ping = IrohaConnectWire.decodeFrame(harness.socket.sent.last(), sid, ledger.profile.agreement) as IrohaConnectFrame.Control
        assertEquals(2L, ping.sequence)
        advanceTimeBy(IrohaConnectService.KEEP_ALIVE_INTERVAL_MS)
        runCurrent()
        assertEquals(3L, (IrohaConnectWire.decodeFrame(harness.socket.sent.last(), sid, ledger.profile.agreement) as IrohaConnectFrame.Control).sequence)
        assertEquals(IrohaConnectPhase.CONNECTED, harness.service.snapshot.value.phase)
        harness.socket.accepting = false
        advanceTimeBy(IrohaConnectService.KEEP_ALIVE_INTERVAL_MS)
        runCurrent()
        assertEquals(IrohaConnectFailure.KEEPALIVE_FAILED, harness.service.snapshot.value.failure)
    }

    @Test
    fun shouldExpireAnUnansweredRequestAndRefuseASecondOne() = runTest {
        val harness = Harness(this)
        connected(harness)
        harness.listener!!.onBinary(appFrames[1])
        runCurrent()
        assertEquals(IrohaConnectPhase.REQUEST_APPROVAL, harness.service.snapshot.value.phase)
        // The next app frame in the recording is the pong; the one after it is a second transaction request.
        harness.listener!!.onBinary(appFrames[2])
        harness.listener!!.onBinary(appFrames[3])
        runCurrent()
        assertEquals(IrohaConnectNoticeCode.REQUEST_IN_PROGRESS, harness.service.snapshot.value.notice?.code)
        assertEquals(IrohaConnectPhase.REQUEST_APPROVAL, harness.service.snapshot.value.phase)
        advanceTimeBy(IrohaConnectService.SIGNING_REQUEST_TTL_MS)
        runCurrent()
        assertEquals(IrohaConnectPhase.CONNECTED, harness.service.snapshot.value.phase)
        assertEquals(IrohaConnectNoticeCode.REQUEST_EXPIRED, harness.service.snapshot.value.notice?.code)
        // Only the session approval was ever signed.
        assertEquals(1, harness.accounts.signatures)
        try {
            act { harness.service.approveRequest("request") }
            fail("an expired request must not be signed")
        } catch (error: IrohaConnectActionException) {
            assertEquals(IrohaConnectActionError.NOT_AVAILABLE, error.error)
        }
    }

    @Test
    fun shouldKeepPingingWhileASlowSignatureIsMade() = runTest {
        val harness = Harness(this, Accounts(signingDelayMs = 3 * IrohaConnectService.KEEP_ALIVE_INTERVAL_MS))
        act { harness.service.connect(uri) }
        harness.listener!!.onBinary(appFrames[0])
        runCurrent()
        val approval = backgroundScope.async { runCatching { harness.service.approveSession(ledger.accountAddress) } }
        runCurrent()
        advanceTimeBy(IrohaConnectService.KEEP_ALIVE_INTERVAL_MS)
        runCurrent()
        // The Connect Ping went out while the account key was still being derived.
        val ping = IrohaConnectWire.decodeFrame(harness.socket.sent.single(), sid, ledger.profile.agreement) as IrohaConnectFrame.Control
        assertTrue(ping.control is IrohaConnectControl.Ping)
        advanceTimeBy(3 * IrohaConnectService.KEEP_ALIVE_INTERVAL_MS)
        runCurrent()
        approval.await().getOrThrow()
        assertEquals(IrohaConnectPhase.CONNECTED, harness.service.snapshot.value.phase)
        // The approval took the next sequence number after the pings sent meanwhile.
        val approve = IrohaConnectWire.decodeFrame(harness.socket.sent.last(), sid, ledger.profile.agreement)
        assertEquals(harness.socket.sent.size.toLong(), approve.sequence)
    }

    /** The approval is on its way when the screen closes: the session goes live and must keep its keys. */
    @Test
    fun shouldKeepTheSessionKeys_whenTheCallerLeavesWhileTheApprovalIsQueued() = runTest {
        val harness = Harness(this, Accounts(signingDelayMs = 10))
        act { harness.service.connect(uri) }
        harness.listener!!.onBinary(appFrames[0])
        runCurrent()
        // An unconfined caller handles its cancellation at once, before the event loop reaches the queued approval.
        val approval = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.service.approveSession(ledger.accountAddress)
        }
        runCurrent()
        var sentWhenLeaving = -1
        harness.accounts.onSigned = {
            backgroundScope.launch {
                approval.cancel()
                sentWhenLeaving = harness.socket.sent.size
            }
        }
        advanceTimeBy(10)
        runCurrent()
        assertTrue(approval.isCancelled)
        assertEquals("the caller left before the approval was sent", 0, sentWhenLeaving)
        assertEquals(IrohaConnectPhase.CONNECTED, harness.service.snapshot.value.phase)
        // The dApp's first encrypted frame opens with the agreed key.
        harness.listener!!.onBinary(appFrames[1])
        runCurrent()
        assertEquals(IrohaConnectPhase.REQUEST_APPROVAL, harness.service.snapshot.value.phase)
    }

    @Test
    fun shouldSendNothing_whenTheCallerLeavesBeforeTheApprovalIsSigned() = runTest {
        val harness = Harness(this, Accounts(signingDelayMs = 10))
        act { harness.service.connect(uri) }
        harness.listener!!.onBinary(appFrames[0])
        runCurrent()
        val approval = backgroundScope.launch { harness.service.approveSession(ledger.accountAddress) }
        runCurrent()
        approval.cancel()
        advanceTimeBy(20)
        runCurrent()
        assertEquals(0, harness.accounts.signatures)
        assertTrue(harness.socket.sent.isEmpty())
        assertEquals(IrohaConnectPhase.SESSION_APPROVAL, harness.service.snapshot.value.phase)
        act { harness.service.approveSession(ledger.accountAddress) }
        assertEquals(IrohaConnectPhase.CONNECTED, harness.service.snapshot.value.phase)
    }

    @Test
    fun shouldKeepTheSessionWaiting_whenSigningTheApprovalFails() = runTest {
        val harness = Harness(this, Accounts(IrohaConnectActionError.WALLET_LOCKED))
        act { harness.service.connect(uri) }
        harness.listener!!.onBinary(appFrames[0])
        runCurrent()
        try {
            act { harness.service.approveSession(ledger.accountAddress) }
            fail("a locked wallet must not approve")
        } catch (error: IrohaConnectActionException) {
            assertEquals(IrohaConnectActionError.WALLET_LOCKED, error.error)
        }
        assertEquals(IrohaConnectPhase.SESSION_APPROVAL, harness.service.snapshot.value.phase)
        assertTrue(harness.socket.sent.isEmpty())
        try {
            act { harness.service.approveSession("someone else") }
            fail("only a listed account can be connected")
        } catch (error: IrohaConnectActionException) {
            assertEquals(IrohaConnectActionError.ACCOUNT_UNAVAILABLE, error.error)
        }
    }

    @Test
    fun shouldSendTheDappNothing_whenSigningFailsWithATextThatNamesANodeOrAFile() = runTest {
        val harness = Harness(this)
        connected(harness)
        harness.listener!!.onBinary(appFrames[1])
        runCurrent()
        val sentBefore = harness.socket.sent.size
        val leak = IllegalStateException("https://node.private.example/key/s3cr3t (10.1.2.3) /data/user/0/wallet.db")
        harness.accounts.signingError = leak
        try {
            act { harness.service.approveRequest("request") }
            fail("a failed signature must be reported to the user")
        } catch (error: IllegalStateException) {
            assertEquals(leak.message, error.message)
        }
        assertEquals(sentBefore, harness.socket.sent.size)
        assertEquals(IrohaConnectPhase.REQUEST_APPROVAL, harness.service.snapshot.value.phase)
    }

    @Test
    fun shouldShowOnlySafeDappOrigins() {
        assertEquals("https://hanami.example/market", IrohaConnectService.normalizeAppUrl("https://hanami.example/market"))
        assertEquals("http://localhost:8080/", IrohaConnectService.normalizeAppUrl("http://localhost:8080/"))
        listOf(null, "http://example.org", "https://user:pw@example.org", "javascript:alert(1)", "not a url", "file:///etc").forEach {
            assertNull(it, IrohaConnectService.normalizeAppUrl(it))
        }
        assertEquals("0e", IrohaConnectEncoding.hex(byteArrayOf(14)))
    }
}
