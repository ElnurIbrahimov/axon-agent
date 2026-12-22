package me.rerere.rikkahub.videogen

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.datastore.secure.PreferencesEncryptionMigrator
import me.rerere.rikkahub.data.datastore.secure.encryptedPreferencesDataStore
import me.rerere.videogen.image.ImageGenerationProviderSetting
import me.rerere.videogen.music.MusicGenerationProviderSetting
import me.rerere.videogen.provider.VideoGenerationProviderSetting

private val Context.videoGenDataStore by encryptedPreferencesDataStore(name = "video_gen")

/** 2026-10-03 security pass - startup rewrap hook; idempotent, see [PreferencesEncryptionMigrator]. */
internal suspend fun migrateVideoGenStoreToEncrypted(context: Context) =
    PreferencesEncryptionMigrator.migrateStoreEncryption(context.videoGenDataStore)

/**
 * Video generation provider selection. [storageKey] is persisted; display names and the
 * default models mirror the :videogen module's own defaults so an empty model field keeps
 * working out of the box.
 */
enum class VideoGenProvider(
    val storageKey: String,
    val displayName: String,
    val defaultModel: String,
    /**
     * The base URL a key from the vendor's international site needs. Only hosts the vendors' docs
     * name: MiniMax's international API reference lists https://api.minimax.io (POST
     * /v2/video_generation); Alibaba Cloud names dashscope-intl.aliyuncs.com as Singapore's domain.
     * Null: the vendor has no regions here.
     */
    val internationalBaseUrl: String? = null,
    /**
     * The mainland China base URL, from the same docs: MiniMax's Chinese API reference lists
     * https://api.minimax.cn; Alibaba Cloud names dashscope.aliyuncs.com as Beijing's domain.
     */
    val mainlandBaseUrl: String? = null,
) {
    MINIMAX("minimax", "MiniMax", "MiniMax-H3", "https://api.minimax.io/v2", "https://api.minimax.cn/v2"),
    ALIYUN("aliyun", "Aliyun \u00b7 Wan", "wan3.0-video", "https://dashscope-intl.aliyuncs.com/api/v1", "https://dashscope.aliyuncs.com/api/v1"),
    VOLCENGINE("volcengine", "Volcengine \u00b7 Seedance", "doubao-seedance-2-0-260128"),
    RUNWAY("runway", "Runway", "gen4.5"),
    LUMA("luma", "Luma \u00b7 Dream Machine", "ray-2"),
    FAL("fal", "fal \u00b7 Kling, Veo, Wan and more", "fal-ai/kling-video/v3/pro/text-to-video"),
}

/** Snapshot of the video generation configuration. Keys are plaintext (same as the
 *  telegram_bot store); the store is credential-gated in backups. */
