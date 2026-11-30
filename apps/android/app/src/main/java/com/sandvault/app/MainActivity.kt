package com.sandvault.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.sandvault.app.core.AcceptTypes
import com.sandvault.app.core.AppConfig
import com.sandvault.app.core.AppMode
import com.sandvault.app.core.BackPress
import com.sandvault.app.core.ModeSwitch
import com.sandvault.app.core.Navigation
import com.sandvault.app.core.NavigationPolicy
import com.sandvault.app.core.Origin
import com.sandvault.app.core.QuickSwitch
import com.sandvault.app.core.ServerState

/**
 * The app: the vault's own web interface, in a web view, from whichever
 * server the settings name — another machine's, or the one on this phone.
 *
 * Everything SAND Vault does in a browser it does here, because it is the
 * same page: creating a vault, importing a recovery kit (as a new vault, or
 * as a second machine on a vault that runs elsewhere), connecting clouds,
 * uploading, previews, films. The app supplies what a browser would have
 * and a web view does not: a file picker, Downloads, the share sheet, full
 * screen video, and a real browser for cloud sign-ins.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var store: ConfigStore
    private lateinit var config: AppConfig
    private var origin: Origin? = null

    private lateinit var web: WebView
    private lateinit var statusPanel: View
    private lateinit var statusText: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusButtons: LinearLayout
    private lateinit var fullscreen: FrameLayout
    private lateinit var modeHere: TextView
    private lateinit var modeSwitch: TextView

    private var bridge: PageBridge? = null
    private var unobserve: (() -> Unit)? = null
    private var loaded = false
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingFiles: ValueCallback<Array<Uri>>? = null

    private val pickFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val cb = pendingFiles ?: return@registerForActivityResult
        pendingFiles = null
        val data = result.data
        val uris = if (result.resultCode != RESULT_OK || data == null) {
            null
        } else {
            val clip = data.clipData
            if (clip != null && clip.itemCount > 0) Array(clip.itemCount) { clip.getItemAt(it).uri } else data.data?.let { arrayOf(it) }
        }
        cb.onReceiveValue(uris)
    }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        store = ConfigStore(this)
        config = store.load()
        if (!config.configured) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }

        // The launcher's "Switch to …" shortcut, starting the app: switch
        // first, so the app opens straight into the other mode. Only once —
        // a recreate() must not switch back.
        var askAddress = false
        if (savedInstanceState == null && intent?.action == ModeShortcut.ACTION_SWITCH) {
            intent = Intent(intent).setAction(Intent.ACTION_MAIN)
            when (val s = ModeSwitch.toggle(config, LocalServer.available(this))) {
                is QuickSwitch.Apply -> {
                    // Off the phone: its server goes, as from Settings (it may
                    // still be running from before, kept running).
                    if (config.mode == AppMode.ON_PHONE) LocalServer.stop(this)
                    config = config.copy(mode = s.to)
                    store.save(config)
                }
                QuickSwitch.AskAddress -> askAddress = true
                QuickSwitch.Unavailable -> Toast.makeText(this, R.string.setup_phone_unavailable, Toast.LENGTH_LONG).show()
            }
        }

        setContentView(R.layout.activity_main)
        web = findViewById(R.id.web)
        statusPanel = findViewById(R.id.status)
        statusText = findViewById(R.id.status_text)
        statusDetail = findViewById(R.id.status_detail)
        statusProgress = findViewById(R.id.status_progress)
        statusButtons = findViewById(R.id.status_buttons)
        fullscreen = findViewById(R.id.fullscreen)
        findViewById<View>(R.id.retry).setOnClickListener { retry() }
        findViewById<View>(R.id.settings).setOnClickListener { openSettings() }
        modeHere = findViewById(R.id.mode_here)
        modeSwitch = findViewById(R.id.mode_switch)
        modeSwitch.setOnClickListener { quickSwitch() }
        showMode()
        if (askAddress) askForServer()

        // The page lays itself out for the screen it is given; the bars and
        // the keyboard are kept out of it here.
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> exitFullscreen()
                    // The page first: it closes what is open and steps back
                    // through its folders, which the web view's history
                    // knows nothing about. See BackPress.
                    loaded -> web.evaluateJavascript(BackPress.SCRIPT) { r ->
                        if (!BackPress.taken(r) && !isFinishing) leaveOrGoBack()
                    }
                    else -> finish()
                }
            }
        })

        val o = config.origin().getOrElse {
            showProblem(it.message ?: "The settings name no server.", null, retry = false)
            return
        }
        origin = o
        setUpWebView(o)

        when (config.mode) {
            AppMode.ON_PHONE -> startOnPhone()
            else -> load()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // The launcher's "Switch to …" shortcut with the app already open.
        if (intent.action == ModeShortcut.ACTION_SWITCH && ::config.isInitialized && config.configured) quickSwitch()
    }

    override fun onResume() {
        super.onResume()
        if (!::config.isInitialized || !config.configured) return
        pickUpSettings()
    }

    /**
     * Applies what changed in the settings since this screen read them —
     * from Settings, the address screen, or a switch: stops or restarts the
     * server on the phone as needed, and reopens on the new origin.
     */
    private fun pickUpSettings() {
        val now = store.load()
        if (now == config) return
        val before = config
        config = now
        when {
            now.mode == AppMode.REMOTE && before.mode == AppMode.ON_PHONE -> LocalServer.stop(this)
            now.mode == AppMode.ON_PHONE && before.serverChanged(now) -> LocalServer.restart(this)
        }
        if (now.origin().getOrNull() != origin || now.mode != before.mode) recreate() else showMode()
    }

    // --- switching modes: the strip, and the launcher shortcut ---

    /** One tap to the other mode. Each mode's settings and data stay as they are. */
    private fun quickSwitch() {
        val current = store.load()
        when (val s = ModeSwitch.toggle(current, LocalServer.available(this))) {
            is QuickSwitch.Apply -> {
                store.save(current.copy(mode = s.to))
                pickUpSettings()
            }
            QuickSwitch.AskAddress -> askForServer()
            QuickSwitch.Unavailable -> Toast.makeText(this, R.string.setup_phone_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /**
     * To a server, with none remembered: the address screen, on top of this
     * one. Its Continue saves the server mode; Back leaves this mode as it is.
     */
    private fun askForServer() {
        startActivity(Intent(this, SetupActivity::class.java).putExtra(SetupActivity.EXTRA_SWITCH, true))
    }

    /** The strip's text and button, and the shortcut's label, for the mode now. */
    private fun showMode() {
        val canRunHere = LocalServer.available(this)
        modeHere.text = ModeShortcut.hereLabel(this, ModeSwitch.current(config))
        val target = ModeSwitch.target(config, canRunHere)
        modeSwitch.visibility = if (target == null) View.GONE else View.VISIBLE
        modeSwitch.contentDescription = target?.let { ModeShortcut.switchLabel(this, it) }
        ModeShortcut.publish(this, config)
    }

    override fun onDestroy() {
        unobserve?.invoke()
        bridge?.close()
        if (::web.isInitialized) {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        // Leaving the app (not turning the phone): the server goes too,
        // unless it was asked to keep running.
        if (isFinishing && ::config.isInitialized && config.mode == AppMode.ON_PHONE && !store.load().keepRunning) {
            LocalServer.stop(this)
        }
        super.onDestroy()
    }

    // --- the vault on this phone ---

    private fun startOnPhone() {
        if (!LocalServer.available(this)) {
            showProblem(getString(R.string.setup_phone_unavailable), null, retry = false)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        showWaiting(getString(R.string.starting_server))
        unobserve = LocalServer.observe { s -> runOnUiThread { onServerState(s) } }
        LocalServer.start(this)
    }

    private fun onServerState(s: ServerState) {
        if (isFinishing || isDestroyed) return
        when (s) {
            is ServerState.Running -> if (!loaded) load() else hideStatus()
            is ServerState.Starting -> if (!loaded) showWaiting(getString(R.string.starting_server))
            is ServerState.Restarting -> showWaiting(getString(R.string.restarting_server))
            is ServerState.Failed -> showProblem(getString(R.string.server_failed), s.logTail.takeLast(3_000), retry = true)
            is ServerState.Stopped -> Unit
        }
    }

    private fun retry() {
        if (config.mode == AppMode.ON_PHONE && LocalServer.state !is ServerState.Running) {
            showWaiting(getString(R.string.starting_server))
            LocalServer.restart(this)
        } else {
            load()
        }
    }

    // --- the web view ---

    @SuppressLint("SetJavaScriptEnabled")
    private fun setUpWebView(o: Origin) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            builtInZoomControls = false
            // The page is laid out for the phone (its viewport tag says
            // device-width). Overview mode would instead zoom out to whatever
            // is widest on it, so a single element a few pixels too wide
            // rescaled the whole app and set every width on it moving.
            loadWithOverviewMode = false
            useWideViewPort = true
        }
        // The page reads "Android" in the user agent to hand films to VLC.
        web.settings.userAgentString = web.settings.userAgentString + " SANDVaultApp/" + BuildConfig.VERSION_NAME

        bridge = PageBridge(this, o, config.mode ?: AppMode.REMOTE, ::openSettings).also { it.install(web) }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                route(request.url.toString())

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                bridge?.onPageStarted(view, url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (o.contains(url) && statusButtons.visibility != View.VISIBLE) {
                    loaded = true
                    hideStatus()
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                loaded = false
                showProblem(getString(R.string.cannot_reach, o.toString()), error.description?.toString(), retry = true)
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
                loaded = false
                showProblem(getString(R.string.bad_certificate, o.toString()), null, retry = true)
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                pendingFiles?.onReceiveValue(null)
                pendingFiles = callback
                val types = AcceptTypes.mimeTypes(params.acceptTypes.orEmpty().toList()) {
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(it)
                }
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = types.singleOrNull() ?: "*/*"
                    if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    pickFiles.launch(intent)
                    true
                } catch (_: ActivityNotFoundException) {
                    pendingFiles = null
                    false
                }
            }

            // window.open: a cloud's sign-in, or a link opened in a new tab.
            // Neither belongs in the app; the address goes to the phone.
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val catcher = WebView(this@MainActivity)
                catcher.webViewClient = object : WebViewClient() {
                    private var done = false

                    private fun take(v: WebView, url: String) {
                        if (done || url == "about:blank") return
                        done = true
                        v.stopLoading()
                        // A window that opens the vault itself is a tab of the vault.
                        if (!route(url)) web.loadUrl(url)
                        v.post { v.destroy() }
                    }

                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        take(v, request.url.toString())
                        return true
                    }

                    // Some web views load a new window's first address without asking.
                    override fun onPageStarted(v: WebView, url: String, favicon: android.graphics.Bitmap?) = take(v, url)
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = catcher
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView?.let { exitFullscreen() }
                customView = view
                customViewCallback = callback
                fullscreen.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                fullscreen.visibility = View.VISIBLE
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    hide(WindowInsetsCompat.Type.systemBars())
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }

            override fun onHideCustomView() = exitFullscreen()
        }

        web.setDownloadListener { url, _, contentDisposition, mime, _ ->
            when {
                o.contains(url) -> Downloads.fetch(
                    this, o, url,
                    com.sandvault.app.core.FileNames.fromContentDisposition(contentDisposition),
                    mime,
                )
                url.startsWith("http") -> openExternally(url)
            }
        }
    }

    private fun load() {
        val o = origin ?: return
        showWaiting(getString(R.string.connecting, o.toString()))
        web.visibility = View.VISIBLE
        val current = web.url
        if (current != null && o.contains(current)) web.reload() else web.loadUrl(o.url("/"))
    }

    /** Where a navigation goes; true when the web view must not follow it. */
    private fun route(url: String): Boolean {
        val o = origin ?: return true
        return when (NavigationPolicy.decide(o, url)) {
            Navigation.IN_APP -> false
            Navigation.EXTERNAL -> {
                openExternally(url)
                true
            }
            Navigation.INTENT -> {
                openIntent(url)
                true
            }
            Navigation.BLOCK -> true
        }
    }

    private fun openExternally(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * An intent: link — how the page hands a film to VLC. The page names an
     * app and a type, never a component: only apps that take links from a
     * browser can be reached this way, exactly as from Chrome.
     */
    private fun openIntent(url: String) {
        val intent = try {
            Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
        } catch (_: Exception) {
            return
        }
        intent.component = null
        intent.selector = null
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.flags = 0
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val pkg = intent.`package`
            if (pkg != null) openExternally("market://details?id=$pkg") else Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show()
        }
    }

    /** Back that the page did not take: the web view's own history, then out. */
    private fun leaveOrGoBack() {
        if (loaded && web.canGoBack()) web.goBack() else finish()
    }

    private fun exitFullscreen() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.visibility = View.GONE
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        WindowCompat.setDecorFitsSystemWindows(window, false)
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    // --- the panel in front of the page ---

    private fun showWaiting(text: String) {
        statusPanel.visibility = View.VISIBLE
        statusProgress.visibility = View.VISIBLE
        statusText.text = text
        statusDetail.visibility = View.GONE
        statusButtons.visibility = View.GONE
    }

    private fun showProblem(text: String, detail: String?, retry: Boolean) {
        statusPanel.visibility = View.VISIBLE
        statusProgress.visibility = View.GONE
        statusText.text = text
        statusDetail.text = detail.orEmpty()
        statusDetail.visibility = if (detail.isNullOrBlank()) View.GONE else View.VISIBLE
        statusButtons.visibility = View.VISIBLE
        findViewById<View>(R.id.retry).visibility = if (retry) View.VISIBLE else View.GONE
        if (::web.isInitialized) web.visibility = View.INVISIBLE
    }

    private fun hideStatus() {
        statusPanel.visibility = View.GONE
        web.visibility = View.VISIBLE
    }
}
