import { onWebAuthGranted, sse, type ApiError } from "~/services/api";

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
 * new pick reconnects with it.
 *
 * @see app/src/main/java/me/rerere/rikkahub/web/routes/EventsRoutes.kt
 */

export const EVENT_SETTINGS = "settings";
export const EVENT_CONVERSATION_LIST_INVALIDATE = "conversation_list_invalidate";
export const EVENT_FOLDERS = "folders";

type EventListener = (data: unknown) => void;

export const EVENTS_BASE_DELAY_MS = 1_000;
export const EVENTS_MAX_DELAY_MS = 30_000;
/** Four of the server's 5 s heartbeats. */
export const EVENTS_IDLE_TIMEOUT_MS = 20_000;

/** `live` also covers "not connected because nobody listens". */
export type EventsStatus = "live" | "reconnecting" | "signed_out";

const listeners = new Map<string, Set<EventListener>>();
let abortController: AbortController | null = null;
let running = false;
let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
/** Reconnects since the last event arrived, for the backoff after a clean close. */
let closedReconnects = 0;
/** The server answered 401: nothing reconnects until this browser signs in again. */
let waitingForSignIn = false;
/** The assistant this browser picked, sent as `assistantId`; null = the phone's current one. */
let assistantScope: string | null = null;

let status: EventsStatus = "live";
const statusListeners = new Set<(status: EventsStatus) => void>();

function setStatus(next: EventsStatus) {
  if (status === next) return;
  status = next;
  for (const listener of statusListeners) listener(next);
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
  if (!waitingForSignIn) return;
  waitingForSignIn = false;
  closedReconnects = 0;
  setStatus("live");
  startConnection();
});

function hasListeners(): boolean {
  for (const set of listeners.values()) {
    if (set.size > 0) return true;
  }
  return false;
}

function dispatch(event: string, data: unknown) {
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
  if (!running && reconnectTimer === null) return;
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  // The old connection's close sees it is no longer the current one and leaves the state alone.
  abortController?.abort();
  abortController = null;
  running = false;
  closedReconnects = 0;
  startConnection();
}

function startConnection() {
  if (running || waitingForSignIn || !hasListeners()) return;
  running = true;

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
        dispatch(event, data);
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

function stopIfIdle() {
  if (hasListeners()) return;
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }
  abortController?.abort();
  abortController = null;
  running = false;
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
  startConnection();

  return () => {
    set.delete(wrapped);
    stopIfIdle();
  };
}
