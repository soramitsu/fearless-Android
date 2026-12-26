package jp.co.soramitsu.app.root.presentation

import jp.co.soramitsu.common.compose.theme.fw.TransferSealOverlayHost
import android.annotation.SuppressLint
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.animation.Animation
import android.view.animation.TranslateAnimation
import android.widget.TextView
import androidx.activity.viewModels
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import dagger.hilt.android.AndroidEntryPoint
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import jp.co.soramitsu.app.R
import jp.co.soramitsu.app.root.domain.InitializationStep
import jp.co.soramitsu.app.root.domain.WalletStartupSession
import jp.co.soramitsu.app.root.navigation.Navigator
import jp.co.soramitsu.app.root.presentation.launch.LaunchIgniteHost
import jp.co.soramitsu.common.openPlayMarketPage
import jp.co.soramitsu.common.base.BaseActivity
import jp.co.soramitsu.common.data.storage.encrypt.WalletSecureStorageHealth
import jp.co.soramitsu.common.submission.messageObserver
import jp.co.soramitsu.common.utils.EventObserver
import jp.co.soramitsu.common.utils.observe
import jp.co.soramitsu.common.utils.showToast
import jp.co.soramitsu.common.utils.updatePadding
import jp.co.soramitsu.common.view.hideOtherAppsOverlays
import jp.co.soramitsu.runtime.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@AndroidEntryPoint
class WalletRootActivity : BaseActivity<RootViewModel>(), LifecycleEventObserver {

    companion object {
        private const val ANIM_DURATION = 150L
        private const val ANIM_START_POSITION = 100f
        private const val NETWORK_PROBE_TIMEOUT_MILLIS = 1_000
    }

    @Inject
    lateinit var navigator: Navigator

    override val viewModel: RootViewModel by viewModels()
    private var animation: Animation? = null
    private var contentInitializationAllowed = false
    private var processLifecycleObserverRegistered = false
    private var navigatorAttached = false
    private var secureStorageRedirectHostStarted = false
    private var registeredConnectivityManager: ConnectivityManager? = null
    private var registeredNetworkCallback:
        ConnectivityManager.NetworkCallback? = null
    private val secureStorageRestartRedirector =
        WalletSecureStorageRestartRedirector(
            addRestartRequiredListener =
            WalletSecureStorageHealth::addProcessRestartRequiredListener,
            postToMain = { action -> runOnUiThread(action) },
            canRedirectNow = {
                contentInitializationAllowed &&
                    secureStorageRedirectHostStarted &&
                    !isFinishing &&
                    !isDestroyed
            },
            redirectToStartup = {
                contentInitializationAllowed = false
                onContentInitializationBlocked()
            }
        )

    private val rootNetworkBar: TextView by lazy { findViewById(R.id.rootNetworkBar) }

    override fun canInitializeContent(): Boolean {
        return WalletStartupSession.isReady().also { allowed ->
            contentInitializationAllowed = allowed
        }
    }

    override fun onContentInitializationBlocked() {
        val startupIntent = intent.toWalletInternalHandoff(
            context = this,
            target = WalletStartupActivity::class.java
        )
        startActivity(startupIntent)
        finish()
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        if (!contentInitializationAllowed) return

        super.onRestoreInstanceState(savedInstanceState)

        viewModel.restoredAfterConfigChange()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // super.onCreate() creates the NavHost graph, which handles
        // getIntent() as a deep link. Keep only the allowlisted entry data so
        // no extra or URI can open a destination past splash and the PIN.
        setIntent(
            intent.toWalletInternalHandoff(
                context = this,
                target = WalletRootActivity::class.java
            ).apply {
                // A restored host's TON Connect link was handled by the process that first showed it. Handing it
                // on again (here, or to the startup gate after process death) would ask to approve a connection
                // the dApp has stopped waiting for.
                if (savedInstanceState != null && carriesTonConnectLink()) {
                    action = Intent.ACTION_MAIN
                    data = null
                }
            }
        )
        super.onCreate(savedInstanceState)
        window.hideOtherAppsOverlays()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Opening over the startup gate's identical launch art is a cut (the gate also asks for none below 34).
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        }
        if (!contentInitializationAllowed) return

        secureStorageRestartRedirector.register()
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        processLifecycleObserverRegistered = true

        navigator.attach(navController, this)
        navigatorAttached = true

