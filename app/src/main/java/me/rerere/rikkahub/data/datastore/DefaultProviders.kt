package me.rerere.rikkahub.data.datastore

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import kotlin.uuid.Uuid

val DEFAULT_AUTO_MODEL_ID = Uuid.parse("b7055fb4-39f9-4042-a88a-0d80ed76cf08")
val DEFAULT_CODEX_PROVIDER_ID = Uuid.parse("7ce7e322-b995-4b0c-9d48-42e08dcfcdda")
val DEFAULT_GROK_PROVIDER_ID = Uuid.parse("8f3e1d20-4b6a-4c9e-a1f2-9d5c7e0b3a44")
val DEFAULT_GEMINI_OAUTH_PROVIDER_ID = Uuid.parse("2b6c1f84-73ad-4e35-b0c7-1a9e4d5f8c21")

val DEFAULT_PROVIDERS = listOf(
    ProviderSetting.AICore(
        // On-device provider sits at the top of the list so the agent's primary surface for
        // privacy-conscious / offline use is the first thing users see.
        //
        // OFF by default. The vast majority of users don't have a Pixel 8/9/10 with the
        // AICore beta enrolled, and an enabled-but-broken provider at the top of the list
        // is more confusing than a disabled-but-discoverable one. AICore-eligible users
        // flip a single toggle on the provider card to turn it on. Existing users who
        // already had it enabled keep their choice — PreferencesStore's merge only copies
        // builtIn/description/shortDescription back from the defaults, not enabled.
        enabled = false,
        builtIn = true,
        description = {
            Text("Runs Gemini Nano on-device through Android AICore. Off by default — flip the switch to enable. Requires AICore beta on a supported Pixel device.")
        },
        shortDescription = {
            Text("On-device — no API key, no network")
        },
    ),
    ProviderSetting.LiteRtLocal(
        // LiteRT-LM on-device provider. Disabled by default. Settings → Local · LiteRT
        // shows a curated picker (LiteRtCatalog) with Google AI Edge Gallery's recommended
        // models — Gemma 4 E2B / Gemma3-1B-IT / Qwen2.5-1.5B / DeepSeek-R1 distill / etc.
        // — each with the per-model sampler + length defaults Gallery curates for them.
        // The runtime mirrors Gallery's exact SDK call sequence (engine.initialize() +
        // maxNumTokens + systemInstruction via ConversationConfig + speculative decoding
        // probe via Capabilities) so on-device inference behaves the same as Gallery.
        enabled = false,
        builtIn = true,
        description = {
            Text("Runs .litertlm models on-device via LiteRT-LM. Pick a curated model from Settings → Local · LiteRT (Google AI Edge Gallery's allowlist) — no API key, no network at inference.")
        },
        shortDescription = {
            Text("On-device — LiteRT-LM")
        },
    ),
    ProviderSetting.LlamaCppLocal(
        // llama.cpp on-device provider. Disabled by default, matching LiteRT above. The
        // model catalog, settings tile and SAF picker are built in later tasks of the
        // llama.cpp model-selection plan; for now this only makes the Settings tile exist.
        enabled = false,
        builtIn = true,
        description = {
            Text("Runs GGUF models on-device via llama.cpp. No API key, no network at inference.")
        },
        shortDescription = {
            Text("On-device - llama.cpp")
        },
    ),
    // All built-in providers ship DISABLED by default. New installs start with zero
    // network-egress paths so a freshly-installed app can never make an LLM call (or
    // bill any account) until the user explicitly enables a provider AND adds an API
    // key. Existing users keep their per-provider enabled state — PreferencesStore's
    // merge only re-copies builtIn/description/shortDescription back from defaults,
    // not enabled (same pattern as the AICore default-off comment above).
    ProviderSetting.OpenAI(
        id = Uuid.parse("1eeea727-9ee5-4cae-93e6-6fb01a4d051e"),
        name = "OpenAI",
        baseUrl = "https://api.openai.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.Codex(
        id = DEFAULT_CODEX_PROVIDER_ID,
        name = "Codex",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.Grok(
        id = DEFAULT_GROK_PROVIDER_ID,
        name = "Grok",
        enabled = false,
        builtIn = true,
    ),
    ProviderSetting.GeminiOAuth(
        id = DEFAULT_GEMINI_OAUTH_PROVIDER_ID,
        name = "Gemini OAuth",
        enabled = false,
        builtIn = true,
        shortDescription = {
            Text(stringResource(R.string.gemini_provider_short_description))
        },
    ),
    ProviderSetting.Google(
        id = Uuid.parse("6ab18148-c138-4394-a46f-1cd8c8ceaa6d"),
        name = "Gemini",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.Claude(
        id = Uuid.parse("6112eb36-dc0a-5fbd-8081-7605011b67d5"),
        name = "Anthropic",
        baseUrl = "https://api.anthropic.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Claude models, straight from Anthropic") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("67cbeda1-5626-5fba-a904-7ba4f5feb31d"),
        name = "Mistral",
        baseUrl = "https://api.mistral.ai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Mistral, Codestral and Pixtral") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("2c945c89-1f7c-51dd-a4ca-fff25ee2d2ac"),
        name = "Groq",
        baseUrl = "https://api.groq.com/openai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Very fast open models; free tier") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("eb524f90-7832-595f-b35e-296564e4dbf7"),
        name = "Cerebras",
        baseUrl = "https://api.cerebras.ai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("The fastest inference; free tier") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("47e1b299-2de3-56af-92a9-e61fafe7980c"),
        name = "Together",
        baseUrl = "https://api.together.ai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Large catalogue of open models") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("4292e34c-9e33-5172-93c1-de6c5ce8ec4e"),
        name = "Fireworks",
        baseUrl = "https://api.fireworks.ai/inference/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Fast open models") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("6bcf40a6-153c-5905-b3ab-36b3e270df6a"),
        name = "DeepInfra",
        baseUrl = "https://api.deepinfra.com/v1/openai",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Cheapest open models") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("353cd604-f03c-5d30-b820-4d7e3465335f"),
        name = "Hugging Face",
        baseUrl = "https://router.huggingface.co/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("One key for many inference providers") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("f61d663a-e347-5545-ab29-01483caaf311"),
        name = "NVIDIA NIM",
        baseUrl = "https://integrate.api.nvidia.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Open models on NVIDIA; free tier") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("87c223fa-52c8-537c-bd1a-34440fee262d"),
        name = "SambaNova",
        baseUrl = "https://api.sambanova.ai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Fast large open models") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("f8e0d67c-449d-582b-ad73-fc2de6b1f79c"),
        name = "Nebius",
        baseUrl = "https://api.studio.nebius.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Open models, EU and US") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("9d83bc43-ee05-52e1-a105-de638b92f77a"),
        name = "Cohere",
        baseUrl = "https://api.cohere.ai/compatibility/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        shortDescription = { Text("Command models") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("c02660ea-103e-57e9-b542-c07e784a15dd"),
        name = "Perplexity",
        baseUrl = "https://api.perplexity.ai",
        apiKey = "",
        enabled = false,
        builtIn = true,
        models = listOf(Model(modelId = "sonar", displayName = "Sonar")),
        shortDescription = { Text("Sonar: answers grounded in live web search") },
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("f099ad5b-ef03-446d-8e78-7e36787f780b"),
        name = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/user/balance",
            resultPath = "balance_infos[0].total_balance"
        )
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("d6c4d8c6-3f62-4ca9-a6f3-7ade6b15ecc3"),
        name = "Kimi (Moonshot)",
        baseUrl = "https://api.moonshot.cn/v1",
        apiKey = "",
        // Was `enabled = true`, the lone exception to the
        // all-built-ins-ship-disabled policy above; existing users keep their own state.
        enabled = false,
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/users/me/balance",
            resultPath = "data.available_balance"
        )
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("d5734028-d39b-4d41-9841-fd648d65440e"),
        name = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/credits",
            resultPath = "data.total_credits - data.total_usage",
        )
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("386e0f29-8228-4512-affe-8fd8add82d88"),
        name = "Vercel AI Gateway",
        baseUrl = "https://ai-gateway.vercel.sh/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/credits",
            resultPath = "balance",
        )
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("3bc40dc1-b11a-46fa-863b-6306971223be"),
        name = "GLM (Zhipu)",
        baseUrl = "https://open.bigmodel.cn/api/paas/v4",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("f4f8870e-82d3-495b-9b64-d58e508b3b2c"),
        name = "StepFun",
        baseUrl = "https://api.stepfun.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("ef5d149b-8e34-404b-818c-6ec242e5c3c5"),
        name = "Hunyuan (Tencent)",
        baseUrl = "https://api.hunyuan.cloud.tencent.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("ff3cde7e-0f65-43d7-8fb2-6475c99f5990"),
        name = "xAI",
        baseUrl = "https://api.x.ai/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        useResponseApi = true,
    ),
    ProviderSetting.OpenAI(
        id = Uuid.parse("a2bafe83-eaf8-47bf-a8c7-3dd82d89f637"),
        name = "MIMO",
        baseUrl = "https://api.xiaomimimo.com/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
    ),
    // MiniMax via the Anthropic-compatible endpoint. Per Minimax docs the base
    // URL is https://api.minimax.io/anthropic; the Anthropic SDK appends
    // /v1/messages, and a probe of /anthropic/messages (no /v1) returns 404
    // while /anthropic/v1/messages returns the proper Anthropic-style 401, so
    // /anthropic/v1 is the correct baseUrl for ClaudeProvider's `${baseUrl}/messages`.
    // Using the Anthropic-compat surface instead of the OpenAI one because tool-
    // calling reliability is materially better for these models on the Anthropic
    // shape than on the OpenAI translation layer (per the minimax-m2.7
    // observations in the Telegram bot path).
    // Models list left empty to match every other built-in: user picks which
    // MiniMax model(s) they want via "+ Add new model" rather than us pinning
    // a curated subset that may go stale as the lineup evolves.
    // promptCaching defaults true on ProviderSetting.Claude but Minimax docs
    // make no mention of cache_control support; default off to avoid sending
    // headers Minimax may reject. User can flip it on if/when they confirm.
    ProviderSetting.Claude(
        id = Uuid.parse("b55716c7-e465-4666-a788-4243aab13fb3"),
        name = "MiniMax",
        baseUrl = "https://api.minimax.io/anthropic/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        promptCaching = false,
    ),
    // OpenCode Zen - the OpenCode team's model gateway. The open-model set (Kimi / GLM /
    // DeepSeek / MiniMax / Qwen / Mistral) speaks plain OpenAI-compatible chat/completions;
    // the GPT family routes to a Responses endpoint and Claude to an Anthropic-shaped one,
    // so this entry deliberately targets the chat-completions set. Models are left to the
    // user (the lineup rotates); the fetch path works from /models.
    ProviderSetting.OpenAI(
        id = Uuid.parse("01fe25f6-8f90-4ff0-9c13-d133d51e1d0e"),
        name = "OpenCode Zen",
        baseUrl = "https://opencode.ai/zen/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        description = {
            Text(
                text = buildAnnotatedString {
                    append("Pay-per-use gateway for open coding models (Kimi, GLM, DeepSeek, MiniMax, Qwen, Mistral) on the OpenAI-compatible API. Get your key: ")
                    withLink(LinkAnnotation.Url("https://opencode.ai/zen")) {
                        withStyle(SpanStyle(MaterialTheme.colorScheme.primary)) {
                            append("https://opencode.ai/zen")
                        }
                    }
                }
            )
        },
        shortDescription = {
            Text("Pay-per-use - open coding models")
        },
    ),
    // OpenCode Go - the $10/mo subscription tier of the same gateway (open models only);
    // identical API surface under /zen/go/v1.
    ProviderSetting.OpenAI(
        id = Uuid.parse("1eacd8c4-12e2-4451-811e-870f8d847686"),
        name = "OpenCode Go",
        baseUrl = "https://opencode.ai/zen/go/v1",
        apiKey = "",
        enabled = false,
        builtIn = true,
        description = {
            Text(
                text = "OpenCode Go subscription ($10/mo) for open coding models - a curated open set with weekly limits. Get your key at opencode.ai and paste it here."
            )
        },
        shortDescription = {
            Text("$10/mo - open coding models")
        },
    ),
)
