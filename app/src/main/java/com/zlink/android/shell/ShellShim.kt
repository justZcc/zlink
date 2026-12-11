package com.zlink.android.shell

/**
 * 把 assets/shell-shim.js 内联进官方页面的首屏 HTML。
 *
 * 脚本本身放在 assets 里（可读、可独立调试），这里只负责按开关替换两个标记：
 * - __KEEP_VISIBLE__：保活开启时为 true，伪装页面可见
 * - __DEBUG__：调试包为 true，附带心跳探针
 */
object ShellShim {

    fun inject(
        template: String,
        html: String,
        debug: Boolean,
        keepVisible: Boolean,
        frameProbe: Boolean
    ): String {
        val script = template
            .replace("__KEEP_VISIBLE__", if (keepVisible) "true" else "false")
            .replace("__DEBUG__", if (debug) "true" else "false")
            .replace("__FRAME_PROBE__", if (frameProbe) "true" else "false")
        val tag = "<script>$script</script>"
        val headIndex = html.indexOf("<head>", ignoreCase = true)
        if (headIndex >= 0) {
            val insertAt = headIndex + "<head>".length
            return html.substring(0, insertAt) + tag + html.substring(insertAt)
        }
        val htmlIndex = html.indexOf("<html", ignoreCase = true)
        if (htmlIndex >= 0) {
            val close = html.indexOf('>', htmlIndex)
            if (close >= 0) {
                return html.substring(0, close + 1) + tag + html.substring(close + 1)
            }
        }
        return tag + html
    }
}