data class VideoGenConfig(
    val provider: VideoGenProvider = VideoGenProvider.MINIMAX,
    val apiKeys: Map<VideoGenProvider, String> = emptyMap(),
    val models: Map<VideoGenProvider, String> = emptyMap(),
    /** The region he picked, stored as its base URL: [VideoGenProvider.internationalBaseUrl] or empty (mainland). */
    val baseUrls: Map<VideoGenProvider, String> = emptyMap(),
) {
    fun modelFor(provider: VideoGenProvider): String =
        models[provider]?.takeIf { it.isNotBlank() } ?: provider.defaultModel

    /** Whether he picked the international site for [provider]. */
    fun isInternational(provider: VideoGenProvider): Boolean =
        provider.internationalBaseUrl != null && baseUrls[provider]?.trim()?.trimEnd('/') == provider.internationalBaseUrl

    /**
     * The base URL for [provider]'s region: international or mainland, both from the vendor's docs.
     * Anything else stored (a typo, a pasted host) is never used: it reads as mainland. Null for a
     * vendor without regions.
     */
    fun baseUrlFor(provider: VideoGenProvider): String? =
        if (isInternational(provider)) provider.internationalBaseUrl else provider.mainlandBaseUrl

    fun apiKeyFor(provider: VideoGenProvider): String = apiKeys[provider].orEmpty()

    fun isProviderConfigured(provider: VideoGenProvider): Boolean = apiKeyFor(provider).isNotBlank()

    /** Module-side setting for [provider], or null when no API key is configured. */
    fun toProviderSetting(provider: VideoGenProvider = this.provider): VideoGenerationProviderSetting? {
        val key = apiKeyFor(provider)
        if (key.isBlank()) return null
        val model = modelFor(provider)
        return when (provider) {
            VideoGenProvider.MINIMAX -> VideoGenerationProviderSetting.MiniMax(apiKey = key, model = model)
                .let { setting -> baseUrlFor(provider)?.let { setting.copy(baseUrl = it) } ?: setting }
            VideoGenProvider.ALIYUN -> VideoGenerationProviderSetting.Aliyun(apiKey = key, model = model)
                .let { setting -> baseUrlFor(provider)?.let { setting.copy(baseUrl = it) } ?: setting }
            VideoGenProvider.VOLCENGINE -> VideoGenerationProviderSetting.Volcengine(apiKey = key, model = model)
            VideoGenProvider.RUNWAY -> VideoGenerationProviderSetting.Runway(apiKey = key, model = model)
            VideoGenProvider.LUMA -> VideoGenerationProviderSetting.Luma(apiKey = key, model = model)
            VideoGenProvider.FAL -> VideoGenerationProviderSetting.Fal(apiKey = key, model = model)
        }
    }
}

/** An image or music service the app can call with the owner's key. */
interface MediaService {
    val storageKey: String
    val displayName: String
    val defaultModel: String
    /** Where to get a key, shown under the key field. */
    val keyHint: String
}

/** Dedicated image services for generate_image. None selected = the chat image model. */
enum class ImageGenProvider(
    override val storageKey: String,
    override val displayName: String,
    override val defaultModel: String,
    override val keyHint: String,
) : MediaService {
    FLUX("flux", "FLUX \u00b7 Black Forest Labs", "flux-2-pro-preview", "dashboard.bfl.ai"),
    IDEOGRAM("ideogram", "Ideogram", "ideogram-3", "ideogram.ai/manage-api"),
    RECRAFT("recraft", "Recraft", "recraftv4_1", "recraft.ai/profile/api"),
    STABILITY("stability", "Stability AI", "ultra", "platform.stability.ai/account/keys"),
    FAL("fal", "fal \u00b7 any model", "fal-ai/flux/schnell", "fal.ai/dashboard/keys"),
    REPLICATE("replicate", "Replicate \u00b7 any model", "black-forest-labs/flux-schnell", "replicate.com/account/api-tokens"),
}

/** One media kind's keys, models and chosen service, stored under [prefix] in the video_gen store. */
class MediaKind<P : MediaService>(val prefix: String, val entries: List<P>)

val IMAGE_MEDIA = MediaKind("image", ImageGenProvider.entries)

/** Music services for generate_music. None selected = the tool explains how to set one up. */
enum class MusicGenProvider(
    override val storageKey: String,
    override val displayName: String,
    override val defaultModel: String,
    override val keyHint: String,
) : MediaService {
    ELEVENLABS("elevenlabs", "ElevenLabs Music", "music_v2_5", "elevenlabs.io/app/settings/api-keys"),
    LYRIA("lyria", "Google Lyria", "lyria-3-clip-preview", "aistudio.google.com/apikey"),
    STABLE_AUDIO("stable_audio", "Stable Audio \u00b7 Stability AI", "stable-audio-2.5", "platform.stability.ai/account/keys"),
}

val MUSIC_MEDIA = MediaKind("music", MusicGenProvider.entries)

/** The chosen music service with its key, or null when none is chosen or it has no key. */
fun MediaGenConfig<MusicGenProvider>.musicSetting(): MusicGenerationProviderSetting? {
    val chosen = provider ?: return null
    val key = apiKeyFor(chosen).takeIf { it.isNotBlank() } ?: return null
    val model = modelFor(chosen)
    return when (chosen) {
        MusicGenProvider.ELEVENLABS -> MusicGenerationProviderSetting.ElevenLabs(key, model)
        MusicGenProvider.LYRIA -> MusicGenerationProviderSetting.Lyria(key, model)
        MusicGenProvider.STABLE_AUDIO -> MusicGenerationProviderSetting.StableAudio(key, model)
    }
}

