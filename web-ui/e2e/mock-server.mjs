// A small stand-in for the phone's web API, for the Playwright flows (e2e/*.spec.ts).
//
// It serves the JSON fixtures in e2e/fixtures/ and scripted event streams shaped like the real
// server's (app/src/main/java/me/rerere/rikkahub/web/): /api/events (settings, then folders,
// heartbeats) and /api/conversations/{id}/stream (a snapshot, then a node_update per changed node).
// It keeps its state in memory; the flows drive and inspect it through /__e2e/*:
//   POST /__e2e/reset              fresh fixtures, nothing recorded
//   GET  /__e2e/requests           every /api request so far: [{ method, path, query, body, headers }]
//   POST /__e2e/scenario           { reply, intervalMs }: how the next replies stream
//   POST /__e2e/confirm/{id}       { approved }: the phone's answer to a device confirmation
//   POST /__e2e/drop-streams       { holdMs, append: { conversationId, text } }: cut every open
//                                  stream (as a lost Wi-Fi would), refuse new ones for holdMs, and
//                                  change the chat meanwhile
//
// No dependencies: `node e2e/mock-server.mjs` (E2E_API_PORT, default 4517).

import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const PORT = Number(process.env.E2E_API_PORT ?? 4517);
const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), "fixtures");
/** The sign-in the flows type (e2e/support.ts has the same two). */
const PASSWORD = "open sesame";
const PAIRING_CODE = "246810";
/** A sign-in the flows that are not about signing in start with. */
const SEEDED_TOKEN = "e2e-token";

const fixture = (name) => JSON.parse(readFileSync(join(FIXTURES, name), "utf8"));
/** The server-written contract fixtures (B8c, WebContractFixturesTest): the crew chat comes from there. */
const CONTRACT = join(dirname(fileURLToPath(import.meta.url)), "..", "test", "fixtures", "contract");
const contract = (name) => JSON.parse(readFileSync(join(CONTRACT, name), "utf8"));
const isCrew = (conversation) => (conversation.participants ?? []).length > 0;

let state;

function reset() {
  state = {
    settings: fixture("settings.json"),
    conversations: new Map(
      [...fixture("conversations.json"), contract("crew-chat.json")].map((conversation) => [conversation.id, conversation]),
    ),
    memories: fixture("memories.json"),
    folders: [],
    tokens: new Set([SEEDED_TOKEN]),
    confirmations: new Map(),
    requests: [],
    scenario: { reply: "Hello from the phone. The weekend looks sunny.", intervalMs: 60 },
    replies: new Map(),
    conversationStreams: new Map(),
    eventStreams: new Set(),
    refuseStreamsUntil: 0,
    nextId: 1,
  };
}
reset();

// ---- helpers ----

function send(res, status, body, headers = {}) {
  res.writeHead(status, { "content-type": "application/json", ...headers });
  res.end(body === undefined ? "" : JSON.stringify(body));
}

const error = (res, status, message, extra = {}) => send(res, status, { error: message, code: status, ...extra });

async function readBody(req) {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const text = Buffer.concat(chunks).toString("utf8");
  if (!text) return undefined;
  try {
    return JSON.parse(text);
  } catch {
    return text;
  }
}

const now = () => Date.now();
const newId = (prefix) => `${prefix}-${state.nextId++}`;
const clone = (value) => JSON.parse(JSON.stringify(value));

function conversationDto(conversation) {
  const { childCost: _childCost, ...dto } = conversation;
  return clone(dto);
}

function listDto(conversation) {
  return {
    id: conversation.id,
    assistantId: conversation.assistantId,
    title: conversation.title,
    isPinned: conversation.isPinned,
    folderId: conversation.folderId ?? null,
    createAt: conversation.createAt,
    updateAt: conversation.updateAt,
    isGenerating: conversation.isGenerating,
    isCrew: isCrew(conversation),
  };
}

function textMessage(id, role, text, extra = {}) {
  return { id, role, parts: [{ type: "text", text }], createdAt: new Date().toISOString().slice(0, 19), ...extra };
}

// ---- event streams ----

function openStream(req, res) {
  res.writeHead(200, {
    "content-type": "text/event-stream",
    "cache-control": "no-cache",
    connection: "keep-alive",
  });
  res.write(": open\n\n");
  const heartbeat = setInterval(() => res.write(": ping\n\n"), 1000);
  req.on("close", () => clearInterval(heartbeat));
}

