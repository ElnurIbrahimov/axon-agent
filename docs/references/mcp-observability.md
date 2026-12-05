# MCP observability (fork feature)

Device-local diagnostics for MCP servers. Everything lives in **one JSON document**:

```
<filesDir>/mcp/telemetry.json
```

It is **excluded from backups** on purpose — same policy as the request-log ring. It is a
diagnostics surface, not user data.

## What is recorded

Per server:

- connect / error / reconnect counters, last connected-at, last error (timestamp + message,
  capped at 300 chars);
- call count, failure count, calls today (resets at local midnight);
- a rolling ring of the last 100 call latencies (ms) → p50 shown in the UI;
- an uptime proxy: connects ÷ (connects + errors).

Per tool (`<serverId>/<toolName>`): call count, failure count, total ms (→ average), last
call time and outcome. Plus a ring of the **last 200 calls** (newest first): timestamp,
server, tool, ok/fail, duration, error summary, the calling conversation/assistant when the
call came from a chat, and a **redacted ≤200-char argument digest**.

### What is *never* recorded

- Request or response bodies.
- Unredacted arguments: values whose key looks credential-shaped (`apikey`, `token`,
  `password`, `secret`, `authorization`, …) are masked to `***` before the digest is stored
  (shared `SecretRedaction`).
- Anything about other apps or other providers. This file is MCP-only.

## Where to look

- **Settings → MCP** — each server row shows a compact line (`p50 120 ms · 3 calls today ·
  1 failed`) once anything has been recorded, plus a chart-icon button that opens the
  **server detail screen**.
- **Server detail** — live status, counters, per-tool table, and the recent-call audit
  trail with All / Failures filters. Records with a conversation link offer *Open
  conversation*; every record can be copied. *Clear telemetry* wipes the document (confirm
  dialog); *Resync* forces a reconnect (resets backoff).

## Lifecycle counters without touching the connection machine

Connect/error/reconnect counters ride the status store's own emissions — consecutive
snapshots are diffed by a pure helper (`McpStatusTransitions`) so instrumentation can never
affect connection behaviour. Duplicate states (Connected → Connected, same error twice,
same reconnect attempt twice) are suppressed.

## HTTP-level logging (separate surface)

The MCP OkHttp client installs the same `RequestLoggingInterceptor` as the provider client.
While **request logging is enabled** (Log page toggle, off by default) OAuth token
exchanges and Streamable HTTP calls appear in the request-log ring with URL, method,
headers, response code and duration — bodies follow the existing debug-gated policy and
header values are redacted.

## Failure policy

Telemetry must never break a tool call or app startup:

- a corrupt or missing file boots an empty snapshot;
- writes are best-effort (atomic temp + replace; a direct-write fallback covers Windows
  rename semantics) and report failures through an injected `onError` hook (`Log.w` in
  production, silent in tests);
- the in-memory snapshot stays authoritative for the session either way.
