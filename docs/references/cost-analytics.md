# Cost analytics and budget alerts

Token usage was always recorded per message; this surface turns it into money and
warns before a runaway conversation burns a budget.

## What the stats page shows

- **Today / This month / All time** USD cards. `-` means nothing priceable was
  recorded in that window (no more guessing a number).
- **Last 30 days**: a bar per day, with the period total and a footnote.
- **Top models by spend**: token totals included; models without prices still
  appear with `-` so their token volume stays visible.
- **Most expensive chats**: top 10 conversations by spend; tapping a row opens
  that conversation.
- **Background work**: model calls made outside a chat turn (chat titles,
  research, the journal and workflow checks, memory, summaries, planning,
  translation, reading images, the panel), per kind: calls, tokens and cost.
  They also count in every total above, and the ones tied to a chat count in
  that chat's spend.

## How a cost is computed

Per (day, conversation, model) bucket, in priority order:

1. **Provider-reported cost** (`usage.cost`, e.g. OpenRouter) - always wins, exact.
2. **Live metadata prices** - models.dev prices applied fill-never-override to the
   Model by the metadata layer (see `model-metadata.md`); user and registry prices
   take precedence over models.dev.
3. **Unpriceable** - renders `-`; the bucket is excluded from USD sums instead of
   being invented.

Cached prompt tokens are split from fresh input and priced at the model's
cache-read price when known. When only the full input price is known they are
priced at that rate and the row is marked `*` (estimated). This keeps DeepSeek /
OpenAI-style cache discounts honest instead of overstating spend.

## Budget alerts

Assistants can carry a soft cap and a hard cap (Request tab -> Token budget). You
get **one notification per crossing per conversation**:

- soft cap crossed -> warning;
- hard cap crossed -> exceeded;
- usage falls back under the soft cap (you raised caps, or deleted messages) ->
  state resets and the next crossing re-announces.

State lives in `filesDir/cost/budget_alerts.json` (not backed up; it only
suppresses duplicate alerts). Alerts are informational - the actual hard stop /
soft pressure behavior of `check_token_usage` is unchanged.

## Where things live

- Aggregation: `MessageNodeDAO.getMessageStats`, one SQLite `json_each` pass over
  every stored message grouped by (day, chat, model); `messageTokenStats`,
  `messageCountPerDay` and `messageCostBuckets` turn its rows into the totals, the
  activity map and the cost buckets. The androidTest `MessageNodeStatsTest` checks
  it against the three separate queries it replaced.
- Speed: `MessageStatsMemory` keeps the last read while the app runs and reads again
  only after Room reports a write to `message_node` or `ConversationEntity` (a
  chat's `update_at` misses room turns and in-place rewrites). A repeat visit shows
  the last numbers at once, with a thin progress bar while they refresh.
- Background calls: `generateBackgroundText` books each call in
  `BackgroundUsageLedger` (table `background_usage`, schema v57: day, kind,
  chat, model id -> calls, tokens, provider-reported cost); `StatsVM` merges
  the rows into the cost buckets (`backgroundBuckets`).
- Math: `CostEngine` (pure; provider cost > local prices > `-`).
- Wiring: `StatsVM` (loads buckets + resolves models from Settings).
- Alerts: `BudgetAlertEvaluator` + `BudgetAlertStateStore`, posted from
  `ChatService` after a completed turn.

## Cache saved (estimated)

The stats page also shows an estimated **Cache saved** figure: when a provider reports
cache-read tokens and prices for both cache reads and writes are known, the difference is
summed per model and shown as money. It is hidden entirely when either price is unknown -
the figure is never invented.