function sse(res, event, data, id) {
  res.write(`${id ? `id: ${id}\n` : ""}event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
}

function foldersEvent(assistantId) {
  return { assistantId, folders: state.folders.filter((folder) => folder.assistantId === assistantId) };
}

function broadcastEvents(event, dataFor) {
  for (const stream of state.eventStreams) sse(stream.res, event, dataFor(stream.assistantId));
}

function listChanged() {
  broadcastEvents("conversation_list_invalidate", (assistantId) => ({
    type: "invalidate",
    assistantId,
    timestamp: now(),
  }));
}

function foldersChanged() {
  broadcastEvents("folders", (assistantId) => foldersEvent(assistantId));
}

/** Sends the open streams of [conversation] what changed: a node_update per node, or a snapshot. */
function conversationChanged(conversation) {
  const streams = state.conversationStreams.get(conversation.id);
  if (!streams) return;
  const current = conversationDto(conversation);
  for (const stream of streams) {
    stream.seq += 1;
    const previous = stream.last;
    stream.last = current;
    const sameChat =
      previous &&
      previous.title === current.title &&
      previous.messages.length <= current.messages.length &&
      previous.messages.every((node, index) => node.id === current.messages[index].id);
    if (!sameChat) {
      sse(stream.res, "snapshot", { type: "snapshot", seq: stream.seq, conversation: current, serverTime: now() }, String(stream.seq));
      continue;
    }
    current.messages.forEach((node, index) => {
      if (JSON.stringify(previous.messages[index]) === JSON.stringify(node) && previous.isGenerating === current.isGenerating) return;
      sse(
        stream.res,
        "node_update",
        {
          type: "node_update",
          seq: stream.seq,
          conversationId: current.id,
          nodeId: node.id,
          nodeIndex: index,
          node,
          updateAt: current.updateAt,
          isGenerating: current.isGenerating,
          serverTime: now(),
        },
        String(stream.seq),
      );
    });
  }
}

// ---- replies ----

function startReply(conversation) {
  const words = state.scenario.reply.split(" ");
  const replyId = newId("m-reply");
  const node = { id: newId("n-reply"), selectIndex: 0, messages: [textMessage(replyId, "ASSISTANT", "", { modelId: "model-1" })] };
  conversation.messages.push(node);
  conversation.isGenerating = true;
  conversation.updateAt = now();
  conversationChanged(conversation);
  listChanged();
  let written = 0;
  const timer = setInterval(() => {
    written += 1;
    node.messages[0].parts[0].text = words.slice(0, written).join(" ");
    conversation.updateAt = now();
    if (written >= words.length) finishReply(conversation);
    else conversationChanged(conversation);
  }, state.scenario.intervalMs);
  state.replies.set(conversation.id, timer);
}

function finishReply(conversation) {
  clearInterval(state.replies.get(conversation.id));
  state.replies.delete(conversation.id);
  conversation.isGenerating = false;
  conversation.updateAt = now();
  conversationChanged(conversation);
  listChanged();
}

// ---- device confirmations (428) ----

/** True when the request carries an approved confirmation; else answers 428 and returns false. */
function confirmedByPhone(req, res, action) {
  const presented = req.headers["x-device-confirmation"];
  if (presented && state.confirmations.get(presented)?.state === "approved") {
    state.confirmations.delete(presented);
    return true;
  }
  const id = newId("confirm");
  state.confirmations.set(id, { state: "pending", action });
  error(res, 428, "Confirm on the phone", { confirmationId: id });
  return false;
}

// ---- routes ----

const routes = [];
const route = (method, pattern, handler) => {
  const keys = [];
  const regex = new RegExp(
    `^${pattern.replace(/\{(\w+)\}/g, (_, key) => {
      keys.push(key);
      return "([^/]+)";
    })}$`,
  );
  routes.push({ method, regex, keys, handler });
};

route("POST", "/api/auth/token", (req, res, { body }) => {
  if (body?.password !== PASSWORD) return error(res, 401, "Wrong password");
  const token = newId("token");
  state.tokens.add(token);
  send(res, 200, { token, expiresAt: now() + 3_600_000 });
});

route("POST", "/api/auth/pair", (req, res, { body }) => {
  if (body?.code !== PAIRING_CODE) return error(res, 401, "That code is not valid");
  const token = newId("token");
  state.tokens.add(token);
  send(res, 200, { token, expiresAt: now() + 3_600_000 });
});

route("POST", "/api/auth/logout", (req, res, { token }) => {
  state.tokens.delete(token);
  send(res, 200, { status: "signed_out", sessionEnded: true });
});

route("GET", "/api/auth/sessions", (req, res) => send(res, 200, []));

route("GET", "/api/events", (req, res, { query }) => {
  const assistantId = query.get("assistantId") || state.settings.assistantId;
  if (now() < state.refuseStreamsUntil) return error(res, 503, "Phone unreachable");
  openStream(req, res);
  const stream = { res, assistantId };
  state.eventStreams.add(stream);
  req.on("close", () => state.eventStreams.delete(stream));
  sse(res, "settings", state.settings);
  sse(res, "folders", foldersEvent(assistantId));
});

route("GET", "/api/conversations/paged", (req, res, { query }) => {
  const assistantId = query.get("assistantId") || state.settings.assistantId;
  const folderId = query.get("folderId");
  const items = [...state.conversations.values()]
    // Crew chats are listed apart, across assistants (GET /api/conversations/crew).
    .filter((conversation) => conversation.assistantId === assistantId && !isCrew(conversation))
    .filter((conversation) =>
      folderId === null ? true : folderId === "none" ? !conversation.folderId : conversation.folderId === folderId,
    )
    .sort((a, b) => Number(b.isPinned) - Number(a.isPinned) || b.updateAt - a.updateAt)
    .map(listDto);
  send(res, 200, { items, nextOffset: null, hasMore: false });
});

route("GET", "/api/conversations/search", (req, res) => send(res, 200, []));

route("GET", "/api/conversations/crew", (req, res) => {
  send(res, 200, [...state.conversations.values()].filter(isCrew).sort((a, b) => b.updateAt - a.updateAt).map(listDto));
});

route("GET", "/api/conversations/{id}", (req, res, { params }) => {
  const conversation = state.conversations.get(params.id);
  if (!conversation) return error(res, 404, "Conversation not found");
  send(res, 200, conversationDto(conversation));
});

route("GET", "/api/conversations/{id}/stream", (req, res, { params }) => {
  const conversation = state.conversations.get(params.id);
  if (now() < state.refuseStreamsUntil) return error(res, 503, "Phone unreachable");
  if (!conversation) {
    // A chat whose first message is still on its way: the real stream waits for it too.
    openStream(req, res);
    return;
  }
  openStream(req, res);
  const stream = { res, seq: 1, last: conversationDto(conversation) };
  const streams = state.conversationStreams.get(params.id) ?? new Set();
  state.conversationStreams.set(params.id, streams);
  streams.add(stream);
  req.on("close", () => streams.delete(stream));
  sse(res, "snapshot", { type: "snapshot", seq: 1, conversation: stream.last, serverTime: now() }, "1");
});

route("POST", "/api/conversations/{id}/messages", (req, res, { params, body }) => {
  let conversation = state.conversations.get(params.id);
  const text = body?.parts?.find((part) => part.type === "text")?.text ?? "";
  if (!conversation) {
    conversation = {
      id: params.id,
      assistantId: body?.assistantId ?? state.settings.assistantId,
      title: text.slice(0, 40) || "New chat",
      chatSuggestions: [],
      isPinned: false,
      folderId: null,
      createAt: now(),
      updateAt: now(),
      isGenerating: false,
      messages: [],
    };
    state.conversations.set(conversation.id, conversation);
  }
  conversation.messages.push({ id: newId("n-user"), selectIndex: 0, messages: [{ ...textMessage(newId("m-user"), "USER", text), parts: body?.parts ?? [] }] });
  send(res, 200, { status: "accepted" });
  // The stream may open right after the answer (a new chat navigates first).
  setTimeout(() => startReply(conversation), 150);
});

route("POST", "/api/conversations/{id}/stop", (req, res, { params }) => {
  const conversation = state.conversations.get(params.id);
  if (!conversation) return error(res, 404, "Conversation not found");
  const last = conversation.messages.at(-1)?.messages[0];
  if (last) last.stopReason = "cancelled";
  finishReply(conversation);
  send(res, 200, { status: "stopped" });
});

route("POST", "/api/conversations/{id}/tool-approval", (req, res, { params, body }) => {
  const conversation = state.conversations.get(params.id);
  if (!conversation) return error(res, 404, "Conversation not found");
  if (body?.scope === "chat" && !confirmedByPhone(req, res, "Allow in this chat")) return;
  const reply = conversation.messages.at(-1).messages[0];
  const tool = reply.parts.find((part) => part.type === "tool" && part.toolCallId === body?.toolCallId);
  if (!tool || tool.approvalState.type !== "pending") return error(res, 409, "not_pending");
  if (body.approved) {
    tool.approvalState = { type: "approved" };
    tool.output = [{ type: "text", text: "/data  64G  20G  44G  31%" }];
    reply.parts.push({ type: "text", text: "The disk is fine: 20 of 64 GB used." });
  } else {
    tool.approvalState = { type: "denied", reason: body.reason ?? "" };
  }
  reply.grantOffers = [];
  conversation.updateAt = now();
  conversationChanged(conversation);
  send(res, 202, { status: "accepted" });
});

route("GET", "/api/device-confirmations/{id}", (req, res, { params }) => {
  send(res, 200, { state: state.confirmations.get(params.id)?.state ?? "unknown" });
});

route("DELETE", "/api/conversations/{id}", (req, res, { params }) => {
  if (!state.conversations.has(params.id)) return error(res, 404, "Conversation not found");
  if (!confirmedByPhone(req, res, "Delete conversation")) return;
  state.conversations.delete(params.id);
  listChanged();
  res.writeHead(204);
  res.end();
});

route("DELETE", "/api/conversations/{id}/messages/{messageId}", (req, res, { params }) => {
  const conversation = state.conversations.get(params.id);
  if (!conversation) return error(res, 404, "Conversation not found");
  conversation.messages = conversation.messages.filter((node) => !node.messages.some((each) => each.id === params.messageId));
  conversation.updateAt = now();
  conversationChanged(conversation);
  send(res, 200, { status: "deleted" });
});

route("POST", "/api/conversations/{id}/messages/{messageId}/edit", (req, res, { params, body }) => {
  const conversation = state.conversations.get(params.id);
  const message = conversation?.messages.flatMap((node) => node.messages).find((each) => each.id === params.messageId);
  if (!message) return error(res, 404, "Message not found");
  message.parts = body.parts;
  conversation.updateAt = now();
  conversationChanged(conversation);
  send(res, 200, { status: "edited" });
});

route("POST", "/api/conversations/{id}/fork", (req, res, { params, body }) => {
  const conversation = state.conversations.get(params.id);
  if (!conversation) return error(res, 404, "Conversation not found");
  const upTo = conversation.messages.findIndex((node) => node.messages.some((each) => each.id === body.messageId));
  const fork = {
    ...clone(conversation),
    id: newId("c-fork"),
    title: `${conversation.title} (fork)`,
    messages: clone(conversation.messages.slice(0, upTo + 1)),
    createAt: now(),
    updateAt: now(),
    isGenerating: false,
  };
  state.conversations.set(fork.id, fork);
  listChanged();
  send(res, 200, { conversationId: fork.id });
});

route("POST", "/api/conversations/{id}/split", (req, res, { params, body }) => {
  const conversation = state.conversations.get(params.id);
  const message = conversation?.messages.flatMap((node) => node.messages).find((each) => each.id === body?.messageId);
  const split = message?.annotations?.find((annotation) => annotation.type === "room_split");
  if (!split) return error(res, 404, "No split card on that message");
  split.decided = body.decided;
  conversationChanged(conversation);
  send(res, 200, { status: "updated" });
});

route("GET", "/api/conversations/{id}/child-cost", (req, res, { params }) => {
  send(res, 200, state.conversations.get(params.id)?.childCost ?? { usd: 0, estimated: false });
});

route("GET", "/api/conversations/{id}/messages/{messageId}/memories", (req, res, { params }) => {
  send(res, 200, state.memories[`${params.id}/${params.messageId}`] ?? []);
});

route("POST", "/api/conversations/{id}/title", (req, res, { params, body }) => {
  const conversation = state.conversations.get(params.id);
  if (!conversation) return error(res, 404, "Conversation not found");
  conversation.title = body?.title ?? conversation.title;
  conversation.updateAt = now();
  listChanged();
  conversationChanged(conversation);
  send(res, 200, { status: "renamed" });
});

route("POST", "/api/conversations/{id}/folder", (req, res, { params, body }) => {
  const conversation = state.conversations.get(params.id);
  if (!conversation) return error(res, 404, "Conversation not found");
  conversation.folderId = body?.folderId ?? null;
  listChanged();
  send(res, 200, { status: "moved" });
});

route("GET", "/api/folders", (req, res, { query }) => {
  const assistantId = query.get("assistantId") || state.settings.assistantId;
  send(res, 200, foldersEvent(assistantId).folders);
});

route("POST", "/api/folders", (req, res, { body }) => {
  const folder = {
    id: newId("folder"),
    assistantId: body?.assistantId ?? state.settings.assistantId,
    name: body?.name ?? "Folder",
    sortIndex: state.folders.length,
    createAt: now(),
  };
  state.folders.push(folder);
  foldersChanged();
  send(res, 200, folder);
});

route("POST", "/api/folders/{id}/rename", (req, res, { params, body }) => {
  const folder = state.folders.find((each) => each.id === params.id);
  if (!folder) return error(res, 404, "Folder not found");
  folder.name = body?.name ?? folder.name;
  foldersChanged();
  send(res, 200, { status: "renamed" });
});

route("DELETE", "/api/folders/{id}", (req, res, { params }) => {
  state.folders = state.folders.filter((each) => each.id !== params.id);
  for (const conversation of state.conversations.values()) {
    if (conversation.folderId === params.id) conversation.folderId = null;
  }
  foldersChanged();
  listChanged();
  res.writeHead(204);
  res.end();
});

// ---- test controls ----

route("POST", "/__e2e/reset", (req, res) => {
  for (const timer of state.replies.values()) clearInterval(timer);
  for (const streams of state.conversationStreams.values()) for (const stream of streams) stream.res.destroy();
  for (const stream of state.eventStreams) stream.res.destroy();
  reset();
  send(res, 200, { status: "reset" });
});

route("GET", "/__e2e/requests", (req, res) => send(res, 200, state.requests));

route("POST", "/__e2e/scenario", (req, res, { body }) => {
  Object.assign(state.scenario, body);
  send(res, 200, state.scenario);
});

route("POST", "/__e2e/confirm/{id}", (req, res, { params, body }) => {
  const confirmation = state.confirmations.get(params.id);
  if (!confirmation) return error(res, 404, "No such confirmation");
  confirmation.state = body?.approved === false ? "denied" : "approved";
  send(res, 200, { status: confirmation.state });
});

route("GET", "/__e2e/confirmations", (req, res) => {
  send(res, 200, [...state.confirmations.entries()].map(([id, value]) => ({ id, ...value })));
});

route("POST", "/__e2e/drop-streams", (req, res, { body }) => {
  for (const streams of state.conversationStreams.values()) for (const stream of streams) stream.res.destroy();
  for (const stream of state.eventStreams) stream.res.destroy();
  state.refuseStreamsUntil = now() + (body?.holdMs ?? 0);
  if (body?.append) {
    const conversation = state.conversations.get(body.append.conversationId);
    conversation.messages.push({
      id: newId("n-away"),
      selectIndex: 0,
      messages: [textMessage(newId("m-away"), "ASSISTANT", body.append.text, { modelId: "model-1" })],
    });
    conversation.updateAt = now();
  }
  send(res, 200, { status: "dropped" });
});

// ---- server ----

const PUBLIC = [/^\/api\/auth\/(token|pair)$/, /^\/__e2e\//];

createServer(async (req, res) => {
  const url = new URL(req.url, "http://localhost");
  const body = req.method === "GET" || req.method === "HEAD" ? undefined : await readBody(req);
  if (url.pathname.startsWith("/api/")) {
    state.requests.push({
      method: req.method,
      path: url.pathname,
      query: Object.fromEntries(url.searchParams),
      body: typeof body === "object" ? body : undefined,
      headers: { confirmation: req.headers["x-device-confirmation"] ?? null },
      at: now(),
    });
  }
  const token = (req.headers.authorization ?? "").replace(/^Bearer /, "");
  if (url.pathname.startsWith("/api/") && !PUBLIC.some((rule) => rule.test(url.pathname)) && !state.tokens.has(token)) {
    return error(res, 401, "Unauthorized");
  }
  for (const { method, regex, keys, handler } of routes) {
    if (method !== req.method) continue;
    const match = regex.exec(url.pathname);
    if (!match) continue;
    const params = Object.fromEntries(keys.map((key, index) => [key, decodeURIComponent(match[index + 1])]));
    try {
      return await handler(req, res, { params, query: url.searchParams, body, token });
    } catch (failure) {
      console.error(failure);
      return error(res, 500, String(failure));
    }
  }
  error(res, 404, `No mock for ${req.method} ${url.pathname}`);
}).listen(PORT, "127.0.0.1", () => {
  console.log(`e2e mock API on http://127.0.0.1:${PORT}`);
});
