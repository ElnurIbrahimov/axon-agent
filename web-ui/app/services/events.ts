import {
  onWebAuthCleared,
  onWebAuthGranted,
  requireWebSignIn,
  sse,
  webAuthSessionKey,
  type ApiError,
} from "~/services/api";
import { WEB_ASSISTANT_STORAGE_KEY } from "~/stores/slices/settings-slice";

/**
 * Multiplexed SSE client for `/api/events`.
 *
 * A single shared connection carries several event types (settings, conversation list
 * invalidation, ...). Consumers subscribe by event name; the connection is opened on the
 * first subscriber, reused by all, reconnected on drop, and closed when nobody listens.
 *
 * A dropped connection retries with backoff (1 s doubling to 30 s, inside `sse`); one that brings
 * nothing for 20 s (the server sends a heartbeat every 5 s) counts as dropped. A 401 is not a drop:
 * the session ended, the sign-in form is open, and retrying would only answer 401 again (and
 * re-trigger the form) every second. The connection then waits for this browser to sign in and
 * starts again on its own. [onEventsStatus] tells the page how the connection is doing.
 *
 * The list and folder events follow the assistant this browser picked ([setEventsAssistant]); a
 * new pick reconnects with it. The pick kept in this browser is read before the first connection,
 * so a page that has one does not connect once without it and again with it.
 *
 * The settings come whole when the connection opens, then as `settings_patch` events carrying only
 * the sections that changed; subscribers always get the whole settings.
 *
 * Tabs share one connection: a browser opens at most 6 connections to one host, and every tab
 * held two streams (this one and its open chat's). The tab holding a Web Lock named after the
 * assistant scope is the one that connects; it passes every event, and how the connection is
 * doing, to the other tabs over a BroadcastChannel, and a tab that joins later asks it for the
 * latest settings and folders. When that tab closes its lock is freed and the next tab takes over
 * (and connects, getting fresh settings). A tab that is frozen or put away (`freeze`, `pagehide`)
 * lets the lock go at once; one that just goes quiet (suspended in the background, as phones'
 * browsers do, with no event first) is taken over: it says it is alive every 5 s, and a visible tab
 * that hears nothing for 15 s (3 s right after joining) steals the lock, which makes the quiet
 * tab drop its connection and follow. Events carry the sign-in they were fetched with, and a tab
 * shows only those of its own, so a signed-out tab is fed nothing; signing out in any tab stops the
 * connection as a 401 does. Without Web Locks or BroadcastChannel (or when the lock request itself
 * fails) each tab connects on its own, as before.
 *
 * @see app/src/main/java/me/rerere/rikkahub/web/routes/EventsRoutes.kt
 */

export const EVENT_SETTINGS = "settings";
export const EVENT_SETTINGS_PATCH = "settings_patch";
export const EVENT_CONVERSATION_LIST_INVALIDATE = "conversation_list_invalidate";
export const EVENT_FOLDERS = "folders";
/** The crew chats (listed across assistants) changed. */
export const EVENT_CREW_LIST_INVALIDATE = "crew_list_invalidate";

type EventListener = (data: unknown) => void;

export const EVENTS_BASE_DELAY_MS = 1_000;
export const EVENTS_MAX_DELAY_MS = 30_000;
/** Four of the server's 5 s heartbeats. */
export const EVENTS_IDLE_TIMEOUT_MS = 20_000;

/** `live` also covers "not connected because nobody listens". */
export type EventsStatus = "live" | "reconnecting" | "signed_out";

/** The events whose latest value a tab that joins later is sent (the others only say "refetch"). */
const STATE_EVENTS = new Set([EVENT_SETTINGS, EVENT_FOLDERS]);

