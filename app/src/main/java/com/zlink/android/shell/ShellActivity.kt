package com.zlink.android.shell

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.zlink.android.R
import com.zlink.android.core.diagnostics.DiagnosticsLogger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream

/**
 * 官方手机页外壳。
 *
 * - WebView 常驻（[WebViewHolder]），旋转/重建都不重新加载；
 * - 只允许 zcode.z.ai 的 /remote/ 页面；
 * - 首屏 HTML 注入 [ShellShim]，把页面可见性固定为 visible，官方页不会因切后台而挂起；
 *   默认不需要任何悬浮窗权限，屏幕上不会出现任何额外窗口；
 * - 保活等级“强力”时才退回 1x1 悬浮窗方案；
 * - 渲染进程崩溃后自动重建。
 */
class ShellActivity : ComponentActivity() {

    private lateinit var bannerView: TextView
    private lateinit var content: FrameLayout
    private lateinit var emptyView: View

    /** 空状态卡片：平板/横屏时按 sw600dp 尺寸资源限宽居中。 */
    private var emptyCard: LinearLayout? = null
    private var emptyCardParams: FrameLayout.LayoutParams? = null
    private var emptyTitle: TextView? = null
    private var emptyBody: TextView? = null
    private var emptyButton: TextView? = null
    private var emptyHint: TextView? = null

    private lateinit var connectivity: ConnectivityManager
    private val http = OkHttpClient()
    /** 主线程里取好 UA；shouldInterceptRequest 在后台线程，不能直接碰 WebView 方法。 */
    private var userAgent: String = ""

    // ---- 连接状态 / 自愈 ----
    private val mainHandler = Handler(Looper.getMainLooper())
    private var relayConnected = false
    private var everConnected = false
    private var loginRequired = false
    private var pagePicker = false
    private var deviceOffline = false
    private var popupView: WebView? = null

    /** 老版本 WebView（不支持 WebMessageListener）的兜底通道。 */
    private val legacyBridge = object {
        @JavascriptInterface
        fun onRelay(event: String, detail: String) {
            runOnUiThread { handleRelayEvent(event, detail) }
        }
    }

