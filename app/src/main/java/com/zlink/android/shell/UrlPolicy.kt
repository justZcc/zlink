package com.zlink.android.shell

import java.net.URI
import java.net.URLDecoder

/**
 * 与 URL 相关的判断集中在这里，便于单测：
 * - 只允许 zcode.z.ai 的 /remote 页面进入 WebView
 * - 登录相关域名（*.z.ai / bigmodel.cn）留在 WebView 内
 * - 打开页面前去掉 sid/mid，让官方页自己选在线设备
 * - 解析 zlink://open?u= 深链
 */
object UrlPolicy {

    private val DEVICE_PARAMS = setOf("sid", "mid", "name", "hash", "t")

    fun isRemote(raw: String): Boolean {
        val uri = parse(raw) ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host.orEmpty().lowercase()
        if (host != "zcode.z.ai" && !host.endsWith(".zcode.z.ai")) return false
        return uri.path.orEmpty().contains("/remote")
    }

    fun isZaiHost(host: String): Boolean {
        val h = host.lowercase()
        return h == "z.ai" || h.endsWith(".z.ai") ||
            h == "bigmodel.cn" || h.endsWith(".bigmodel.cn")
    }

    fun stripDeviceParams(raw: String): String {
        val q = raw.indexOf('?')
        if (q < 0) return raw
        val hash = raw.indexOf('#').let { if (it >= 0) it else raw.length }
        val base = raw.substring(0, q)
        val queryEnd = minOf(hash, raw.length)
        val query = raw.substring(q + 1, queryEnd)
        val kept = query.split('&')
            .filter { it.isNotBlank() }
            .filter { part ->
                val key = decode(part.substringBefore('='))
                key !in DEVICE_PARAMS
            }
        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }

    /** zlink://open?u=<官方URL> -> 目标 URL；不是该形式返回 null。 */
    fun openTarget(raw: String): String? {
        val uri = parse(raw) ?: return null
        if (!uri.scheme.equals("zlink", ignoreCase = true)) return null
        if (!uri.host.equals("open", ignoreCase = true)) return null
        val query = uri.rawQuery ?: return null
        val value = query.split('&')
            .firstOrNull { it.startsWith("u=") }
            ?.substring(2)
            ?: return null
        return decode(value).takeIf { it.isNotBlank() }
    }

    private fun parse(raw: String): URI? = runCatching { URI(raw.trim()) }.getOrNull()

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}