const listeners = new Map<string, Set<EventListener>>();
let abortController: AbortController | null = null;
let running = false;
let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
/** Reconnects since the last event arrived, for the backoff after a clean close. */
let closedReconnects = 0;
/** The server answered 401: nothing reconnects until this browser signs in again. */
let waitingForSignIn = false;
/** The assistant this browser picked, sent as `assistantId`; null = the phone's current one. */
let assistantScope: string | null = readStoredAssistantPick();
/** The latest value of each of [STATE_EVENTS], after any settings patch was applied. */
const latest = new Map<string, unknown>();
/** The sign-in the open connection was made with (webAuthSessionKey); its events are tagged so. */
let connectionSession = "";

let status: EventsStatus = "live";
const statusListeners = new Set<(status: EventsStatus) => void>();

function readStoredAssistantPick(): string | null {
  if (typeof window === "undefined") return null;
  try {
    return window.localStorage.getItem(WEB_ASSISTANT_STORAGE_KEY);
  } catch {
    return null;
  }
}

function setStatus(next: EventsStatus) {
  if (status === next) return;
  status = next;
  for (const listener of statusListeners) listener(next);
  // Only the tab that connects speaks for the connection: a tab that follows would otherwise pass
  // as alive, and tell the others a status that is not the connection's.
  if (connects) share?.post({ type: "status", session: connectionSession, status: next });
}

export function getEventsStatus(): EventsStatus {
  return status;
}

/** Calls [listener] whenever the shared connection's status changes. Returns an unsubscribe. */
export function onEventsStatus(listener: (status: EventsStatus) => void): () => void {
  statusListeners.add(listener);
  return () => {
    statusListeners.delete(listener);
  };
}

onWebAuthGranted(() => {
  if (waitingForSignIn) {
    waitingForSignIn = false;
    closedReconnects = 0;
    setStatus("live");
    startConnection();
    return;
  }
  // Signed in again while connected with an older sign-in: connect with the new one.
  if (running && connectionSession !== webAuthSessionKey()) {
    stopConnection();
    startConnection();
  }
});

// Signed out in this browser (in any tab): the connection stops as on a 401, so a signed-out page is
// not fed the phone's data, and the other tabs are told.
onWebAuthCleared(() => {
  if (!connects || waitingForSignIn) return;
  stopConnection();
  waitingForSignIn = true;
  setStatus("signed_out");
});

function hasListeners(): boolean {
  for (const set of listeners.values()) {
    if (set.size > 0) return true;
  }
  return false;
}

function dispatch(event: string, data: unknown) {
  if (STATE_EVENTS.has(event)) latest.set(event, data);
  const set = listeners.get(event);
  if (!set) return;
  for (const listener of set) {
    try {
      listener(data);
    } catch (error) {
      console.error(`Events listener for "${event}" failed:`, error);
    }
  }
}

interface SettingsPatch {
  changed?: Record<string, unknown>;
  removed?: string[];
}

/** The settings with [patch] applied: its changed sections replace theirs, its removed ones go. */
export function applySettingsPatch(
  settings: Record<string, unknown>,
  patch: SettingsPatch,
): Record<string, unknown> {
  const next: Record<string, unknown> = { ...settings, ...patch.changed };
  for (const key of patch.removed ?? []) delete next[key];
  return next;
}

/** An event from the server: settings patches become whole settings, then it goes to every tab. */
function deliver(event: string, data: unknown) {
  if (event === EVENT_SETTINGS_PATCH) {
    const base = latest.get(EVENT_SETTINGS);
    // Each connection starts with the whole settings, so this only skips a patch that came first.
    if (!base || typeof base !== "object") return;
    deliver(EVENT_SETTINGS, applySettingsPatch(base as Record<string, unknown>, data as SettingsPatch));
    return;
  }
  dispatch(event, data);
  share?.post({ type: "event", session: connectionSession, event, data });
}

function scheduleReconnect() {
  if (reconnectTimer !== null) return;
  const delay = Math.min(EVENTS_BASE_DELAY_MS * 2 ** closedReconnects, EVENTS_MAX_DELAY_MS);
  closedReconnects += 1;
  setStatus("reconnecting");
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    startConnection();
  }, delay);
}