data class MediaGenConfig<P : MediaService>(
    /** The service in use; null means none chosen. */
    val provider: P? = null,
    val apiKeys: Map<P, String> = emptyMap(),
    val models: Map<P, String> = emptyMap(),
) {
    fun apiKeyFor(provider: P): String = apiKeys[provider].orEmpty()
    fun modelFor(provider: P): String = models[provider]?.takeIf { it.isNotBlank() } ?: provider.defaultModel
}

/** The chosen image service with its key, or null when none is chosen or it has no key. */
fun MediaGenConfig<ImageGenProvider>.imageSetting(): ImageGenerationProviderSetting? {
    val chosen = provider ?: return null
    val key = apiKeyFor(chosen).takeIf { it.isNotBlank() } ?: return null
    val model = modelFor(chosen)
    return when (chosen) {
        ImageGenProvider.FLUX -> ImageGenerationProviderSetting.Flux(key, model)
        ImageGenProvider.IDEOGRAM -> ImageGenerationProviderSetting.Ideogram(key, model)
        ImageGenProvider.RECRAFT -> ImageGenerationProviderSetting.Recraft(key, model)
        ImageGenProvider.STABILITY -> ImageGenerationProviderSetting.Stability(key, model)
        ImageGenProvider.FAL -> ImageGenerationProviderSetting.Fal(key, model)
        ImageGenProvider.REPLICATE -> ImageGenerationProviderSetting.Replicate(key, model)
    }
}

