# Live model metadata

Model capabilities drift faster than any hardcoded table. This layer pulls
authoritative metadata from [models.dev](https://models.dev) (225+ providers,
context windows, prices, modalities) and overlays it onto models that lack it.

## Rules

- **Fill never override.** models.dev values only fill fields that are empty
  (context length, output limit, pricing, cached-prompt price). Anything the
  user typed, the registry baked in, or the provider returned from its own API
  always wins.
- **Last good snapshot wins.** A failed refresh keeps the previous snapshot; the
  cache is considered stale after 7 days (badge shows the date either way).
- **Offline-first.** No network on the startup path: refresh runs only when the
  cache is stale, in the background, and failures are silent.

## What it feeds

- Auto-compaction budgets and the PERCENT trigger (`Settings.resolveContextLength`),
  replacing the coarse fallback for models with no explicit context length.
- The model picker: rows show context + price badges when known.
- Cost analytics: prices land on `Model.pricePrompt/Completion/CachedPromptPerToken`
  (USD per token, converted from models.dev's per-million prices at apply time).

## Controls

Settings -> Model -> **Model metadata**: cache status (count + fetch date),
Refresh now, and an auto-refresh toggle (default on).

## Where things live

- Fetch + projection: `data/ai/metadata/ModelsDevClient.kt` (browser-ish UA,
  defensive parse, unknown shapes ignored).
- Provider name mapping: `ModelsDevProviderMap.kt` (app provider name ->
  models.dev key; unmapped providers simply get no metadata).
- Cache: `ModelMetadataStore` (`filesDir/model_metadata.json`; corrupt boots
  empty, mirrors into `ModelMetadataRuntime` for the picker).
- Apply: `ModelMetadataApply.kt` (`withMetadata` = fill-never-override).
