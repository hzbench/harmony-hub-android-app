package com.harmonyhub.remote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.webkit.ConsoleMessage
import android.webkit.RenderProcessGoneDetail
import android.os.SystemClock
import android.graphics.Bitmap
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import java.net.Inet4Address
import java.net.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Minimal WebView wrapper around the harmony-hub-control local web UI.
 *
 * The remote UI is served live by the hub and loaded here completely
 * unmodified: the daily-use screens at http://<hub-ip>:8080/go/ (go.html,
 * go.js, go.css), which link into the original pages at the root for pairing,
 * device setup and settings. This wrapper adds exactly one native capability
 * on top of it: hardware volume-key capture while this screen is in the
 * foreground, forwarded into the page's own command pipeline via its volume
 * hooks (see [VolumeKeys]). See PLAN.md's "Spec: minimal WebView wrapper with
 * volume-key control" for the full design.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var prefs: SharedPreferences
    private lateinit var errorState: View
    private lateinit var errorMessage: TextView
    private lateinit var errorRetry: Button
    private lateinit var loadingState: View
    private lateinit var loadingMessage: TextView
    // The page that is loading failed. onPageFinished also fires for Android's own
    // error page, and for an HTTP error the error callback comes *before*
    // onPageStarted, so a failure is only forgotten when a different page starts
    // or when we start a load ourselves.
    private var loadFailed = false
    private var failedUrl: String? = null

    // Gives up on a load the hub doesn't answer and tries again, while this screen is in front.
    private val watchdog: LoadWatchdog = LoadWatchdog(
        handlerTimer(),
        onTimeout = { answered -> loadTimedOut(answered) },
        onRetry = { prefs.getString(KEY_HUB_URL, null)?.let { load(it, quiet = true) } }
    )

    // Keeps the screen on while a remote is shown and in use.
    private val screenOn = ScreenOn(handlerTimer()) { keepOn ->
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // Volume keys go to the page; to the phone's own volume when the page has no target for them.
    private val volumeKeys = VolumeKeys(
        page = { script, reply -> webView.evaluateJavascript(script) { reply(it) } },
        phone = ::stepPhoneVolume
    )

    private fun handlerTimer() = object : LoadWatchdog.Timer {
        private val handler = Handler(Looper.getMainLooper())
        override fun start(delayMs: Long, action: () -> Unit) {
            cancel()
            handler.postDelayed(action, delayMs)
        }
        override fun cancel() = handler.removeCallbacksAndMessages(null)
    }

    // Android 13+ asks before an app may show notifications; the lock-screen buttons are one.
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) LockScreen.update(this, RunningActivity.parse(prefs.getString(LockScreen.KEY_RUNNING, null)))
        }

    private val updateCheck = java.util.concurrent.Executors.newSingleThreadExecutor()

    // The page's file input (Setup > Software update) asks for a file; WebView does nothing
    // unless the app answers. At most one request is open; its callback must be answered once.
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooser =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = if (result.resultCode == Activity.RESULT_OK) {
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            } else null
            fileCallback?.onReceiveValue(uris)
            fileCallback = null
        }

    // The WebView only learns about connectivity changes if the app tells it (and Chromium can
    // only watch them itself with ACCESS_NETWORK_STATE). Registered while this screen is in front.
    private val networkTracker = NetworkTracker()
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            DebugLog.log("net", "available: $network")
            if (networkTracker.available(network)) runOnUiThread { networkChanged(true) }
        }

        override fun onLost(network: Network) {
            DebugLog.log("net", "lost: $network")
            if (networkTracker.lost(network)) runOnUiThread { networkChanged(false) }
        }

        // "validated" is Android's own verdict that the network reaches the internet; a Wi-Fi
        // that says false (or a VPN in the way) explains a hub that can't be reached.
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (!DebugLog.enabled) return
            val transports = listOf("wifi" to NetworkCapabilities.TRANSPORT_WIFI, "cellular" to NetworkCapabilities.TRANSPORT_CELLULAR,
                "vpn" to NetworkCapabilities.TRANSPORT_VPN, "ethernet" to NetworkCapabilities.TRANSPORT_ETHERNET)
                .filter { caps.hasTransport(it.second) }.joinToString("+") { it.first }
            DebugLog.log("net", "$network is $transports, validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}, " +
                "metered=${!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}")
        }
    }

    private fun networkChanged(online: Boolean) {
        DebugLog.log("net", "network ${if (online) "came back" else "gone"}; told the page")
        webView.setNetworkAvailable(online)
        // Same hook as the toolbar icon: re-check the hub now instead of at the page's next timer.
        if (online) webView.evaluateJavascript("window.harmonyCheckConnection && window.harmonyCheckConnection()", null)
    }

    override fun onStart() {
        super.onStart()
        DebugLog.log("app", "screen in front")
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(networkCallback)
        watchdog.foreground()
        screenOn.foreground()
    }

    // A key let go while something else has focus is never reported here, so end holds now.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) volumeKeys.releaseAll()
    }

    override fun onPause() {
        volumeKeys.releaseAll()
        super.onPause()
    }

    override fun onStop() {
        DebugLog.log("app", "screen left")
        watchdog.background()
        screenOn.background()
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkCallback)
        networkTracker.reset()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.init(this)
        DebugLog.log("app", "opened")
        setContentView(R.layout.activity_main)
        keepClearOfSystemBars()

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        setSupportActionBar(findViewById<Toolbar>(R.id.toolbar))
        showHubTitle()
        webView = findViewById(R.id.webView)
        errorState = findViewById(R.id.errorState)
        errorMessage = findViewById(R.id.errorMessage)
        errorRetry = findViewById(R.id.errorRetry)
        loadingState = findViewById(R.id.loadingState)
        loadingMessage = findViewById(R.id.loadingMessage)
        errorRetry.setOnClickListener { retryLoad() }
        findViewById<Button>(R.id.errorChangeAddress).setOnClickListener {
            promptForHubAddress(prefs.getString(KEY_HUB_URL, null))
        }
        configureWebView(webView)

        onBackPressedDispatcher.addCallback(this) {
            // The page gets first say: its editor closes a sheet or asks before
            // discarding unsaved changes. Only when it didn't handle Back do we
            // navigate back (or leave the app).
            webView.evaluateJavascript(
                "window.harmonyHandleBack ? window.harmonyHandleBack() : false"
            ) { handled ->
                if (handled == "true") return@evaluateJavascript
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        }

        val hubUrl = prefs.getString(KEY_HUB_URL, null)
        if (hubUrl.isNullOrBlank()) {
            promptForHubAddress()
        } else {
            load(hubUrl)
        }
        lookForUpdates()
    }

    /** Settings > "when the app opens": a quiet check, at most hourly; a found update is announced, never installed. */
    private fun lookForUpdates() {
        UpdateNotifier.schedule(applicationContext)
        val settings = UpdateSettings(this)
        if (!CheckSchedule.dueOnOpen(settings.checkMode, settings.lastCheckAt, System.currentTimeMillis())) return
        val app = applicationContext
        updateCheck.execute {
            try {
                UpdateNotifier.announce(app, Updates.check(app))
            } catch (e: RuntimeException) {
                // A failed look must never take the remote down with it.
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        webView.settings.javaScriptEnabled = true
        // app.js uses localStorage for per-viewer conveniences (theme,
        // last controller name) — harmless, reviewed state only.
        webView.settings.domStorageEnabled = true
        // Same-origin first-party cookies only (the pairing cookie). The
        // UI makes no third-party requests during normal remote use.
        CookieManager.getInstance().setAcceptCookie(true)

        // The hub's page tells the app the hub's name so it can head the toolbar.
        webView.addJavascriptInterface(HubBridge(), "HarmonyNative")

        webView.webViewClient = object : WebViewClient() {
            // Default behavior (load everything in this WebView) is
            // correct here: the hub's own UI never links off-hub during
            // normal remote use. The only additions are the error screen's
            // hooks, which look at the page itself and ignore sub-resources.
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (url != failedUrl) loadFailed = false
                screenOn.remoteShown(false)   // a new page says for itself if it is a remote
                screenOn.pageBusy(false)
                DebugLog.log("page", "started ${DebugLog.scrub(url)} (+${sinceLoad()} ms)")
                injectTracer(view)
                checkForAnswer()
            }

            override fun onPageCommitVisible(view: WebView, url: String) = checkForAnswer()

            override fun onReceivedSslError(view: WebView, handler: android.webkit.SslErrorHandler, error: android.net.http.SslError) {
                DebugLog.log("page", "SSL error ${error.primaryError} for ${DebugLog.scrub(error.url)}")
                handler.cancel()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // Without an answer here Android kills the app; with one, the screen can start over.
                DebugLog.log("page", "the web view's process ${if (detail.didCrash()) "crashed" else "was stopped by Android (memory)"}")
                runOnUiThread { recreate() }   // a dead web view cannot be reused
                return true
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                DebugLog.log("page", "ERROR ${if (request.isForMainFrame) "loading the page" else "on a request"} ${request.method} ${DebugLog.scrub(request.url.toString())}: " +
                    "${webErrorName(error.errorCode)} (${error.errorCode}) ${error.description} (+${sinceLoad()} ms)")
                if (request.isForMainFrame) showError(request.url.toString(), getString(R.string.error_unreachable, hubLabel()), retry = true)
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse
            ) {
                val code = errorResponse.statusCode
                DebugLog.log("page", "HTTP $code for ${request.method} ${DebugLog.scrub(request.url.toString())}${if (request.isForMainFrame) " (the page itself)" else ""}")
                if (!request.isForMainFrame) return
                // A hub that predates the new UI has no /go/ page.
                val message = if (code == 404) R.string.error_no_ui else R.string.error_http
                // 503 is the hub saying it is busy, which passes.
                showError(request.url.toString(), getString(message, hubLabel(), code), retry = code == 503)
            }

            override fun onPageFinished(view: WebView, url: String) {
                DebugLog.log("page", "finished ${DebugLog.scrub(url)} (+${sinceLoad()} ms)${if (loadFailed) ", but it had failed" else ""}")
                injectTracer(view)
                // Also called for a load that was cancelled, by a timeout or by a newer load.
                if (!loadFailed) ifNewPage { attempt -> if (watchdog.finished(attempt)) hideError() }
                // Save the pairing cookie to disk so a lock-screen button can use it
                // even after this app's process has been stopped.
                CookieManager.getInstance().flush()
            }
        }

        // Without a WebChromeClient, Android's default is to silently
        // dismiss window.alert()/confirm() as "cancelled" — no dialog at
        // all. app.js relies on confirm() for every destructive action
        // (delete device, delete activity, discard draft, restore
        // backup, reboot), so without this they're all dead buttons here.
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) = checkForAnswer()

            // The page's own console (its errors, and the request tracer's lines), only while logging.
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (DebugLog.enabled) DebugLog.log("console", "${message.messageLevel().name.lowercase()}: ${message.message()} (${message.sourceId().substringAfterLast('/')}:${message.lineNumber()})")
                return true
            }

            override fun onJsAlert(
                view: WebView,
                url: String,
                message: String,
                result: JsResult
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .show()
                return true
            }

            override fun onJsConfirm(
                view: WebView,
                url: String,
                message: String,
                result: JsResult
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setCancelable(false)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                    .show()
                return true
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                if (fileCallback != null) {   // a picker is already open; its result is not this request's
                    callback.onReceiveValue(null)
                    return true
                }
                fileCallback = callback
                // The page asks for .json, which many pickers can't match by type; let the person
                // see every file, and the page checks what it was given.
                val intent = params.createIntent().setType("*/*")
                try {
                    fileChooser.launch(intent)
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null
                    callback.onReceiveValue(null)   // answered, so WebView must not handle it again
                }
                return true
            }
        }
    }

    /** The toolbar shows the hub's name, or its address until the hub has one. */
    private fun showHubTitle() {
        supportActionBar?.title =
            HubAddress.title(prefs.getString(KEY_HUB_NAME, null), prefs.getString(KEY_HUB_URL, null))
    }

    /** Asks once, the first time there is something to show; a "no" is not asked again. */
    private fun askToShowNotifications() {
        if (Build.VERSION.SDK_INT < 33 || LockScreen.canNotify(this) || prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return
        prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Called by the hub's own page (a bridge thread, not the UI thread). */
    private inner class HubBridge {
        /** The activity that is on and its lock-screen buttons, as JSON; empty when none is. */
        @JavascriptInterface
        fun setRunningActivity(json: String) {
            runOnUiThread {
                val running = RunningActivity.parse(json)
                // A cookie set by a request (pairing, say) isn't on disk until flushed, and a
                // button pressed after this process has gone needs it there.
                CookieManager.getInstance().flush()
                LockScreen.update(this@MainActivity, running)
                if (running != null) askToShowNotifications()
            }
        }

        /** The Setup screen's "Hub address" row. */
        @JavascriptInterface
        fun changeHubAddress() {
            runOnUiThread { promptForHubAddress(prefs.getString(KEY_HUB_URL, null)) }
        }

        /** Remotes hide the toolbar (the page's own header takes over); everything else shows it. */
        @JavascriptInterface
        fun setToolbarVisible(visible: Boolean) {
            runOnUiThread {
                if (visible) supportActionBar?.show() else supportActionBar?.hide()
                screenOn.remoteShown(!visible)
            }
        }

        /** The page is in the middle of something the screen going off could cut short (a hub update). */
        @JavascriptInterface
        fun setKeepScreenOn(busy: Boolean) {
            runOnUiThread { screenOn.pageBusy(busy) }
        }

        /** "connecting", "online" or "offline": the icon on the right of the toolbar. */
        @JavascriptInterface
        fun setConnection(state: String) {
            DebugLog.log("page", "connection icon: $state (+${sinceLoad()} ms since the page was asked for)")
            runOnUiThread { showConnection(state) }
        }

        @JavascriptInterface
        fun setHubName(name: String) {
            runOnUiThread {
                prefs.edit().putString(KEY_HUB_NAME, name.take(HubAddress.NAME_MAX)).apply()
                showHubTitle()
            }
        }
    }

    private fun hubLabel(): String = HubAddress.label(prefs.getString(KEY_HUB_URL, null))

    private var loadAskedAt = SystemClock.elapsedRealtime()
    private fun sinceLoad() = SystemClock.elapsedRealtime() - loadAskedAt

    /**
     * While debug logging is on: wraps the page's fetch and XMLHttpRequest so each call to the hub
     * logs how long it took and how it ended. The page's heartbeat is one of them, so a slow or
     * failing one shows here. Idempotent; runs again on each page because a page load clears it.
     */
    private fun injectTracer(view: WebView) {
        if (!DebugLog.enabled) return
        view.evaluateJavascript(TRACER_JS, null)
    }

    private fun webErrorName(code: Int) = when (code) {
        WebViewClient.ERROR_HOST_LOOKUP -> "host lookup failed"
        WebViewClient.ERROR_CONNECT -> "could not connect"
        WebViewClient.ERROR_TIMEOUT -> "timed out"
        WebViewClient.ERROR_IO -> "read/write error"
        WebViewClient.ERROR_UNSUPPORTED_SCHEME -> "unsupported scheme"
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "SSL handshake failed"
        WebViewClient.ERROR_TOO_MANY_REQUESTS -> "too many requests"
        WebViewClient.ERROR_BAD_URL -> "bad address"
        else -> "web error"
    }

    /** [quiet]: an automatic retry, which leaves the error screen and its buttons up until the page is there. */
    private fun load(url: String, quiet: Boolean = false) {
        loadAskedAt = SystemClock.elapsedRealtime()
        DebugLog.log("page", "load asked for ${DebugLog.scrub(HubAddress.entryUrl(url))}")
        loadFailed = false
        failedUrl = null
        supportActionBar?.show()   // the page hides it on remotes; a fresh load starts on a list
        screenOn.remoteShown(false)
        if (!quiet) {
            connectionState?.let { showConnection("connecting") }   // not "online" until the page says so
            showLoading()
        }
        watchdog.started()
        webView.evaluateJavascript(LoadWatchdog.MARK_OLD_JS, null)
        webView.loadUrl(HubAddress.entryUrl(url))
    }

    /** Runs [action] if the WebView now holds a page from the hub, not what the last load() was to replace. */
    private fun ifNewPage(action: (Int) -> Unit) {
        val attempt = watchdog.attempt
        webView.evaluateJavascript(LoadWatchdog.IS_NEW_JS) { isNew -> if (isNew == "true") action(attempt) }
    }

    /** Which WebView callback comes first after the hub's answer differs between versions, so several ask. */
    private fun checkForAnswer() {
        if (watchdog.awaitingAnswer) ifNewPage { attempt -> watchdog.answered(attempt) }
    }

    private fun loadTimedOut(answered: Boolean) {
        DebugLog.log("page", "gave up: ${if (answered) "the page did not finish" else "no answer"} (+${sinceLoad()} ms)")
        val message = if (answered) R.string.error_slow else R.string.error_unreachable
        showError(HubAddress.entryUrl(prefs.getString(KEY_HUB_URL, null).orEmpty()), getString(message, hubLabel()), retry = true)
        webView.stopLoading()
    }

    private fun showLoading() {
        loadingMessage.text = getString(R.string.loading_hub, hubLabel())
        errorState.visibility = View.GONE
        loadingState.visibility = View.VISIBLE
        webView.visibility = View.INVISIBLE
    }

    /** [retry]: keep trying by itself; not for an error the hub itself answered with. */
    private fun showError(url: String, message: String, retry: Boolean) {
        volumeKeys.releaseAll()
        loadFailed = true
        watchdog.failed(retry)
        screenOn.remoteShown(false)
        connectionState?.let { showConnection("offline") }
        failedUrl = url
        errorMessage.text = message
        loadingState.visibility = View.GONE
        webView.visibility = View.INVISIBLE
        errorState.visibility = View.VISIBLE
    }

    private fun hideError() {
        errorState.visibility = View.GONE
        loadingState.visibility = View.GONE
        webView.visibility = View.VISIBLE
    }

    private fun retryLoad() {
        val hubUrl = prefs.getString(KEY_HUB_URL, null)
        if (hubUrl.isNullOrBlank()) {
            promptForHubAddress()
            return
        }
        load(hubUrl)
    }

    private fun promptForHubAddress(existing: String? = null) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = getString(R.string.prompt_hub_address)
            setText(existing?.removePrefix("http://")?.removeSuffix("/") ?: "")
        }
        val findStatus = TextView(this).apply {
            val side = (4 * resources.displayMetrics.density).toInt()
            setPadding(side, 0, side, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = (20 * resources.displayMetrics.density).toInt()
            setPadding(side, 0, side, 0)
            addView(input)
            addView(findStatus)
        }
        // With no address saved there is nothing to go back to, so Cancel only appears when changing one.
        val canCancel = !existing.isNullOrBlank()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.app_name)
            .setMessage(R.string.prompt_hub_address)
            .setView(form)
            .setCancelable(canCancel)
            .setNeutralButton(R.string.button_find_hub, null)
            .setPositiveButton(R.string.button_save) { _, _ ->
                val typed = input.text.toString().trim()
                if (typed.isEmpty()) {
                    promptForHubAddress(existing)
                    return@setPositiveButton
                }
                val url = HubAddress.normalize(typed)
                DebugLog.log("app", "hub address changed to ${HubAddress.label(url)}")
                // A different hub has a different name; the page reports it once loaded.
                val editor = prefs.edit().putString(KEY_HUB_URL, url)
                if (url != existing) editor.remove(KEY_HUB_NAME)
                editor.apply()
                // The old hub's running activity, devices and commands mean nothing on another hub.
                if (url != existing) LockScreen.update(this, null)
                showHubTitle()
                load(url)
            }
        if (canCancel) dialog.setNegativeButton(R.string.button_cancel, null)
        val shown = dialog.show()
        // Set after show(), so that pressing it leaves the dialog open.
        val find = shown.getButton(AlertDialog.BUTTON_NEUTRAL)
        val closed = AtomicBoolean(false)
        shown.setOnDismissListener { closed.set(true) }
        find.setOnClickListener { findHub(input, findStatus, find, closed) }
    }

    /** "Find hub": searches the Wi-Fi and puts what it finds in the address field; Save is still the person's. */
    private fun findHub(input: EditText, status: TextView, button: Button, closed: AtomicBoolean) {
        fun say(message: Int) {
            status.setText(message)
            status.visibility = View.VISIBLE
        }
        val wifi = wifiAddress()
        if (wifi == null) {
            say(R.string.find_no_wifi)
            return
        }
        val (network, own) = wifi
        button.isEnabled = false
        say(R.string.find_searching)
        val before = input.text.toString()
        thread(isDaemon = true) {
            val hosts = HubFinder.subnetHosts(own)
            // Over the Wi-Fi itself, even when the phone's default network is mobile data or a VPN. Some
            // VPNs refuse that, so an empty result is tried once more the ordinary way.
            val found = HubFinder.search(hosts, cancelled = { closed.get() }) { host ->
                HubFinder.answers(host) { network.openConnection(it, Proxy.NO_PROXY) }
            }.ifEmpty {
                HubFinder.search(hosts, cancelled = { closed.get() }) { host -> HubFinder.answers(host) }
            }.map { "$it:${HubFinder.PORT}" }
            DebugLog.log("app", "find hub: ${found.size} found")
            runOnUiThread {
                if (closed.get() || isFinishing || isDestroyed) return@runOnUiThread
                button.isEnabled = true
                // Something typed during the search is not overwritten: the result is offered instead.
                val untouched = input.text.toString() == before
                when {
                    found.isEmpty() -> say(R.string.find_none)
                    found.size == 1 && untouched -> {
                        input.setText(found[0])
                        say(R.string.find_one)
                    }
                    else -> {
                        say(R.string.find_several)
                        AlertDialog.Builder(this)
                            .setTitle(R.string.find_several)
                            .setItems(found.toTypedArray()) { _, which -> input.setText(found[which]) }
                            .setNegativeButton(R.string.button_cancel, null)
                            .show()
                    }
                }
            }
        }
    }

    /** The Wi-Fi network and the phone's private IPv4 address on it, or null when there is none. */
    private fun wifiAddress(): Pair<Network, String>? {
        val manager = getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")   // the replacement is a callback; this is a one-off look
        for (network in manager.allNetworks) {
            val caps = manager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val address = manager.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
            if (address != null) return network to address
        }
        return null
    }

    // The connection icon. Hidden until the page first reports a state, so a hub running an
    // older page (which never does) doesn't show a permanent "connecting".
    private var connectionItem: MenuItem? = null
    private var connectionState: String? = null

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_SETTINGS, Menu.NONE, R.string.action_settings).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        connectionItem = menu.add(Menu.NONE, MENU_CONNECTION, Menu.NONE, R.string.connection_connecting).apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            isVisible = false
        }
        connectionState?.let { showConnection(it) }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == MENU_CONNECTION) {
            // Same as tapping the page's own icon.
            webView.evaluateJavascript("window.harmonyCheckConnection && window.harmonyCheckConnection()", null)
            return true
        }
        if (item.itemId == MENU_SETTINGS) {
            startActivity(android.content.Intent(this, UpdatesActivity::class.java))
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun showConnection(state: String) {
        connectionState = state
        val item = connectionItem ?: return
        val (icon, color, label) = when (state) {
            "online" -> Triple(R.drawable.ic_conn_online, 0xFF4CC38A.toInt(), R.string.connection_online)
            "offline" -> Triple(R.drawable.ic_conn_offline, 0xFFFF6B6B.toInt(), R.string.connection_offline)
            else -> Triple(R.drawable.ic_conn_connecting, 0xFFFFB84D.toInt(), R.string.connection_connecting)
        }
        item.setIcon(icon)
        item.iconTintList = ColorStateList.valueOf(color)
        item.title = getString(label)
        item.contentDescription = getString(label)
        item.isVisible = true
    }

    /** Every touch and key on this screen comes through here, the volume keys included. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        screenOn.interaction()
    }

    /**
     * Foreground-only hardware volume-key capture. Consumed here and handed to
     * [VolumeKeys], which forwards it into the page's existing command pipeline
     * (or steps the phone's volume when the page has no target). Only fires
     * while this Activity is on screen — that's the chosen scope, not an
     * accident (see PLAN.md: background/locked capture was explicitly
     * not pursued, as it would need a foreground service and/or an
     * Accessibility Service permission).
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val direction = volumeDirection(keyCode) ?: return super.onKeyDown(keyCode, event)
        // A page hidden behind the loading or error screen may belong to another hub.
        if (webView.visibility == View.VISIBLE) volumeKeys.keyDown(direction, event.repeatCount)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val direction = volumeDirection(keyCode) ?: return super.onKeyUp(keyCode, event)
        volumeKeys.keyUp(direction)
        return true
    }

    private fun volumeDirection(keyCode: Int) = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> VolumeKeys.Direction.UP
        KeyEvent.KEYCODE_VOLUME_DOWN -> VolumeKeys.Direction.DOWN
        else -> null
    }

    /** What the key would have done had the app not taken it, with Android's volume slider. */
    private fun stepPhoneVolume(direction: VolumeKeys.Direction) {
        val step = if (direction == VolumeKeys.Direction.UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        try {
            getSystemService(AudioManager::class.java).adjustVolume(step, AudioManager.FLAG_SHOW_UI)
        } catch (e: SecurityException) {
            // Some phones refuse a step that would change Do Not Disturb.
            DebugLog.log("app", "the phone's volume could not be changed: ${e.message}")
        }
    }

    companion object {
        const val PREFS_NAME = "harmony_remote"
        const val KEY_HUB_URL = "hub_url"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
        private const val KEY_HUB_NAME = "hub_name"
        private const val MENU_CONNECTION = 1
        private const val MENU_SETTINGS = 2

        private val TRACER_JS = """
            (function () {
              if (window.__hhTrace) return; window.__hhTrace = true;
              var path = function (u) { try { var a = new URL(u, location.href); return a.pathname; } catch (e) { return String(u).split('?')[0]; } };
              var slow = 2000;
              var note = function (kind, method, u, started, outcome) {
                var ms = Math.round(performance.now() - started);
                (ms >= slow || /FAIL|status [^2]/.test(outcome) ? console.warn : console.debug)('[' + kind + '] ' + method + ' ' + path(u) + ' -> ' + outcome + ' in ' + ms + ' ms');
              };
              if (window.fetch) {
                var f = window.fetch;
                window.fetch = function (input, init) {
                  var t = performance.now(), u = (input && input.url) || input, m = (init && init.method) || (input && input.method) || 'GET';
                  return f.apply(this, arguments).then(function (r) { note('fetch', m, u, t, 'status ' + r.status); return r; },
                    function (e) { note('fetch', m, u, t, 'FAILED ' + e); throw e; });
                };
              }
              var open = XMLHttpRequest.prototype.open;
              XMLHttpRequest.prototype.open = function (m, u) {
                var t = performance.now(), self = this;
                this.addEventListener('loadend', function () { note('xhr', m, u, t, self.status ? 'status ' + self.status : 'FAILED (no answer)'); });
                return open.apply(this, arguments);
              };
              window.addEventListener('online', function () { console.debug('[page] browser says online'); });
              window.addEventListener('offline', function () { console.warn('[page] browser says offline'); });
              window.addEventListener('error', function (e) { console.warn('[page] script error: ' + e.message + ' at ' + String(e.filename).split('/').pop() + ':' + e.lineno + ':' + e.colno + (e.error && e.error.stack ? ' | ' + e.error.stack : '')); });
              window.addEventListener('unhandledrejection', function (e) { var r = e.reason; console.warn('[page] unhandled promise error: ' + (r && r.stack ? r.stack : r)); });
              console.debug('[page] tracer on; navigator.onLine=' + navigator.onLine);
            })();
        """.trimIndent()
    }
}