class VideoGenPreferences(
    context: Context,
    /** The app's sealed file; a test hands in one in memory. */
    private val store: DataStore<Preferences> = context.videoGenDataStore,
) : me.rerere.rikkahub.data.ai.media.MediaCaps {

    fun configFlow(): Flow<VideoGenConfig> = store.data.map { prefs ->
        VideoGenConfig(
            provider = VideoGenProvider.entries.firstOrNull { it.storageKey == prefs[providerKey] }
                ?: VideoGenProvider.MINIMAX,
            apiKeys = VideoGenProvider.entries.associateWith { prefs[apiKeyKey(it)].orEmpty() },
            models = VideoGenProvider.entries.associateWith { prefs[modelKey(it)].orEmpty() },
            baseUrls = VideoGenProvider.entries.associateWith { prefs[baseUrlKey(it)].orEmpty() },
        )
    }

    suspend fun current(): VideoGenConfig = configFlow().first()

    suspend fun setProvider(provider: VideoGenProvider) {
        store.edit { it[providerKey] = provider.storageKey }
    }

    suspend fun setApiKey(provider: VideoGenProvider, apiKey: String) {
        store.edit { it[apiKeyKey(provider)] = apiKey }
    }

    suspend fun setModel(provider: VideoGenProvider, model: String) {
        store.edit { it[modelKey(provider)] = model }
    }

    suspend fun setBaseUrl(provider: VideoGenProvider, baseUrl: String) {
        store.edit { it[baseUrlKey(provider)] = baseUrl }
    }

    /** His daily caps by kind ("image", "video", "music"); a kind he left empty is absent (no limit), 0 allows none. */
    fun dailyCapsFlow(): Flow<Map<String, Int>> = store.data.map { prefs ->
        me.rerere.rikkahub.data.ai.media.MediaLedger.KINDS
            .mapNotNull { kind -> prefs[dailyCapKey(kind)]?.trim()?.toIntOrNull()?.takeIf { it >= 0 }?.let { kind to it } }
            .toMap()
    }

    override suspend fun dailyCap(kind: String): Int? = dailyCapsFlow().first()[kind]

    /** [cap] paid outputs of [kind] a day; 0 allows none, null removes the cap. */
    suspend fun setDailyCap(kind: String, cap: Int?) {
        store.edit { prefs ->
            if (cap == null || cap < 0) prefs.remove(dailyCapKey(kind)) else prefs[dailyCapKey(kind)] = cap.toString()
        }
    }

    // ---- image and music services: same encrypted, backup-gated store, own key names ----

    fun <P : MediaService> mediaConfigFlow(kind: MediaKind<P>): Flow<MediaGenConfig<P>> = store.data.map { prefs ->
        MediaGenConfig(
            provider = kind.entries.firstOrNull { it.storageKey == prefs[mediaKey(kind, "provider")] },
            apiKeys = kind.entries.associateWith { prefs[mediaKey(kind, "api_key_${it.storageKey}")].orEmpty() },
            models = kind.entries.associateWith { prefs[mediaKey(kind, "model_${it.storageKey}")].orEmpty() },
        )
    }

    suspend fun <P : MediaService> mediaConfig(kind: MediaKind<P>): MediaGenConfig<P> = mediaConfigFlow(kind).first()

    /** Chooses [provider] for [kind]; null goes back to none. */
    suspend fun <P : MediaService> setMediaProvider(kind: MediaKind<P>, provider: P?) {
        store.edit { prefs ->
            if (provider == null) prefs.remove(mediaKey(kind, "provider")) else prefs[mediaKey(kind, "provider")] = provider.storageKey
        }
    }

    suspend fun <P : MediaService> setMediaApiKey(kind: MediaKind<P>, provider: P, apiKey: String) {
        store.edit { it[mediaKey(kind, "api_key_${provider.storageKey}")] = apiKey }
    }

    suspend fun <P : MediaService> setMediaModel(kind: MediaKind<P>, provider: P, model: String) {
        store.edit { it[mediaKey(kind, "model_${provider.storageKey}")] = model }
    }

    /** Every media entry ([mediaEntriesOf]), for the portable backup snapshot. */
    suspend fun mediaEntries(): Map<String, String> = mediaEntriesOf(store.data.first().asMap().mapKeys { it.key.name })

    /** Restores [entries] from a snapshot; only media names are accepted ([allowedMediaEntries]). */
    suspend fun applyMediaEntries(entries: Map<String, String>) {
        val allowed = allowedMediaEntries(entries)
        if (allowed.isEmpty()) return
        store.edit { prefs -> allowed.forEach { (name, value) -> prefs[stringPreferencesKey(name)] = value } }
    }

    private companion object {
        fun mediaKey(kind: MediaKind<*>, name: String) = stringPreferencesKey("${kind.prefix}_$name")
        val providerKey = stringPreferencesKey("provider")
        fun apiKeyKey(provider: VideoGenProvider) = stringPreferencesKey("api_key_${provider.storageKey}")
        fun modelKey(provider: VideoGenProvider) = stringPreferencesKey("model_${provider.storageKey}")
        fun baseUrlKey(provider: VideoGenProvider) = stringPreferencesKey("base_url_${provider.storageKey}")
        fun dailyCapKey(kind: String) = stringPreferencesKey("daily_cap_$kind")
    }
}

/**
 * The video_gen store's entries a credentials snapshot carries besides the video keys and models
 * (PortableCredentials.VideoGenSnapshot.media): the image and music services, the video region
 * (base_url_<provider>) and the daily media caps (daily_cap_<kind>). These live only in this
 * sealed store, so a reinstall without them drops the caps and sends MiniMax back to Mainland.
 */
private val MEDIA_PREFIXES = listOf("image_", "music_", "base_url_", "daily_cap_")

/** The media entries of [all] (the store's names and values), blanks left out. */
internal fun mediaEntriesOf(all: Map<String, Any?>): Map<String, String> = all
    .filterKeys { name -> MEDIA_PREFIXES.any { name.startsWith(it) } }
    .mapNotNull { (name, value) -> (value as? String)?.takeIf { it.isNotBlank() }?.let { name to it } }
    .toMap()

/** The entries of a restored snapshot that may be written back: media names only. */
internal fun allowedMediaEntries(entries: Map<String, String>): Map<String, String> =
    entries.filterKeys { name -> MEDIA_PREFIXES.any { name.startsWith(it) } }
