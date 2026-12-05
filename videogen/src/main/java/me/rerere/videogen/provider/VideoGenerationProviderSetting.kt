package me.rerere.videogen.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class VideoGenerationProviderSetting {
    abstract val apiKey: String
    abstract val baseUrl: String
    abstract val model: String

    @Serializable
    @SerialName("aliyun")
    data class Aliyun(
        override val apiKey: String = "",
        override val baseUrl: String = "https://dashscope.aliyuncs.com/api/v1",
        override val model: String = "wan3.0-video",
    ) : VideoGenerationProviderSetting()

    @Serializable
    @SerialName("volcengine")
    data class Volcengine(
        override val apiKey: String = "",
        override val baseUrl: String = "https://ark.cn-beijing.volces.com/api/v3",
        override val model: String = "doubao-seedance-2-0-260128",
    ) : VideoGenerationProviderSetting()

    @Serializable
    @SerialName("minimax")
    data class MiniMax(
        override val apiKey: String = "",
        override val baseUrl: String = "https://api.minimaxi.com/v2",
        override val model: String = "MiniMax-H3",
    ) : VideoGenerationProviderSetting()

    @Serializable
    @SerialName("runway")
    data class Runway(
        override val apiKey: String = "",
        override val baseUrl: String = "https://api.dev.runwayml.com/v1",
        override val model: String = "gen4.5",
    ) : VideoGenerationProviderSetting()

    @Serializable
    @SerialName("luma")
    data class Luma(
        override val apiKey: String = "",
        override val baseUrl: String = "https://api.lumalabs.ai/dream-machine/v1",
        override val model: String = "ray-2",
    ) : VideoGenerationProviderSetting()

    /** Any video model fal hosts, by its id (owner/app/path). */
    @Serializable
    @SerialName("fal")
    data class Fal(
        override val apiKey: String = "",
        override val baseUrl: String = "https://queue.fal.run",
        override val model: String = "fal-ai/kling-video/v3/pro/text-to-video",
    ) : VideoGenerationProviderSetting()
}
