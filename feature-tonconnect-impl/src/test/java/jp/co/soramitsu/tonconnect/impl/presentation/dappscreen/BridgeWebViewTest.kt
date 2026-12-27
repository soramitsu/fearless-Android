package jp.co.soramitsu.tonconnect.impl.presentation.dappscreen

import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import androidx.activity.ComponentActivity
import io.mockk.mockk
import jp.co.soramitsu.tonconnect.api.model.BridgeError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class BridgeWebViewTest {
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var view: BridgeWebView
    private val bridge = RecordingBridge()

    @Before
    fun attachBridge() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        view = BridgeWebView(controller.get())
        controller.get().setContentView(view)
        view.jsBridge = bridge
        view.trustedOrigin = "https://dapp.example"
        loadPage("https://dapp.example/swap")
    }

    @After
    fun destroyBridge() {
        view.destroy()
        controller.pause().stop().destroy()
    }

    @Test
    fun trustedInvocationReturnsResponseWithRequestIdAndPageToken() {
        val token = bridge.tokens.last()
        view.postMessage(invocation("send", token).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("send" to """["argument"]"""), bridge.calls)
        val script = shadowOf(view).lastEvaluatedJavascript
        assertTrue(script.contains("fulfilled"))
        assertTrue(script.contains("request-1"))
        assertTrue(script.contains(token))
    }

    @Test
    fun onlyTheMessagePortIsExposedAndQueuedMessagesCannotOutliveTheView() {
        assertNull(shadowOf(view).getJavascriptInterface("AndroidWebViewBridge"))
        val port = shadowOf(view).getJavascriptInterface("ReactNativeWebView") as BridgeWebView.MessagePort
        val message = invocation("send", bridge.tokens.last()).toString()
        Thread { port.postMessage(message) }.apply { start() }.join()
        view.destroy()
        port.postMessage(message)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bridge.calls.isEmpty())
        assertNull(view.jsBridge)
        assertNull(view.trustedOrigin)
        assertNull(view.parent)
    }

    @Test
    fun rendererLossReleasesTheBridgeOnceWithoutNavigationOrReplayingTheRequest() {
        val client = shadowOf(view).webViewClient
        val oldUrl = shadowOf(view).lastLoadedUrl
        val script = shadowOf(view).lastEvaluatedJavascript
        var losses = 0
        view.addCallback(object : WebViewFixed.Callback() {
            override fun onRendererGone(view: WebViewFixed) {
                losses++
            }
        })
        val pending = CompletableDeferred<Unit>()
        bridge.pending = pending
        view.postMessage(invocation("send", bridge.tokens.last()).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, bridge.calls.size)
        assertTrue(client.onRenderProcessGone(view, mockk<RenderProcessGoneDetail>()))
        assertTrue(client.onRenderProcessGone(view, mockk<RenderProcessGoneDetail>()))
        view.destroy()
        pending.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bridge.finishedWaiting)
        assertEquals(1, bridge.calls.size)
        assertEquals(1, losses)
        assertTrue(shadowOf(view).wasDestroyCalled())
        assertNull(view.parent)
        assertEquals(script, shadowOf(view).lastEvaluatedJavascript)
        assertEquals(oldUrl, shadowOf(view).lastLoadedUrl)
    }

    @Test
    fun nativeReviewPausesOnlyItsPageAndKeepsTheBridgeAndScriptQueue() = runBlocking {
        val token = bridge.tokens.single()
        val original = shadowOf(view).lastLoadedUrl
        assertFalse(shadowOf(view).wasOnPauseCalled())
        val result = view.withNativeReview {
            assertTrue(shadowOf(view).wasOnPauseCalled())
            view.withNativeReview { view.executeJS("window.reviewPending = true") }
            assertEquals("window.reviewPending = true", shadowOf(view).lastEvaluatedJavascript)
            assertFalse(shadowOf(view).wasOnResumeCalled())
            "accepted"
        }
        assertEquals("accepted", result)
        assertTrue(shadowOf(view).wasOnResumeCalled())
        assertEquals(original, shadowOf(view).lastLoadedUrl)
        assertEquals(listOf(token), bridge.tokens)
        view.postMessage(invocation("send", token).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, bridge.calls.size)
        assertTrue(shadowOf(view).lastEvaluatedJavascript.contains("fulfilled"))
    }

    @Test
    fun cancelledReviewWaitsForTheHostBeforeResuming() = runBlocking {
        val failure = runCatching {
            view.withNativeReview<Unit> {
                view.setHostResumed(false)
                throw CancellationException()
            }
        }
        assertTrue(failure.exceptionOrNull() is CancellationException)
        assertTrue(shadowOf(view).wasOnPauseCalled())
        assertFalse(shadowOf(view).wasOnResumeCalled())
        view.setHostResumed(true)
        assertTrue(shadowOf(view).wasOnResumeCalled())
    }

    @Test
    fun releasedPageIsNeverResumedAfterReview() = runBlocking {
        view.withNativeReview { view.destroy() }
        view.setHostResumed(true)
        assertTrue(shadowOf(view).wasOnPauseCalled())
        assertFalse(shadowOf(view).wasOnResumeCalled())
        assertTrue(shadowOf(view).wasDestroyCalled())
    }

    @Test
    fun navigationDuringReviewInvalidatesOnlyTheOldDocument() = runBlocking {
        val oldToken = bridge.tokens.single()
        view.withNativeReview { loadPage("https://dapp.example/next") }
        assertTrue(shadowOf(view).wasOnResumeCalled())
        assertEquals(2, bridge.tokens.size)
        view.withNativeReview {
            view.postMessage(invocation("send", oldToken).toString())
            view.postMessage(invocation("send", bridge.tokens.last()).toString())
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, bridge.calls.size)
    }

    @Test
    fun malformedWrongTokenAndNonInvocationMessagesAreIgnored() {
        view.postMessage("not-json")
        view.postMessage(invocation("send", "wrong-token").toString())
        view.postMessage(invocation("send", bridge.tokens.last()).put("type", "event").toString())
        view.postMessage(JSONObject().put("token", bridge.tokens.last()).put("type", "invokeRnFunc").toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bridge.calls.isEmpty())
    }

    @Test
    fun navigationInvalidatesTokensAndForeignPagesReceiveNoBridge() {
        val original = bridge.tokens.last()
        loadPage("https://evil.example")
        view.postMessage(invocation("send", original).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, bridge.tokens.size)
        assertTrue(bridge.calls.isEmpty())
        loadPage("https://dapp.example/next")
        val fresh = bridge.tokens.last()
        assertNotEquals(original, fresh)
        view.postMessage(invocation("send", original).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(bridge.calls.isEmpty())
        view.postMessage(invocation("send", fresh).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, bridge.calls.size)
    }

    @Test
    fun bridgeFailureReturnsRejectionAndNullResultProducesNoResponse() {
        view.postMessage(invocation("fail", bridge.tokens.last()).toString())
        shadowOf(Looper.getMainLooper()).idle()
        val rejection = shadowOf(view).lastEvaluatedJavascript
        assertTrue(rejection.contains("rejected"))
        assertTrue(rejection.contains("unknown client error"))
        assertFalse(rejection.contains("denied"))
        view.postMessage(invocation("unknown", bridge.tokens.last()).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(rejection, shadowOf(view).lastEvaluatedJavascript)
        view.jsBridge = null
        view.postMessage(invocation("send", bridge.tokens.last()).toString())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("fail", "unknown"), bridge.calls.map { it.first })
    }

    @Test
    fun aFailureThatNamesTheNodeItsKeyAnAddressOrAFileReachesNoPage() {
        val localized = object : IOException("node") {
            override fun getLocalizedMessage() = LEAK
        }
        // The connect call wraps its cause, whose text then becomes the wrapper's own message.
        listOf(IOException(LEAK), IllegalStateException(IOException(LEAK)), localized).forEach { failure ->
            val reply = replyTo(failure)
            assertTrue(reply.contains("rejected"))
            assertTrue(reply.contains("unknown client error"))
            LEAKED_PARTS.forEach { part -> assertFalse("the page was told $part", reply.contains(part)) }
            assertFalse(reply.contains("Exception"))
        }
    }

    @Test
    fun aStandardErrorKeepsItsOwnText() {
        BridgeError.entries.forEach { error ->
            assertTrue(replyTo(BridgeError.Exception(error)).contains("\"data\":\"${error.message}\""))
        }
    }

    private fun replyTo(failure: Throwable): String {
        val fail: () -> Nothing = { throw failure }
        view.jsBridge = DAppBridge(
            deviceInfo = "fixture-device",
            send = { fail() },
            connect = { _, _ -> fail() },
            restoreConnection = { fail() },
            disconnect = { fail() },
            tonapiFetch = { _, _ -> fail() }
        )
        loadPage("https://dapp.example/swap")
        val token = checkNotNull(PAGE_TOKEN.find(shadowOf(view).lastEvaluatedJavascript)).groupValues[1]
        view.postMessage(invocation("restoreConnection", token).toString())
        shadowOf(Looper.getMainLooper()).idle()
        return shadowOf(view).lastEvaluatedJavascript
    }

    private fun loadPage(url: String) {
        view.loadUrl(url)
        shadowOf(view).webViewClient.onPageStarted(view, url, null)
    }

    private fun invocation(name: String, token: String) =
        FunctionInvokeBridgeMessage(name, JSONArray().put("argument"), "request-1").createJSON()
            .put("type", BridgeMessage.Type.InvokeRnFunc.value)
            .put(JsBridge.TOKEN_KEY, token)

    private class RecordingBridge : JsBridge("fixture") {
        override val availableFunctions = arrayOf("send", "fail")
        var pending: CompletableDeferred<Unit>? = null
        var finishedWaiting = false
        val tokens = mutableListOf<String>()
        val calls = mutableListOf<Pair<String, String>>()

        override suspend fun invokeFunction(name: String, args: JSONArray): Any? {
            calls += name to args.toString()
            try {
                pending?.await()
            } finally {
                finishedWaiting = true
            }
            return when (name) {
                "send" -> """{"ok":true}"""
                "fail" -> error("denied")
                else -> null
            }
        }

        override fun jsInjection(token: String): String {
            tokens += token
            return "installBridge('" + token + "')"
        }
    }

    private companion object {
        const val LEAK = "Failed to connect to wss://node.private.example:9944/key/s3cr3t (10.1.2.3) from /data/user/0/wallet.db"
        val LEAKED_PARTS = listOf("node.private.example", "s3cr3t", "10.1.2.3", "wallet.db")
        val PAGE_TOKEN = Regex("const token = '([^']+)'")
    }
}