/**
 * Scopes the list and folder events to [assistantId] (null = the phone's current assistant). A
 * change while connected restarts the connection with the new scope.
 */
export function setEventsAssistant(assistantId: string | null) {
  if (assistantScope === assistantId) return;
  assistantScope = assistantId;
  if (!joined) return;
  leave();
  closedReconnects = 0;
  join();
}

function startConnection() {
  if (running || waitingForSignIn || !hasListeners() || !connects) return;
  running = true;
  connectionSession = webAuthSessionKey();

  const controller = new AbortController();
  abortController = controller;
  let failure: ApiError | null = null;

  void sse<unknown>(
    "events",
    {
      onOpen: () => {
        if (abortController === controller) setStatus("live");
      },
      onMessage: ({ event, data }) => {
        closedReconnects = 0;
        deliver(event, data);
      },
      onReconnect: () => {
        if (abortController === controller) setStatus("reconnecting");
      },
      onError: (error) => {
        failure = error;
        if (error.code !== 401) console.error("Events SSE error:", error);
      },
      onClose: () => {
        // A connection that was stopped (nobody listened) and replaced by a newer one must not
        // touch the newer one's state: clearing `running` here let the next subscriber open a
        // second connection next to it.
        if (abortController !== controller) return;
        running = false;
        abortController = null;
        if (controller.signal.aborted || !hasListeners()) return;
        if (failure?.code === 401) {
          waitingForSignIn = true;
          setStatus("signed_out");
          return;
        }
        // A clean close, or an answer `sse` does not retry (403, 404, ...): try again later.
        scheduleReconnect();
      },
    },
    {
      signal: controller.signal,
      searchParams: assistantScope ? { assistantId: assistantScope } : undefined,
    },
    {
      maxAttempts: Number.POSITIVE_INFINITY,
      baseDelayMs: EVENTS_BASE_DELAY_MS,
      maxDelayMs: EVENTS_MAX_DELAY_MS,
      idleTimeoutMs: EVENTS_IDLE_TIMEOUT_MS,
    },
  );
}

function stopConnection() {
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  // The old connection's close sees it is no longer the current one and leaves the state alone.
  abortController?.abort();
  abortController = null;
  running = false;
}

// ---- sharing the connection between tabs ----

/** The tab that connects says it is alive this often (its events count too)... */
export const SHARE_BEAT_MS = 5_000;
/** ...and a visible tab that hears nothing from it for this long takes the connection over. */
export const SHARE_TAKEOVER_MS = 15_000;
/** A tab that joins and gets no answer at all this soon takes over too. */
export const SHARE_HELLO_TIMEOUT_MS = 3_000;
const SHARE_WATCH_MS = 1_000;
/** After a thaw (or being brought back), how long a tab waits for the beats before judging. */
export const SHARE_THAW_GRACE_MS = 1_500;

type ShareMessage =
  | { type: "hello"; from: string }
  | { type: "replay"; to: string; session: string; events: [string, unknown][]; status: EventsStatus }
  | { type: "event"; session: string; event: string; data: unknown }
  | { type: "status"; session: string; status: EventsStatus }
  | { type: "beat" };

/** True while this tab is the one that connects (it holds the lock, or tabs do not share). */
let connects = false;
let share: {
  post: (message: ShareMessage) => void;
  close: () => void;
} | null = null;
let joined = false;
let releaseLock: (() => void) | null = null;
let lockRequest: AbortController | null = null;
let beatTimer: ReturnType<typeof setInterval> | null = null;
let watchTimer: ReturnType<typeof setInterval> | null = null;
/** When this tab last heard the tab that connects, and whether it has since it joined. */
let lastHeard = 0;
let heardSinceJoin = false;
/** When this tab last looked for the connecting tab, and not before when it may judge it quiet. */
let lastWatch = 0;
let judgeAfter = 0;
/** This tab connected, then gave the connection up as its page was frozen or hidden away. */
let suspended = false;
const tabId = Math.random().toString(36).slice(2);