    private val overlayPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        toast(if (canDrawOverlays()) "已允许悬浮窗保活" else "未授权：后台保活会降级")
        updateStatus()
    }

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents?.trim().orEmpty()
        if (text.isNotBlank()) open(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticsLogger.init(this).event("shell.start")
        if (com.zlink.android.BuildConfig.DEBUG) {
            // 调试包允许通过 chrome://inspect / CDP 驱动页面（自动化测试用）
            WebView.setWebContentsDebuggingEnabled(true)
        }
        connectivity = getSystemService(ConnectivityManager::class.java)
        buildUi()
        TaskNotifier.ensureChannel(this)
        requestNotificationPermission()
        // 默认不保活：后台允许系统挂起，省电；第二天打开时冷启动自动恢复。
        if (ShellPrefs.keepAliveLevel(this) != ShellPrefs.LEVEL_OFF) {
            startKeepAlive()
        }
        registerNetworkWatch()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val popup = popupView
                if (popup != null) {
                    closePopup(popup)
                } else {
                    // 回桌面而不是退出：保持连接继续跑
                    moveTaskToBack(true)
                }
            }
        })
        handleAction(intent)
        if (!handleDeepLink(intent)) {
            val url = intent?.dataString?.takeIf { isAllowed(it) } ?: ShellPrefs.lastUrl(this)
            if (url != null) open(url, remember = false) else showEmpty()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (handleAction(intent)) return
        if (handleDeepLink(intent)) return
        intent.dataString?.let { if (isAllowed(it)) open(it) }
    }

    /** zlink://open?u=<官方URL>：从浏览器/其他 App 分享进来。 */
    private fun handleDeepLink(intent: Intent?): Boolean {
        val target = UrlPolicy.openTarget(intent?.dataString ?: return false) ?: return false
        if (!isAllowed(target)) {
            toast("链接不是 ZCode 远程控制页面")
            return true
        }
        open(target)
        return true
    }

    /** 桌面长按快捷方式：不占界面，也能在页面加载后操作。 */
    private fun handleAction(intent: Intent?): Boolean {
        when (intent?.action) {
            ACTION_RESCAN -> { scan(); return true }
            ACTION_RECONNECT -> { reload(); return true }
            ACTION_KEEPALIVE -> { toggleKeepAlive(); return true }
            ACTION_LOGS -> { DiagnosticsLogger.get()?.share(this); return true }
            ACTION_TEST_NOTIFY -> { TaskNotifier.postTest(this); return true }
            ACTION_TEST_VIBRATE -> { TaskNotifier.vibrate(this); return true }
            ACTION_DUMP_DOM -> {
                val js = "(function(){try{" +
                    "function rowOf(k){var els=Array.prototype.slice.call(document.querySelectorAll('*'));" +
                    "for(var i=0;i<els.length;i++){var e=els[i];if(e.children.length)continue;" +
                    "var t=(e.textContent||'').trim();if(t.indexOf(k)<0)continue;" +
                    "var p=e,chain=[];for(var j=0;j<8&&p;j++){chain.push({tag:p.tagName,attrs:Array.prototype.slice.call(p.attributes||[]).map(function(a){return a.name+'='+a.value.slice(0,40)}).slice(0,8)});p=p.parentElement;}" +
                    "return chain;}}" +
                    "return JSON.stringify(rowOf('SteamCrate'));}catch(err){return 'ERR '+err.message}})()"
                WebViewHolder.current?.evaluateJavascript(js) { value ->
                    DiagnosticsLogger.get()?.event("shell.domDump", mapOf("v" to value.take(1800)))
                }
                return true
            }
        }
        return false
    }

    override fun onStart() {
        super.onStart()
        TaskNotifier.appInForeground = true
        WebViewHolder.detachFromOverlay()
        WebViewHolder.current?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            content.removeAllViews()
            content.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            emptyView.visibility = View.GONE
        }
        updateStatus()
    }

    override fun onStop() {
        super.onStop()
        TaskNotifier.appInForeground = false
        // 默认“均衡”档只用注入的可见性伪装，屏幕上不会有任何额外窗口；
        // 只有显式选择“强力”档时才把 WebView 搬进 1x1 悬浮窗。
        val level = ShellPrefs.keepAliveLevel(this)
        if (level == ShellPrefs.LEVEL_AGGRESSIVE && canDrawOverlays() && WebViewHolder.current != null) {
            WebViewHolder.attachToOverlay(this)
            DiagnosticsLogger.get()?.event("shell.overlayAttached")
        }
    }

    // ---------- UI ----------

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF161616.toInt())
        }

        content = FrameLayout(this)
        root.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        emptyView = buildEmptyView()
        content.addView(
            emptyView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // 异常提示：默认隐藏，只在断线/未登录/需选设备时出现，恢复后自动消失。
        bannerView = TextView(this).apply {
            visibility = View.GONE
            setTextColor(0xFFE5E5E5.toInt())
            textSize = 13f
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(0xFF2B2B2B.toInt())
            setOnClickListener { showMenu() }
        }
        root.addView(
            bannerView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        setContentView(root)
    }

    /** 空状态：复刻官方登录卡片的视觉（深色卡 + 白底主按钮）。 */
    private fun buildEmptyView(): View {
        val wrap = FrameLayout(this)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = resources.getDrawable(R.drawable.card_bg, theme)
            isClickable = true
            setOnLongClickListener { showMenu(); true }
        }
        emptyCard = card

        emptyTitle = TextView(this).apply {
            text = "连接 ZCode"
            setTextColor(0xFFE5E5E5.toInt())
        }.also { card.addView(it) }

        emptyBody = TextView(this).apply {
            text = "加载 ZCode 官方手机页面，功能与样式和官方一致。\n第一次需要在页面里登录同一个账号。"
            setTextColor(0xFF9A9A9A.toInt())
        }.also { card.addView(it) }

        emptyButton = TextView(this).apply {
            text = "扫描二维码"
            setTextColor(0xFF161616.toInt())
            gravity = Gravity.CENTER
            background = resources.getDrawable(R.drawable.btn_primary, theme)
            setOnClickListener { scan() }
        }.also { card.addView(it) }

        emptyHint = TextView(this).apply {
            text = "长按卡片可打开更多选项"
            setTextColor(0xFF7A7A7A.toInt())
            gravity = Gravity.CENTER
        }.also { card.addView(it) }

        val cardParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER
        }
        emptyCardParams = cardParams
        wrap.addView(card, cardParams)
        applyEmptyCardMetrics()
        return wrap
    }

    /**
     * 按当前屏幕（含 sw600dp 资源限定符）应用卡片尺寸：
     * 手机上是左右留白的通栏卡片，平板上是限宽居中卡片。
     */
    private fun applyEmptyCardMetrics() {
        val card = emptyCard ?: return
        val res = resources
        val padding = res.getDimensionPixelSize(R.dimen.shell_card_padding)
        val side = res.getDimensionPixelSize(R.dimen.shell_card_side_margin)
        val maxWidth = res.getDimensionPixelSize(R.dimen.shell_card_max_width)

        card.setPadding(padding, padding, padding, padding)

        emptyTitle?.setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.shell_card_title_size))
        emptyBody?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.shell_card_body_size))
            setPadding(0, res.getDimensionPixelSize(R.dimen.shell_card_gap_body_top), 0,
                res.getDimensionPixelSize(R.dimen.shell_card_gap_body_bottom))
        }
        emptyButton?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.shell_card_button_size))
            val v = res.getDimensionPixelSize(R.dimen.shell_card_button_padding_v)
            setPadding(0, v, 0, v)
        }
        emptyHint?.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.shell_card_hint_size))
            setPadding(0, res.getDimensionPixelSize(R.dimen.shell_card_gap_hint_top), 0, 0)
        }

        val available = res.displayMetrics.widthPixels - side * 2
        if (available > 0) {
            emptyCardParams?.width = minOf(available, maxWidth)
            card.requestLayout()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyEmptyCardMetrics()
        updateStatus()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // ---------- WebView ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView = WebViewHolder.get(this) { webView ->
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = userAgentString.replace("; wv", "")
        }
        userAgent = webView.settings.userAgentString
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        installMessageBridge(webView)

        webView.webViewClient = object : WebViewClient() {
            /**
             * 首屏 HTML 由我们取回并注入 [ShellShim]：把 document.hidden 之类的可见性信号
             * 固定为“可见”。官方页因此不会在切后台时把 relay socket 置为 suspended。
             * 只拦截主文档，API/静态资源仍走 WebView 自己的网络栈（带 cookie、缓存）。
             */
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                if (!request.isForMainFrame) return null
                val url = request.url.toString()
                if (!isAllowed(url)) return null
                return try {
                    fetchWithShim(view, url)
                } catch (error: Throwable) {
                    DiagnosticsLogger.get()?.error(
                        "shell.shimFailed",
                        error,
                        mapOf("url" to url.take(80), "msg" to (error.message ?: ""))
                    )
                    null
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                // 官方页与登录授权（zcode.z.ai / zchat.z.ai 等）都留在 WebView 内：
                // OAuth 的 state 存在页面存储里，必须在同一个上下文完成回调，交给系统浏览器会报
                // “OAuth state is invalid”。只有真正的外部链接才丢给系统浏览器。
                if (isAllowed(url) || isZaiHost(request.url.host.orEmpty())) return false
                openExternal(url)
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                updateStatus()
                if (com.zlink.android.BuildConfig.DEBUG) {
                    view.evaluateJavascript(
                        "JSON.stringify({rs:document.readyState,t:document.title," +
                            "txt:(document.body&&document.body.innerText||'').slice(0,80)," +
                            "btn:document.querySelectorAll('button').length})"
                    ) { value ->
                        android.util.Log.d("ZLinkShell", "pageState=$value")
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                DiagnosticsLogger.get()?.event(
                    "shell.rendererGone",
                    mapOf("crashed" to detail.didCrash())
                )
                val lastUrl = view.url ?: ShellPrefs.lastUrl(this@ShellActivity)
                relayConnected = false
                WebViewHolder.reset()
                showEmpty()
                if (lastUrl != null) {
                    ShellKeepAliveService.updateStatus(this@ShellActivity, "渲染进程崩溃，正在恢复…")
                    mainHandler.postDelayed({ open(lastUrl, remember = false) }, 800)
                }
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                android.util.Log.d(
                    "ZLinkShell",
                    "console[${message.messageLevel()}] ${message.message()} @${message.lineNumber()}"
                )
                return false
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                updateStatus()
            }

            /**
             * 官方页的 window.open（登录授权、滑块验证码弹窗）在 App 内用第二个 WebView 承载：
             * 叠加在内容区上层，共享 cookie / localStorage，主页面保留并继续轮询。
             * 弹窗调用 window.close() 时移除。
             */
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                val popup = WebView(view.context)
                configurePopup(popup)
                (popup.parent as? ViewGroup)?.removeView(popup)
                content.addView(
                    popup,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                popupView = popup
                (resultMsg.obj as WebView.WebViewTransport).webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }
    }

    /** window.open 弹窗：独立 WebView 叠加在内容区，共享 cookie / localStorage。 */
    @SuppressLint("SetJavaScriptEnabled")
    private fun configurePopup(popup: WebView) {
        popup.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            if (userAgent.isNotBlank()) userAgentString = userAgent
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)
        popup.setBackgroundColor(0xFF161616.toInt())
        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                v: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                if (isAllowed(url) || isZaiHost(request.url.host.orEmpty())) return false
                openExternal(url)
                return true
            }

            override fun onRenderProcessGone(
                v: WebView,
                detail: RenderProcessGoneDetail
            ): Boolean {
                closePopup(v)
                return true
            }
        }
        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView) {
                closePopup(window)
            }
        }
    }

    private fun closePopup(window: WebView) {
        if (popupView === window) popupView = null
        (window.parent as? ViewGroup)?.removeView(window)
        runCatching { window.destroy() }
    }

    private var shimTemplateCache: String? = null

    private fun shimTemplate(): String {
        shimTemplateCache?.let { return it }
        val text = assets.open("shell-shim.js").bufferedReader().use { it.readText() }
        shimTemplateCache = text
        return text
    }

    /** 取回主文档并注入可见性伪装脚本；失败则抛异常，让 WebView 走默认加载。 */
    private fun fetchWithShim(view: WebView, url: String): WebResourceResponse {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent.ifBlank { "Mozilla/5.0 (Linux; Android 14) Mobile" })
            .header("Accept", "text/html,application/xhtml+xml")
            .apply {
                CookieManager.getInstance().getCookie(url)?.let { header("Cookie", it) }
            }
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            val body = response.body?.string().orEmpty()
            response.headers("Set-Cookie").forEach { cookie ->
                runCatching { CookieManager.getInstance().setCookie(url, cookie) }
            }
            val injected = ShellShim.inject(
                template = shimTemplate(),
                html = body,
                debug = com.zlink.android.BuildConfig.DEBUG,
                keepVisible = ShellPrefs.keepAliveLevel(this@ShellActivity) != ShellPrefs.LEVEL_OFF,
                frameProbe = false // S1 已确认协议；需要再抓帧时临时改回 true
            )
            DiagnosticsLogger.get()?.event(
                "shell.shimInjected",
                mapOf("htmlBytes" to body.length, "status" to response.code)
            )
            return WebResourceResponse(
                "text/html",
                "utf-8",
                response.code,
                response.message.ifBlank { "OK" },
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8))
            )
        }
    }

    /**
     * 页面 → 原生的状态通道。
     * 新 WebView 用 WebMessageListener（限定 zcode.z.ai 源），老 WebView 退回 JS 接口。
     */
    private fun installMessageBridge(webView: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(
                webView,
                "ZLinkNative",
                setOf("https://zcode.z.ai", "https://*.zcode.z.ai")
            ) { _, message, sourceOrigin, isMainFrame, _ ->
                if (!isMainFrame) return@addWebMessageListener
                val data = message.data ?: return@addWebMessageListener
                val json = runCatching { JSONObject(data) }.getOrNull()
                    ?: return@addWebMessageListener
                val event = json.optString("e")
                if (event != "loaded") {
                    DiagnosticsLogger.get()?.event(
                        "shell.bridge",
                        mapOf("origin" to sourceOrigin.toString(), "event" to event)
                    )
                }
                handleRelayEvent(event, json.optString("d"))
            }
        } else {
            @Suppress("DEPRECATION")
            webView.addJavascriptInterface(legacyBridge, "__ZLinkNative")
        }
    }

    private fun open(rawUrl: String, remember: Boolean = true) {
        loginRequired = false
        pagePicker = false
        deviceOffline = false
        relayConnected = false
        if (!isAllowed(rawUrl)) {
            toast("只支持 zcode.z.ai 的远程控制页面")
            return
        }
        // 关键：一律去掉 sid/mid 再打开。官方页会自己去账号设备列表选“当前在线”的那台，
        // 这样旧的 sid 失效（桌面重启/换实例/重装）也不会连不上，不需要重新扫码。
        val target = stripDeviceParams(rawUrl)
        val webView = ensureWebView()
        if (webView.parent == null) {
            content.removeAllViews()
            // 进入页面：淡入 + 轻微上移
            webView.alpha = 0f
            webView.translationY = dp(12).toFloat()
            content.addView(
                webView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            webView.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
        if (emptyView.parent != null) {
            emptyView.animate().alpha(0f).setDuration(120).withEndAction {
                (emptyView.parent as? ViewGroup)?.removeView(emptyView)
                emptyView.alpha = 1f
            }.start()
        }
        emptyView.visibility = View.GONE
        if (remember) ShellPrefs.setLastUrl(this, target)
        if (webView.url != target) webView.loadUrl(target)
        updateStatus()
    }

    private fun showEmpty() {
        val webView = WebViewHolder.current
        if (webView != null && webView.parent != null) {
            webView.animate().alpha(0f).setDuration(120).withEndAction {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.alpha = 1f
            }.start()
        } else {
            content.removeAllViews()
        }
        if (emptyView.parent == null) {
            emptyView.alpha = 0f
            emptyView.visibility = View.VISIBLE
            content.addView(
                emptyView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            emptyView.animate().alpha(1f).setDuration(200).start()
        }
        updateStatus()
    }

    private fun reload() {
        val url = WebViewHolder.current?.url ?: ShellPrefs.lastUrl(this) ?: return
        open(url)
        WebViewHolder.current?.reload()
    }

    // ---------- 连接状态 ----------

    private fun handleRelayEvent(event: String, detail: String) {
        when (event) {
            "open" -> {
                relayConnected = true
                everConnected = true
                loginRequired = false
                pagePicker = false
                deviceOffline = false
                DiagnosticsLogger.get()?.event("shell.relayOpen")
                updateStatus()
            }
            "close" -> {
                relayConnected = false
                DiagnosticsLogger.get()?.event(
                    "shell.relayClose",
                    mapOf("detail" to detail.take(48))
                )
                updateStatus()
            }
            "error" -> Unit
            "login-required" -> {
                if (!loginRequired) {
                    loginRequired = true
                    DiagnosticsLogger.get()?.event("shell.loginRequired")
                }
                updateStatus()
            }
            "picker" -> {
                // 官方页停在设备选择（多台在线时会出现），需要人工点一下。
                if (!pagePicker) {
                    pagePicker = true
                    DiagnosticsLogger.get()?.event("shell.devicePicker")
                }
                updateStatus()
            }
            "device-offline" -> {
                if (!deviceOffline) {
                    deviceOffline = true
                    DiagnosticsLogger.get()?.event("shell.deviceOffline")
                }
                updateStatus()
            }
            "loaded" -> {
                if (loginRequired) loginRequired = false
                pagePicker = false
                deviceOffline = false
                updateStatus()
            }
            // S1 抓帧探针：只落日志，不改变任何行为
            "probe" -> DiagnosticsLogger.get()?.event("shell.probe", mapOf("sig" to detail.take(220)))
            "probeStats" -> DiagnosticsLogger.get()?.event("shell.probeStats", mapOf("stats" to detail.take(220)))
            "task-status" -> {
                val payload = runCatching { JSONObject(detail) }.getOrNull()
                if (payload != null) {
                    DiagnosticsLogger.get()?.event(
                        "shell.taskStatus",
                        mapOf(
                            "status" to payload.optString("status"),
                            "titleLen" to payload.optString("title").length
                        )
                    )
                    TaskNotifier.onTaskStatus(this, payload)
                }
            }
        }
    }

    /** 去掉设备相关参数，让官方页走“设备列表 → 自动选在线设备”。 */
    private fun stripDeviceParams(rawUrl: String): String = UrlPolicy.stripDeviceParams(rawUrl)

    private fun updateStatus() {
        val state = currentState()
        ShellKeepAliveService.updateStatus(this, state.notificationText)
        val banner = state.bannerText
        if (banner != null) {
            bannerView.text = banner
            bannerView.visibility = View.VISIBLE
        } else {
            bannerView.visibility = View.GONE
        }
    }

    /** 所有状态判定集中在这里，界面只认 [ShellState]。 */
    private fun currentState(): ShellState {
        val webView = WebViewHolder.current
        return when {
            loginRequired -> ShellState.LoginRequired
            pagePicker -> ShellState.DevicePicker
            deviceOffline -> ShellState.DeviceOffline
            webView == null || webView.url == null -> ShellState.Empty
            relayConnected -> ShellState.Connected
            everConnected -> ShellState.Reconnecting
            else -> ShellState.Loading
        }
    }

    /** 极简选项菜单：替代原来那排常驻按钮。 */
    private fun showMenu() {
        val level = ShellPrefs.keepAliveLevel(this)
        val levelLabel = when (level) {
            ShellPrefs.LEVEL_OFF -> "保活：关"
            ShellPrefs.LEVEL_AGGRESSIVE -> "保活：强力"
            else -> "保活：标准"
        }
        val alertsLabel = if (TaskNotifier.isEnabled(this)) "任务提醒：开" else "任务提醒：关"
        val items = arrayOf("重新扫码", "重连", levelLabel, alertsLabel, "导出日志")
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> scan()
                    1 -> reload()
                    2 -> toggleKeepAlive()
                    3 -> {
                        val next = !TaskNotifier.isEnabled(this)
                        TaskNotifier.setEnabled(this, next)
                        toast(if (next) "任务提醒已开启" else "任务提醒已关闭")
                    }
                    4 -> DiagnosticsLogger.get()?.share(this)
                }
            }
            .show()
    }

    // ---------- 扫码 / 保活 ----------

    private fun scan() {
        scanner.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setCaptureActivity(PortraitCaptureActivity::class.java)
                .setPrompt("扫描 ZCode 面板里的二维码")
                .setBeepEnabled(false)
                .setOrientationLocked(true)
        )
    }

    /**
     * 三档循环：关 → 标准（注入可见性伪装，无窗口）→ 强力（+1x1 悬浮窗）→ 关。
     */
    private fun toggleKeepAlive() {
        val next = when (ShellPrefs.keepAliveLevel(this)) {
            ShellPrefs.LEVEL_OFF -> ShellPrefs.LEVEL_BALANCED
            ShellPrefs.LEVEL_BALANCED -> ShellPrefs.LEVEL_AGGRESSIVE
            else -> ShellPrefs.LEVEL_OFF
        }
        ShellPrefs.setKeepAliveLevel(this, next)
        when (next) {
            ShellPrefs.LEVEL_OFF -> {
                stopService(Intent(this, ShellKeepAliveService::class.java))
                toast("保活已关闭")
            }
            ShellPrefs.LEVEL_BALANCED -> {
                startKeepAlive()
                toast("标准保活：页面内伪装可见，不占用悬浮窗")
            }
            else -> {
                startKeepAlive()
                if (canDrawOverlays()) {
                    toast("强力保活：后台再加 1x1 悬浮窗")
                } else {
                    toast("强力保活需要“显示在其他应用上层”，先按标准保活运行")
                    requestOverlay()
                }
            }
        }
        // 可见性伪装是随页面注入的，切换档位后重载一次让它生效/失效。
        WebViewHolder.current?.let { view ->
            if (view.url != null) view.reload()
        }
        updateStatus()
    }

    private fun startKeepAlive() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, ShellKeepAliveService::class.java)
        )
    }

    private fun requestOverlay() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        runCatching { overlayPermission.launch(intent) }
    }

    private fun canDrawOverlays(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    // ---------- 网络 ----------

    private fun registerNetworkWatch() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                DiagnosticsLogger.get()?.event("shell.networkAvailable")
                // 页面自带重连；这里只在“页面仍在但没有加载完”时补一次重载
                val webView = WebViewHolder.current ?: return
                if (webView.url == null) return
                webView.postDelayed({
                    if (webView.progress in 1..99) webView.reload()
                }, 5000)
            }
        }
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }
    }

    private fun isAllowed(rawUrl: String): Boolean = UrlPolicy.isRemote(rawUrl)

    /** 登录/授权相关的 z.ai 域名：必须留在 WebView 内，否则 OAuth state 对不上。 */
    private fun isZaiHost(host: String): Boolean = UrlPolicy.isZaiHost(host)

    private fun openExternal(url: String) {
        if (url.isBlank() || url == "about:blank") return
        val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
        DiagnosticsLogger.get()?.event("shell.openExternal", mapOf("host" to host))
        runCatching {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        runCatching {
            registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
                .launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private companion object {
        const val ACTION_RESCAN = "com.zlink.android.action.RESCAN"
        const val ACTION_RECONNECT = "com.zlink.android.action.RECONNECT"
        const val ACTION_KEEPALIVE = "com.zlink.android.action.KEEPALIVE"
        const val ACTION_LOGS = "com.zlink.android.action.LOGS"
        const val ACTION_TEST_NOTIFY = "com.zlink.android.action.TEST_NOTIFY"
        const val ACTION_TEST_VIBRATE = "com.zlink.android.action.TEST_VIBRATE"
        const val ACTION_DUMP_DOM = "com.zlink.android.action.DUMP_DOM"
    }
}
