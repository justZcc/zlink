package com.zlink.android.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlPolicyTest {

    @Test
    fun `allows only zcode remote pages`() {
        assertTrue(UrlPolicy.isRemote("https://zcode.z.ai/remote/v4?app_version=4.2.0"))
        assertFalse(UrlPolicy.isRemote("http://zcode.z.ai/remote/v4"))
        assertFalse(UrlPolicy.isRemote("https://zcode.z.ai/docs"))
        assertFalse(UrlPolicy.isRemote("https://example.com/remote/v4"))
        assertFalse(UrlPolicy.isRemote("javascript:alert(1)"))
        assertFalse(UrlPolicy.isRemote("file:///etc/passwd"))
    }

    @Test
    fun `zai hosts stay inside webview`() {
        assertTrue(UrlPolicy.isZaiHost("zchat.z.ai"))
        assertTrue(UrlPolicy.isZaiHost("chat.z.ai"))
        assertTrue(UrlPolicy.isZaiHost("open.bigmodel.cn"))
        assertFalse(UrlPolicy.isZaiHost("evilz.ai"))
        assertFalse(UrlPolicy.isZaiHost("z.ai.evil.com"))
    }

    @Test
    fun `strips device params but keeps others`() {
        val input = "https://zcode.z.ai/remote/v4?app_version=4.2.0&sid=d_abc&mid=49b6&name=PC&hash=x&t=1"
        assertEquals(
            "https://zcode.z.ai/remote/v4?app_version=4.2.0",
            UrlPolicy.stripDeviceParams(input)
        )
        assertEquals(
            "https://zcode.z.ai/remote/v4",
            UrlPolicy.stripDeviceParams("https://zcode.z.ai/remote/v4")
        )
        assertEquals(
            "https://zcode.z.ai/remote/v4?app_version=4.2.0",
            UrlPolicy.stripDeviceParams("https://zcode.z.ai/remote/v4?sid=a&app_version=4.2.0#frag")
        )
    }

    @Test
    fun `parses open deep link`() {
        val encoded = "https%3A%2F%2Fzcode.z.ai%2Fremote%2Fv4%3Fapp_version%3D4.2.0"
        assertEquals(
            "https://zcode.z.ai/remote/v4?app_version=4.2.0",
            UrlPolicy.openTarget("zlink://open?u=$encoded")
        )
        assertNull(UrlPolicy.openTarget("zlink://pair?b=http://x"))
        assertNull(UrlPolicy.openTarget("https://zcode.z.ai/remote/v4"))
    }
}
