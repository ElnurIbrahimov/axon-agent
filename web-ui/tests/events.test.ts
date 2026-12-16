import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";

import {
  jsonResponse,
  liveStreams,
  mockFetch,
  networkError,
  sseEvent,
  sseResponse,
  storeToken,
} from "./helpers";

// events.ts keeps one shared connection in module state: each test loads a fresh copy.
async function loadModules() {
  vi.resetModules();
  const events = await import("~/services/events");
  const api = await import("~/services/api");
  return { events, api };
}

describe("/api/events connection", () => {
  let unsubscribe: (() => void) | null = null;

  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    unsubscribe?.();
    unsubscribe = null;
    vi.useRealTimers();
  });

  test("reconnects after drops, with backoff", async () => {
    storeToken();
    const { requests } = mockFetch(networkError, networkError, (request) =>
      sseResponse(request, [sseEvent("settings", { theme: "dark" })], { keepOpen: true }),
    );
    const { events } = await loadModules();
    const listener = vi.fn();

    unsubscribe = events.subscribeToEvent(events.EVENT_SETTINGS, listener);
    await vi.advanceTimersByTimeAsync(0);
    expect(requests).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(999);
    expect(requests).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(requests).toHaveLength(2);
    await vi.advanceTimersByTimeAsync(2000);

    expect(requests).toHaveLength(3);
    expect(listener).toHaveBeenCalledWith({ theme: "dark" });
  });

  test("stops on 401, waits for sign-in, then connects again", async () => {
    storeToken();
    const { requests } = mockFetch(
      () => jsonResponse(401, { error: "Unauthorized", code: 401 }),
      (request) =>
        sseResponse(request, [sseEvent("settings", { signedIn: true })], { keepOpen: true }),
    );
    const { events, api } = await loadModules();
    const authRequired = vi.fn();
    window.addEventListener("rikkahub:web-auth-required", authRequired);
    const listener = vi.fn();

    unsubscribe = events.subscribeToEvent(events.EVENT_SETTINGS, listener);
    await vi.advanceTimersByTimeAsync(120_000);

    // One request, one sign-in prompt: no retry loop answering 401 every second.
    expect(requests).toHaveLength(1);
    expect(authRequired).toHaveBeenCalledTimes(1);
    window.removeEventListener("rikkahub:web-auth-required", authRequired);

    api.setWebAuthToken("tok-2", Date.now() + 3_600_000);
    await vi.advanceTimersByTimeAsync(0);

    expect(requests).toHaveLength(2);
    expect(requests[1].headers.get("Authorization")).toBe("Bearer tok-2");
    expect(listener).toHaveBeenCalledWith({ signedIn: true });
  });

  test("the last unsubscribe closes the connection", async () => {
    const { requests } = mockFetch((request) => sseResponse(request, [], { keepOpen: true }));
    const { events } = await loadModules();

    const stop = events.subscribeToEvent(events.EVENT_FOLDERS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    expect(requests[0].signal.aborted).toBe(false);
    stop();
    await vi.advanceTimersByTimeAsync(60_000);

    expect(requests).toHaveLength(1);
    expect(requests[0].signal.aborted).toBe(true);
  });

  test("a quiet connection is dropped after the idle time and reconnected", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const { events } = await loadModules();

    unsubscribe = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    live.streams[0].push(": heartbeat\n\n");
    await vi.advanceTimersByTimeAsync(events.EVENTS_IDLE_TIMEOUT_MS - 1);
    expect(requests).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(1);
    expect(events.getEventsStatus()).toBe("reconnecting");
    await vi.advanceTimersByTimeAsync(events.EVENTS_BASE_DELAY_MS);

    expect(requests).toHaveLength(2);
    expect(events.getEventsStatus()).toBe("live");
  });

  test("its status: reconnecting while it retries, signed out on 401", async () => {
    storeToken();
    const { requests } = mockFetch(networkError, () =>
      jsonResponse(401, { error: "Unauthorized", code: 401 }),
    );
    const { events } = await loadModules();
    const seen: string[] = [];
    const stopWatching = events.onEventsStatus((status) => seen.push(status));

    unsubscribe = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(events.EVENTS_BASE_DELAY_MS);
    stopWatching();

    expect(requests).toHaveLength(2);
    expect(seen).toEqual(["reconnecting", "signed_out"]);
  });

  test("a stopped connection that closes late does not let a second one open", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const { events } = await loadModules();

    const first = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    // Nobody listens for a moment, then someone does again before the old connection closed.
    first();
    const second = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    const third = events.subscribeToEvent(events.EVENT_FOLDERS, () => {});
    await vi.advanceTimersByTimeAsync(0);

    // The old connection's late close must not mark the new one as stopped: one more listener
    // shares the open connection instead of opening another.
    expect(requests).toHaveLength(2);
    unsubscribe = () => {
      second();
      third();
    };
  });
});

