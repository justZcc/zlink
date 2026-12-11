package com.zlink.android.shell

import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout

/**
 * 全局唯一的 WebView 持有者。
 *
 * 页面在 Activity 里和 1x1 透明悬浮窗之间来回搬家，但实例不销毁、不重新加载，
 * 这样官方页面不会被判定为“隐藏”而把 relay socket 挂起。
 */
object WebViewHolder {

    var current: WebView? = null
        private set

    private var overlayRoot: FrameLayout? = null
    private var windowManager: WindowManager? = null

    fun get(context: Context, configure: (WebView) -> Unit): WebView {
        current?.let { return it }
        // 必须用 Activity context：application context 创建的 WebView 拿不到输入焦点，
        // 页面会点不动（登录按钮、输入框都失效）。
        val created = WebView(context).apply {
            setBackgroundColor(0xFF161616.toInt())
            isFocusable = true
            isFocusableInTouchMode = true
            configure(this)
        }
        current = created
        return created
    }

    fun reset() {
        detachFromOverlay()
        current?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            runCatching { view.destroy() }
        }
        current = null
    }

    /** 切后台：把同一个 WebView 放进 1x1 透明悬浮窗，保持“可见”。 */
    fun attachToOverlay(context: Context) {
        val view = current ?: return
        if (overlayRoot != null) return
        val wm = context.getSystemService(WindowManager::class.java) ?: return

        val root = FrameLayout(context)
        (view.parent as? ViewGroup)?.removeView(view)
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            x = 0
            y = 0
            alpha = 0.01f
        }

        runCatching {
            wm.addView(root, params)
            overlayRoot = root
            windowManager = wm
        }
    }

    fun detachFromOverlay() {
        val root = overlayRoot ?: return
        val view = current
        runCatching {
            if (view != null && view.parent === root) root.removeView(view)
            windowManager?.removeView(root)
        }
        overlayRoot = null
        windowManager = null
    }

    fun isInOverlay(): Boolean = overlayRoot != null

    fun visibilityHint(view: View): String = if (overlayRoot != null) "overlay" else "activity"
}