        // The cold-start Ignite clip and the unlock landing only cover and reveal what the host shows.
        val mainView = findViewById<View>(R.id.mainView)
        val hostFragments = (supportFragmentManager.findFragmentById(R.id.navHost) as? NavHostFragment)?.childFragmentManager
        hostFragments?.let(LaunchIgniteHost::reportScreens)
        LaunchIgniteHost.landAfterUnlock(this, navController, hostFragments, mainView)
        LaunchIgniteHost.attachIfColdStart(this, mainView)
        // The seal over the screen for confirmations whose own progress is a spinner (brand kit SPEC v4 part 3).
        TransferSealOverlayHost.install(this)
        window.setBackgroundDrawableResource(jp.co.soramitsu.common.R.color.fw_bg_base)

        rootNetworkBar.setOnApplyWindowInsetsListener { view, insets ->
            view.updatePadding(
                top = WindowInsetsCompat.toWindowInsetsCompat(insets, view)
                    .getInsets(WindowInsetsCompat.Type.systemBars()).top
            )

            insets
        }

        intent?.let(::processIntent)

        subscribeNetworkStatus()
    }

    override fun onStart() {
        super.onStart()
        secureStorageRedirectHostStarted = true
        secureStorageRestartRedirector.onHostStarted()
    }

    override fun onPause() {
        if (navigatorAttached) navigator.revokeSavedEndpointAccess()
        super.onPause()
    }

    override fun onStop() {
        if (navigatorAttached) navigator.revokeSavedEndpointAccess()
        secureStorageRedirectHostStarted = false
        super.onStop()
    }

    private fun subscribeNetworkStatus() {
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                viewModel.onNetworkAvailable()
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                viewModel.onConnectionLost()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                super.onCapabilitiesChanged(network, networkCapabilities)
                val hasInternetCapability =
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                if (hasInternetCapability) {
                    viewModel.onNetworkAvailable()
                } else {
                    viewModel.onConnectionLost()
                }
            }
        }

        val networkRequest = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()

        val connectivityManager =
            getSystemService(ConnectivityManager::class.java) as ConnectivityManager
        connectivityManager.registerNetworkCallback(networkRequest, networkCallback)
        registeredConnectivityManager = connectivityManager
        registeredNetworkCallback = networkCallback

        lifecycleScope.launch {
            while (isActive) {
                delay(5_000)
                val isConnected = checkNetworkStatus(connectivityManager)
                val canReachChains = isConnected || hasInternetAccess()
                withContext(Dispatchers.Main) {
                    if (canReachChains) {
                        viewModel.onNetworkAvailable()
                    } else {
                        viewModel.onConnectionLost()
                    }
                }
            }
        }
    }

    private suspend fun hasInternetAccess(): Boolean {
        return withContext(Dispatchers.IO) {
            var urlConnection: HttpURLConnection? = null
            try {
                val url = URL(BuildConfig.CHAINS_URL)
                urlConnection = url.openConnection() as HttpURLConnection
                urlConnection.connectTimeout = NETWORK_PROBE_TIMEOUT_MILLIS
                urlConnection.readTimeout = NETWORK_PROBE_TIMEOUT_MILLIS
                urlConnection.useCaches = false
                urlConnection.connect()
                urlConnection.responseCode == HttpURLConnection.HTTP_OK
            } catch (e: IOException) {
                false
            } finally {
                urlConnection?.disconnect()
            }
        }
    }

    private fun checkNetworkStatus(connectivityManager: ConnectivityManager): Boolean {
        val activeNetwork = connectivityManager.activeNetwork
        val networkCapabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
        return networkCapabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    override fun onDestroy() {
        secureStorageRedirectHostStarted = false
        secureStorageRestartRedirector.unregister()
        animation?.cancel()
        animation = null

        if (processLifecycleObserverRegistered) {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(this)
            processLifecycleObserverRegistered = false
        }
        unregisterNetworkCallback()
        if (navigatorAttached) {
            navigator.detach(this)
            navigatorAttached = false
        }

        super.onDestroy()
    }

    private fun unregisterNetworkCallback() {
        val connectivityManager = registeredConnectivityManager
        val networkCallback = registeredNetworkCallback
        registeredConnectivityManager = null
        registeredNetworkCallback = null

        if (connectivityManager == null || networkCallback == null) return

        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (failure: IllegalArgumentException) {
            Timber.w(
                failure,
                "Network callback was already unregistered during teardown"
            )
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            super.dispatchKeyEvent(event)
        } catch (e: IllegalStateException) {
            if (e.isFocusSearchFailure()) {
                Timber.w(e, "Ignored key event because focus target could not take focus")
                false
            } else {
                throw e
            }
        }
    }

    override fun layoutResource(): Int {
        return R.layout.activity_root
    }

    override fun onNewIntent(intent: Intent) {
        // Listeners, the retained Intent and the restart redirect only ever
        // see the allowlisted entry data, exactly as in onCreate().
        val entryIntent = intent.toWalletInternalHandoff(
            context = this,
            target = WalletRootActivity::class.java
        )
        super.onNewIntent(entryIntent)
        // Keep the Activity's retained Intent aligned with the newest handoff.
        // If secure storage is invalidated later, the restart redirect must
        // forward this payload instead of replaying the original launch Intent.
        setIntent(entryIntent)
        if (!contentInitializationAllowed) return
        if (!WalletStartupSession.isReady()) {
            contentInitializationAllowed = false
            onContentInitializationBlocked()
            return
        }

        processIntent(entryIntent)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun initViews() {
        findViewById<View>(R.id.root_touch_interceptor).setOnTouchListener { v, event ->
            viewModel.onUserInteractedWithApp()
            false
        }
    }

    // Observe process visibility directly. Reflecting over this activity and its base
    // classes on the main thread can delay the first frame on a cold start.
    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        when (event) {
            Lifecycle.Event.ON_STOP -> viewModel.noticeInBackground()
            Lifecycle.Event.ON_START -> viewModel.noticeInForeground()
            else -> Unit
        }
    }

    override fun subscribe(viewModel: RootViewModel) {
        viewModel.showConnectingBar.observe(lifecycleScope) { show ->
            when {
                show -> showBadConnectionView()
                else -> hideBadConnectionView()
            }
        }

        viewModel.messageLiveData.observe(this, messageObserver(lifecycle) { showToast(it) })

        viewModel.showUnsupportedAppVersionAlert.observe(
            this,
            EventObserver {
                showUnsupportedAppVersionAlert()
            }
        )
        viewModel.openPlayMarket.observe(
            this,
            EventObserver {
                openPlayMarketPage()
            }
        )
        viewModel.closeApp.observe(
            this,
            EventObserver {
                finish()
            }
        )
        viewModel.showNoInternetConnectionAlert.observe(
            this,
            EventObserver {
                showNoInternetConnectionAlert(it)
            }
        )
    }

    private fun showUnsupportedAppVersionAlert() {
        createStartupVersionAlert(this, viewModel::updateAppClicked).show()
    }

    private fun showNoInternetConnectionAlert(initializationStep: InitializationStep) {
        createStartupConnectionAlert(this, initializationStep, viewModel::retryLoadConfigClicked).show()
    }

    private fun showBadConnectionView() {
        animation?.cancel()
        val errorColor = getColor(R.color.colorAccent)
        findViewById<TextView>(R.id.rootNetworkBar).apply {
            setText(R.string.network_status_connecting)
            setBackgroundColor(errorColor)
        }
        if (rootNetworkBar.isVisible) {
            return
        }

        animation = TranslateAnimation(0f, 0f, -ANIM_START_POSITION, 0f).apply {
            duration = ANIM_DURATION
            findViewById<TextView>(R.id.rootNetworkBar).startAnimation(this)
        }
        rootNetworkBar.isVisible = true
    }

    private fun hideBadConnectionView() {
        animation?.cancel()
        if (!rootNetworkBar.isVisible) {
            return
        }

        val successColor = getColor(R.color.green)
        rootNetworkBar.setText(R.string.network_status_connected)
        rootNetworkBar.setBackgroundColor(successColor)
        animation = TranslateAnimation(0f, 0f, 0f, -ANIM_START_POSITION).apply {
            duration = ANIM_DURATION
            startOffset = 500
            setAnimationListener(object : Animation.AnimationListener {
                override fun onAnimationRepeat(p0: Animation?) {
                }

                override fun onAnimationEnd(ended: Animation?) {
                    if (this@WalletRootActivity.animation === ended && !viewModel.showConnectingBar.value) {
                        findViewById<TextView>(R.id.rootNetworkBar).isVisible = false
                    }
                }

                override fun onAnimationStart(p0: Animation?) {
                }
            })
            rootNetworkBar.startAnimation(this)
        }
    }

    override fun changeLanguage() {
        viewModel.noticeLanguageLanguage()

        recreate()
    }

    private fun processIntent(intent: Intent) {
        val uri = intent.data?.toString()

        uri?.let { viewModel.externalUrlOpened(uri) }
    }

    private val navController: NavController by lazy {
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.navHost) as NavHostFragment

        navHostFragment.navController
    }
}