interface LockManagerLike {
  request(
    name: string,
    options: { signal?: AbortSignal; steal?: boolean },
    callback: () => Promise<void>,
  ): Promise<unknown>;
}

function lockManager(): LockManagerLike | null {
  if (typeof navigator === "undefined" || typeof BroadcastChannel === "undefined") return null;
  const locks = (navigator as Navigator & { locks?: LockManagerLike }).locks;
  return locks && typeof locks.request === "function" ? locks : null;
}

function shareName(): string {
  return `rikkahub:events:${assistantScope ?? "phone"}`;
}

/** Only what was fetched with this tab's own sign-in is shown: a signed-out tab gets nothing. */
function sameSession(session: string): boolean {
  const own = webAuthSessionKey();
  return own !== "" && session === own;
}

function onShareMessage(message: ShareMessage) {
  if (message.type === "hello") {
    if (!connects) return;
    share?.post({ type: "replay", to: message.from, session: connectionSession, events: [...latest.entries()], status });
    return;
  }
  // The tab that connects listens to the phone, not to the other tabs.
  if (connects) return;
  lastHeard = Date.now();
  heardSinceJoin = true;
  switch (message.type) {
    case "replay":
      if (message.to !== tabId) return;
      if (sameSession(message.session)) {
        for (const [event, data] of message.events) dispatch(event, data);
      }
      applyRemoteStatus(message.status, message.session);
      return;
    case "event":
      if (sameSession(message.session)) dispatch(message.event, message.data);
      return;
    case "status":
      applyRemoteStatus(message.status, message.session);
      return;
    case "beat":
      return;
  }
}

function applyRemoteStatus(next: EventsStatus, session: string) {
  // A sign-out of an older sign-in than this tab holds now (it signed in again meanwhile) is not
  // this tab's: it would open a form over a working page.
  const own = webAuthSessionKey();
  if (next === "signed_out" && own !== "" && own !== session) return;
  if (status === next) return;
  status = next;
  for (const listener of statusListeners) listener(next);
  // The phone refused the shared connection's sign-in: this tab is signed out too.
  if (next === "signed_out") requireWebSignIn();
}

/** This tab connects (it got the lock, or took it over), and tells the others it is alive. */
function lead() {
  connects = true;
  heardSinceJoin = true;
  startConnection();
  if (!share) return;
  share.post({ type: "beat" });
  if (beatTimer === null) beatTimer = setInterval(() => share?.post({ type: "beat" }), SHARE_BEAT_MS);
}

/** Another tab took the connection over: this one stops connecting and follows it. */
function stepDown() {
  stopConnection();
  connects = false;
  waitingForSignIn = false;
  releaseLock = null;
  if (beatTimer !== null) {
    clearInterval(beatTimer);
    beatTimer = null;
  }
  lastHeard = Date.now();
}

/**
 * Asks for the lock that makes a tab the one that connects; [steal] takes it from a tab that went
 * quiet (frozen or suspended in the background, as phones' browsers do), whose request then fails
 * and which follows from then on. A request refused for any other reason connects on its own.
 */
function requestLock(steal: boolean) {
  const locks = lockManager();
  if (!locks) return;
  lockRequest?.abort();
  const request = new AbortController();
  lockRequest = request;
  let granted = false;
  void locks
    .request(shareName(), steal ? { steal: true } : { signal: request.signal }, () => {
      if (request.signal.aborted || lockRequest !== request) return Promise.resolve();
      granted = true;
      lead();
      // Held until this tab stops listening, changes scope, or another tab takes it over.
      return new Promise<void>((resolve) => {
        releaseLock = resolve;
      });
    })
    .catch((error: unknown) => {
      // This tab let the request go (it left, or asked again): nothing to do.
      if (request.signal.aborted || lockRequest !== request || !joined) return;
      if (granted) {
        stepDown();
        requestLock(false);
        return;
      }
      console.warn("Events tab share unavailable, connecting alone:", error);
      lead();
    });
}

