package me.rerere.rikkahub.videogen

import me.rerere.videogen.provider.VideoGenerationProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * X6: a key from MiniMax's or Alibaba Cloud's international site works once he picks
 * International. Fix round 1, m10: the region is a choice that maps only to the hosts in each
 * vendor's docs; anything else stored (a typo, a pasted host) is never used.
 */
class VideoGenBaseUrlTest {

    private fun config(provider: VideoGenProvider, stored: String?) = VideoGenConfig(
        provider = provider,
        apiKeys = mapOf(provider to "k"),
        baseUrls = stored?.let { mapOf(provider to it) }.orEmpty(),
    )

    private fun baseUrl(provider: VideoGenProvider, stored: String?) = config(provider, stored).toProviderSetting()!!.baseUrl

    @Test
    fun baseUrlOverrideUsed() {
        assertEquals("https://api.minimax.io/v2", baseUrl(VideoGenProvider.MINIMAX, VideoGenProvider.MINIMAX.internationalBaseUrl))
        assertEquals("https://dashscope-intl.aliyuncs.com/api/v1", baseUrl(VideoGenProvider.ALIYUN, VideoGenProvider.ALIYUN.internationalBaseUrl))
    }

    @Test
    fun `mainland is the documented mainland host`() {
        assertEquals("https://api.minimax.cn/v2", baseUrl(VideoGenProvider.MINIMAX, null))
        assertEquals("https://api.minimax.cn/v2", baseUrl(VideoGenProvider.MINIMAX, ""))
        assertEquals("https://dashscope.aliyuncs.com/api/v1", baseUrl(VideoGenProvider.ALIYUN, null))
    }

    @Test
    fun `an undocumented host is never used`() {
        listOf("https://evil.example/v2", "http://api.minimax.io/v2", "https://api.minimax.io.evil.example/v2", "https://api.minimax.io/v2/../x")
            .forEach { stored -> assertEquals(stored, "https://api.minimax.cn/v2", baseUrl(VideoGenProvider.MINIMAX, stored)) }
        assertEquals("https://dashscope.aliyuncs.com/api/v1", baseUrl(VideoGenProvider.ALIYUN, "https://dashscope-intl.aliyuncs.com.example.net/api/v1"))
        assertEquals("a vendor without regions keeps its own", VideoGenerationProviderSetting.Runway().baseUrl, baseUrl(VideoGenProvider.RUNWAY, "https://elsewhere.example/v1"))
    }
}
