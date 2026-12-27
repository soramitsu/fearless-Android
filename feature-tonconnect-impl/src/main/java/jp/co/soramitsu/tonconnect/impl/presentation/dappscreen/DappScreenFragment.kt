package jp.co.soramitsu.tonconnect.impl.presentation.dappscreen

import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.os.bundleOf
import androidx.fragment.app.viewModels
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import jp.co.soramitsu.common.R
import jp.co.soramitsu.common.base.BaseComposeBottomSheetDialogFragment
import jp.co.soramitsu.common.compose.component.BottomSheetScreen
import jp.co.soramitsu.common.compose.component.MarginVertical
import jp.co.soramitsu.common.compose.component.ProgressDialog
import jp.co.soramitsu.common.compose.component.Toolbar
import jp.co.soramitsu.common.compose.component.ToolbarViewState
import jp.co.soramitsu.common.compose.theme.FearlessAppTheme
import jp.co.soramitsu.tonconnect.api.model.DappModel
import jp.co.soramitsu.tonconnect.api.model.JsonBuilder
import jp.co.soramitsu.tonconnect.api.model.TonConnectUrlValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import javax.inject.Inject
import javax.inject.Named

@AndroidEntryPoint
class DappScreenFragment : BaseComposeBottomSheetDialogFragment<DappScreenViewModel>() {

    override val viewModel: DappScreenViewModel by viewModels()

    @Inject
    @Named("tonApiHttpClient")
    @Suppress("LateinitUsage")
    lateinit var tonApiHttpClient: OkHttpClient

    private var webView: BridgeWebView? = null
    private var isLoading = false
    private var allowedOrigin: String? = null

    private val webViewCallback = object : WebViewFixed.Callback() {
        override fun onRendererGone(view: WebViewFixed) {
            if (view !== webView) return
            webView = null
            allowedOrigin = null
            if (isAdded) {
                showMessage(getString(R.string.common_error_general_message))
                dismissAllowingStateLoss()
            }
        }

        override fun shouldOverrideUrlLoading(request: WebResourceRequest): Boolean {
            val trustedOrigin = allowedOrigin ?: return true
            return !TonConnectUrlValidator.isSameOrigin(request.url.toString(), trustedOrigin)
        }

        override fun onPageStarted(url: String, favicon: Bitmap?) {
            super.onPageStarted(url, favicon)
            isLoading = true
        }

        override fun onPageFinished(url: String) {
            super.onPageFinished(url)
            isLoading = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, R.style.CustomBottomSheetDialogTheme)
    }

    override fun onPause() {
        webView?.setHostResumed(false)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.setHostResumed(true)
    }

    @Composable
    override fun Content(padding: PaddingValues) {
        val state by viewModel.state.collectAsStateWithLifecycle()

        // Same as the toolbar icon: back through the page history, then out of the sheet.
        BackHandler(onBack = ::back)

        FearlessAppTheme {
            BottomSheetScreen {
                Toolbar(
                    state = ToolbarViewState(state.name.orEmpty(), R.drawable.ic_close),
                    onNavigationClick = ::back
                )
                MarginVertical(margin = 8.dp)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    AndroidView(
                        factory = { context ->
                            val createdWebView = BridgeWebView(context).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            }
                            webView = createdWebView
                            webViewSetup(createdWebView, state)
                            createdWebView
                        },
                        onRelease = { released ->
                            if (webView === released) {
                                webView = null
                                allowedOrigin = null
                            }
                            released.destroy()
                        },
                        update = {}
                    )

                    if (isLoading) {
                        ProgressDialog()
                    }
                }
            }
        }
    }

    private fun webViewSetup(webView: BridgeWebView, state: DappModel) {
        webView.settings.useWideViewPort = true
        webView.settings.loadWithOverviewMode = true

        webView.addCallback(webViewCallback)

        val initialUrl = state.url?.let {
            runCatching { TonConnectUrlValidator.normalizeDappUrl(it) }.getOrNull()
        } ?: return
        val trustedOrigin = TonConnectUrlValidator.origin(initialUrl)
        allowedOrigin = trustedOrigin
        webView.trustedOrigin = trustedOrigin

        val appVersionName = requireContext()
            .packageManager
            .getPackageInfo(requireContext().packageName, 0)
            .versionName
            .orEmpty()

        @Suppress("MagicNumber")
        val tonContractMaxMessages = 4 // for wallet v3 and v4

        // Bridge calls run on the main thread; each names the main frame's current page.
        webView.jsBridge = DAppBridge(
            deviceInfo = JsonBuilder.device(tonContractMaxMessages, appVersionName).toString(),
            send = { array -> viewModel.send(array, webView.url, webView::withNativeReview) },
            connect = { version, request ->
                viewModel.connect(version, request, webView.url, webView::withNativeReview)
            },
            restoreConnection = { viewModel.restoreConnection(webView.url) },
            disconnect = { viewModel.disconnect(webView.url) },
            tonapiFetch = { url, options ->
                val method = if (options.isBlank()) {
                    "GET"
                } else {
                    JSONObject(options).optString("method", "GET")
                }.uppercase(Locale.ROOT)
                require(method == "GET") { "Only GET method is supported" }

                withContext(Dispatchers.IO) {
                    val request = Request.Builder()
                        .url(url)
                        .get()
                        .build()
                    tonApiHttpClient.newCall(request).execute()
                }
            },
        )

        webView.loadUrl(initialUrl)
    }

    private fun back() {
        val currentWebView = webView
        if (currentWebView?.canGoBack() == true) {
            currentWebView.goBack()
        } else {
            dismiss()
        }
    }

    companion object {
        const val PAYLOAD_DAPP_KEY = "payload_dapp_key"

        fun getBundle(dapp: DappModel) = bundleOf(PAYLOAD_DAPP_KEY to dapp)
    }
}