/** In a tab that follows: the tab that connects went quiet, so this one takes over. */
function watchLeader() {
  const now = Date.now();
  // A long gap since the last look: this tab was frozen or asleep, and the other tab's beats may
  // still be on their way. Judge a moment later, not on a stale clock.
  if (now - lastWatch > 3 * SHARE_WATCH_MS) judgeAfter = now + SHARE_THAW_GRACE_MS;
  lastWatch = now;
  if (!joined || connects || !share) return;
  if (typeof document !== "undefined" && document.visibilityState === "hidden") return;
  if (now < judgeAfter) return;
  const quietFor = now - lastHeard;
  if (quietFor < (heardSinceJoin ? SHARE_TAKEOVER_MS : SHARE_HELLO_TIMEOUT_MS)) return;
  heardSinceJoin = true;
  lastHeard = Date.now();
  requestLock(true);
}

/** Starts listening: connects, or (when tabs share) waits for the lock and follows meanwhile. */
function join() {
  if (joined) return;
  joined = true;
  const locks = lockManager();
  if (!locks) {
    connects = true;
    startConnection();
    return;
  }

  const channel = new BroadcastChannel(shareName());
  channel.onmessage = (event: MessageEvent<ShareMessage>) => onShareMessage(event.data);
  share = {
    post: (message) => {
      try {
        channel.postMessage(message);
      } catch (error) {
        console.error("Events tab share failed:", error);
      }
    },
    close: () => channel.close(),
  };
  lastHeard = Date.now();
  lastWatch = Date.now();
  heardSinceJoin = false;
  watchTimer = setInterval(watchLeader, SHARE_WATCH_MS);
  share.post({ type: "hello", from: tabId });
  requestLock(false);
}

/** Stops listening: drops the connection or the lock request, and the channel. */
function leave() {
  if (!joined) return;
  joined = false;
  stopConnection();
  connects = false;
  if (beatTimer !== null) clearInterval(beatTimer);
  if (watchTimer !== null) clearInterval(watchTimer);
  beatTimer = null;
  watchTimer = null;
  lockRequest?.abort();
  lockRequest = null;
  releaseLock?.();
  releaseLock = null;
  share?.close();
  share = null;
  latest.clear();
}

/**
 * A page that is frozen or put away (pagehide) cannot keep the phone's connection for the other
 * tabs: the tab that connects lets the lock go at once, and joins again when it comes back.
 */
function giveUpWhileAway() {
  if (!joined || !connects || !share) return;
  leave();
  suspended = true;
}

function comeBack() {
  if (!suspended) return;
  suspended = false;
  if (hasListeners()) join();
}

if (typeof document !== "undefined" && typeof window !== "undefined") {
  document.addEventListener("freeze", giveUpWhileAway);
  window.addEventListener("pagehide", giveUpWhileAway);
  document.addEventListener("resume", comeBack);
  window.addEventListener("pageshow", comeBack);
  // A tab brought back to the front checks, after a moment for the beats, whether the other tab
  // still answers.
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "hidden") return;
    judgeAfter = Date.now() + SHARE_THAW_GRACE_MS;
    setTimeout(watchLeader, SHARE_THAW_GRACE_MS);
  });
}

function stopIfIdle() {
  if (hasListeners()) return;
  leave();
  if (status === "reconnecting") setStatus("live");
}

/**
 * Subscribe to a single event type on the shared `/api/events` connection.
 * Returns an unsubscribe function.
 */
export function subscribeToEvent<T>(eventType: string, listener: (data: T) => void): () => void {
  let set = listeners.get(eventType);
  if (!set) {
    set = new Set();
    listeners.set(eventType, set);
  }
  const wrapped = listener as EventListener;
  set.add(wrapped);
  if (joined) {
    startConnection();
    // A late subscriber gets what is already known (a tab that follows got it from the other tab).
    if (latest.has(eventType)) wrapped(latest.get(eventType));
  } else {
    join();
  }

  return () => {
    set.delete(wrapped);
    stopIfIdle();
  };
}
