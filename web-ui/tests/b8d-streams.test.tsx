import { act, renderHook, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";

vi.mock("sonner", () => ({
  toast: { error: vi.fn(), success: vi.fn(), loading: vi.fn(() => "t"), dismiss: vi.fn() },
}));

import { useConversationDetail } from "~/hooks/use-conversation-detail";
import { eventsAssistantFor, resolveCurrentAssistantId } from "~/hooks/use-current-assistant";
import { CREW_MEMBERS_TAG_ID } from "~/lib/crew";
import type { Settings } from "~/types";

import {
  conversation,
  jsonResponse,
  liveStreams,
  message,
  mockFetch,
  node,
  sseEvent,
  storeToken,
} from "./helpers";

// events.ts keeps its connection in module state: each "tab" is a fresh copy of the module.
async function loadTab() {
  vi.resetModules();
  return import("~/services/events");
}

/**
 * Web Locks as a browser grants them: one holder per name, the others wait in turn; `steal` takes
 * the lock from its holder, whose request then fails with an AbortError.
 */
function fakeLocks() {
  const holders = new Map<string, (error: unknown) => void>();
  const waiting = new Map<string, Array<() => void>>();
  const release = (name: string, holder: (error: unknown) => void) => {
    if (holders.get(name) !== holder) return;
    holders.delete(name);
    waiting.get(name)?.shift()?.();
  };
  return {
    request(name: string, options: { signal?: AbortSignal; steal?: boolean }, callback: () => Promise<void>) {
      return new Promise<void>((resolve, reject) => {
        const run = () => {
          holders.set(name, reject);
          void callback().then(() => {
            release(name, reject);
            resolve();
          });
        };
        if (options.steal) {
          const holder = holders.get(name);
          holders.delete(name);
          holder?.(new DOMException("The lock was taken by another tab.", "AbortError"));
          run();
          return;
        }
        if (!holders.has(name)) {
          run();
          return;
        }
        const queue = waiting.get(name) ?? [];
        waiting.set(name, queue);
        queue.push(run);
        options.signal?.addEventListener("abort", () => {
          const index = queue.indexOf(run);
          if (index >= 0) queue.splice(index, 1);
          reject(new DOMException("The request was aborted.", "AbortError"));
        });
      });
    },
  };
}

/**
 * BroadcastChannel between the "tabs" of one test: delivered later, never to the sender. A muted
 * channel's tab is frozen: it posts nothing.
 */
class FakeChannel {
  static open = new Set<FakeChannel>();
  static created: FakeChannel[] = [];
  static muted = new Set<FakeChannel>();
  /** A frozen tab's channel: what is posted to it waits until it thaws ([FakeChannel.thaw]). */
  static frozen = new Map<FakeChannel, unknown[]>();
  onmessage: ((event: MessageEvent) => void) | null = null;
  constructor(readonly name: string) {
    FakeChannel.open.add(this);
    FakeChannel.created.push(this);
  }
  postMessage(data: unknown) {
    if (FakeChannel.muted.has(this)) return;
    for (const other of FakeChannel.open) {
      if (other === this || other.name !== this.name) continue;
      const copy = structuredClone(data);
      const waiting = FakeChannel.frozen.get(other);
      if (waiting) waiting.push(copy);
      else queueMicrotask(() => other.onmessage?.({ data: copy } as MessageEvent));
    }
  }
  static freeze(channel: FakeChannel) {
    FakeChannel.frozen.set(channel, []);
  }
  static thaw(channel: FakeChannel) {
    const waiting = FakeChannel.frozen.get(channel) ?? [];
    FakeChannel.frozen.delete(channel);
    for (const data of waiting) queueMicrotask(() => channel.onmessage?.({ data } as MessageEvent));
  }
  close() {
    FakeChannel.open.delete(this);
  }
}

/** Lets [ms] pass while the phone's open streams send their heartbeats (so none goes idle). */
async function withHeartbeats(ms: number, live: ReturnType<typeof liveStreams>) {
  for (let passed = 0; passed < ms; passed += 4_000) {
    for (const stream of live.streams) stream.push(": ping\n\n");
    await vi.advanceTimersByTimeAsync(Math.min(4_000, ms - passed));
  }
}

function eventsRequests(requests: Request[]) {
  return requests.filter((request) => new URL(request.url).pathname === "/api/events");
}

describe("W14: the settings stream sends what changed", () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  test("a patch reaches subscribers as the whole settings, with its sections replaced", async () => {
    const live = liveStreams();
    mockFetch(live.handler);
    const events = await loadTab();
    const seen: unknown[] = [];
    const stop = events.subscribeToEvent(events.EVENT_SETTINGS, (data) => seen.push(data));
    await vi.advanceTimersByTimeAsync(0);

    live.streams[0].push(sseEvent("settings", { theme: "dark", assistantId: "a1", fontSize: 1 }));
    live.streams[0].push(
      sseEvent("settings_patch", { changed: { assistantId: "a2" }, removed: ["fontSize"] }),
    );
    await vi.advanceTimersByTimeAsync(0);

    expect(seen).toEqual([
      { theme: "dark", assistantId: "a1", fontSize: 1 },
      { theme: "dark", assistantId: "a2" },
    ]);
    stop();
  });

  test("a patch with no settings to apply it to is skipped", async () => {
    const live = liveStreams();
    mockFetch(live.handler);
    const events = await loadTab();
    const listener = vi.fn();
    const stop = events.subscribeToEvent(events.EVENT_SETTINGS, listener);
    await vi.advanceTimersByTimeAsync(0);

    live.streams[0].push(sseEvent("settings_patch", { changed: { assistantId: "a2" }, removed: [] }));
    await vi.advanceTimersByTimeAsync(0);

    expect(listener).not.toHaveBeenCalled();
    stop();
  });
});

describe("leftover: the events stream starts with this browser's pick", () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  test("the kept pick is on the first connection, and the page setting it does not reconnect", async () => {
    window.localStorage.setItem("rikkahub:web-assistant", "web-assistant");
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const events = await loadTab();

    const stop = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    events.setEventsAssistant("web-assistant");
    await vi.advanceTimersByTimeAsync(0);

    expect(requests).toHaveLength(1);
    expect(new URL(requests[0].url).searchParams.get("assistantId")).toBe("web-assistant");
    stop();
  });

  test("another tab's sign-in wakes a connection that waits for one", async () => {
    storeToken();
    const live = liveStreams();
    const { requests } = mockFetch(
      () => jsonResponse(401, { error: "Unauthorized", code: 401 }),
      live.handler,
    );
    const events = await loadTab();
    const stop = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(60_000);
    expect(requests).toHaveLength(1);

    // The password was typed in another tab: this one only sees the stored token change.
    const auth = JSON.stringify({ token: "tok-2", expiresAt: Date.now() + 3_600_000 });
    window.localStorage.setItem("rikkahub:web-auth", auth);
    window.dispatchEvent(new StorageEvent("storage", { key: "rikkahub:web-auth", newValue: auth }));
    await vi.advanceTimersByTimeAsync(0);

    expect(requests).toHaveLength(2);
    expect(requests[1].headers.get("Authorization")).toBe("Bearer tok-2");
    stop();
  });
});

describe("M1: a stream's sign-out never drops a newer sign-in", () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  test("signed_out for the sign-in a stream was opened with reconnects with the new one", async () => {
    storeToken("tok-1");
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const events = await loadTab();
    const formsOpened = vi.fn();
    window.addEventListener("rikkahub:web-auth-required", formsOpened);
    const stop = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);

    // Signed in again (here or in another tab) while the old stream is still open.
    storeToken("tok-2");
    live.streams[0].push("event: signed_out\ndata: {}\n\n");
    await vi.advanceTimersByTimeAsync(events.EVENTS_BASE_DELAY_MS);
    window.removeEventListener("rikkahub:web-auth-required", formsOpened);

    expect(formsOpened).not.toHaveBeenCalled();
    expect(JSON.parse(window.localStorage.getItem("rikkahub:web-auth")!).token).toBe("tok-2");
    expect(requests).toHaveLength(2);
    expect(requests[1].headers.get("Authorization")).toBe("Bearer tok-2");
    stop();
  });
});

describe("leftover: tabs share one events connection", () => {
  let locks: ReturnType<typeof fakeLocks>;

  beforeEach(() => {
    vi.useFakeTimers();
    // One sign-in for every tab: a tab only shows what was fetched with its own.
    storeToken();
    locks = fakeLocks();
    Object.defineProperty(window.navigator, "locks", { value: locks, configurable: true });
    vi.stubGlobal("BroadcastChannel", FakeChannel);
  });

  afterEach(() => {
    Reflect.deleteProperty(window.navigator, "locks");
    FakeChannel.open.clear();
    FakeChannel.created = [];
    FakeChannel.muted.clear();
    FakeChannel.frozen.clear();
    vi.useRealTimers();
  });

  test("one tab connects, the others get its events, a late one gets the latest settings", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const first = await loadTab();
    const second = await loadTab();
    const inFirst = vi.fn();
    const inSecond = vi.fn();

    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, inFirst);
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, inSecond);
    await vi.advanceTimersByTimeAsync(0);
    live.streams[0].push(sseEvent("settings", { theme: "dark" }));
    live.streams[0].push(sseEvent("settings_patch", { changed: { theme: "light" }, removed: [] }));
    await vi.advanceTimersByTimeAsync(0);

    expect(eventsRequests(requests)).toHaveLength(1);
    expect(inFirst.mock.calls.map(([data]) => data)).toEqual([{ theme: "dark" }, { theme: "light" }]);
    expect(inSecond.mock.calls.map(([data]) => data)).toEqual([{ theme: "dark" }, { theme: "light" }]);

    const third = await loadTab();
    const inThird = vi.fn();
    const stopThird = third.subscribeToEvent(third.EVENT_SETTINGS, inThird);
    await vi.advanceTimersByTimeAsync(0);

    expect(inThird).toHaveBeenCalledWith({ theme: "light" });
    expect(eventsRequests(requests)).toHaveLength(1);
    stopFirst();
    stopSecond();
    stopThird();
  });

  test("when the connected tab closes, another one connects", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const first = await loadTab();
    const second = await loadTab();
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const inSecond = vi.fn();
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, inSecond);
    await vi.advanceTimersByTimeAsync(0);
    expect(eventsRequests(requests)).toHaveLength(1);

    stopFirst();
    await vi.advanceTimersByTimeAsync(0);

    expect(requests[0].signal.aborted).toBe(true);
    expect(eventsRequests(requests)).toHaveLength(2);
    live.streams[1].push(sseEvent("settings", { theme: "dark" }));
    await vi.advanceTimersByTimeAsync(0);
    expect(inSecond).toHaveBeenCalledWith({ theme: "dark" });
    stopSecond();
  });

  test("the other tabs show how the shared connection is doing", async () => {
    const live = liveStreams();
    mockFetch(live.handler);
    const first = await loadTab();
    const second = await loadTab();
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);

    live.streams[0].close();
    await vi.advanceTimersByTimeAsync(0);

    expect(first.getEventsStatus()).toBe("reconnecting");
    expect(second.getEventsStatus()).toBe("reconnecting");
    stopFirst();
    stopSecond();
  });

  test("when the phone signs the shared connection out, every tab opens its sign-in form", async () => {
    storeToken();
    mockFetch(() => jsonResponse(401, { error: "Unauthorized", code: 401 }));
    const first = await loadTab();
    const second = await loadTab();
    const formsOpened = vi.fn();
    window.addEventListener("rikkahub:web-auth-required", formsOpened);
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    window.removeEventListener("rikkahub:web-auth-required", formsOpened);

    expect(second.getEventsStatus()).toBe("signed_out");
    // One for the tab that connected, one for the tab that follows it (in a browser, two pages).
    expect(formsOpened).toHaveBeenCalledTimes(2);
    stopFirst();
    stopSecond();
  });

  test("I2: a tab that goes quiet (frozen in the background) is taken over, a live one is not", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const first = await loadTab();
    const second = await loadTab();
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const inSecond = vi.fn();
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, inSecond);
    await vi.advanceTimersByTimeAsync(0);

    // Alive: its beats keep the other tab following.
    await withHeartbeats(first.SHARE_TAKEOVER_MS + 1_000, live);
    expect(eventsRequests(requests)).toHaveLength(1);

    // Frozen: it posts nothing any more, though its connection still looks open.
    FakeChannel.muted.add(FakeChannel.created[0]);
    await withHeartbeats(second.SHARE_TAKEOVER_MS + 1_000, live);

    expect(eventsRequests(requests)).toHaveLength(2);
    // The frozen tab's request failed when its lock was taken: it dropped its connection.
    expect(requests[0].signal.aborted).toBe(true);
    live.streams[1].push(sseEvent("settings", { theme: "dark" }));
    await vi.advanceTimersByTimeAsync(0);
    expect(inSecond).toHaveBeenCalledWith({ theme: "dark" });
    stopFirst();
    stopSecond();
  });

  test("I2: a new tab whose hello gets no answer takes over within seconds", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const first = await loadTab();
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    FakeChannel.muted.add(FakeChannel.created[0]);
    const second = await loadTab();
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, () => {});

    await vi.advanceTimersByTimeAsync(second.SHARE_HELLO_TIMEOUT_MS - 1_000);
    expect(eventsRequests(requests)).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(2_000);

    expect(eventsRequests(requests)).toHaveLength(2);
    stopFirst();
    stopSecond();
  });

  test("I2: a frozen page lets the connection go at once, and follows when it comes back", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const first = await loadTab();
    const second = await loadTab();
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);

    document.dispatchEvent(new Event("freeze"));
    await vi.advanceTimersByTimeAsync(0);
    expect(requests[0].signal.aborted).toBe(true);
    expect(eventsRequests(requests)).toHaveLength(2);

    document.dispatchEvent(new Event("resume"));
    await withHeartbeats(first.SHARE_TAKEOVER_MS + 1_000, live);
    // Back as a tab that follows: no connection of its own.
    expect(eventsRequests(requests)).toHaveLength(2);
    stopFirst();
    stopSecond();
  });

  test("M8: a lock request refused for another reason connects on its own", async () => {
    Object.defineProperty(window.navigator, "locks", {
      value: { request: () => Promise.reject(new TypeError("Storage access denied")) },
      configurable: true,
    });
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const tab = await loadTab();
    const stop = tab.subscribeToEvent(tab.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);

    expect(eventsRequests(requests)).toHaveLength(1);
    stop();
  });

  test("M1: signing out in one tab stops the shared connection, and a signed-out tab gets nothing", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    vi.resetModules();
    const first = await import("~/services/events");
    const firstApi = await import("~/services/api");
    const second = await loadTab();
    const inSecond = vi.fn();
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, inSecond);
    await vi.advanceTimersByTimeAsync(0);

    // The sign-in went without the connected tab hearing of it: what it still relays is not shown.
    window.localStorage.removeItem("rikkahub:web-auth");
    live.streams[0].push(sseEvent("settings", { theme: "dark" }));
    await vi.advanceTimersByTimeAsync(0);
    expect(inSecond).not.toHaveBeenCalled();

    storeToken();
    firstApi.clearWebAuthToken();
    await vi.advanceTimersByTimeAsync(0);
    expect(requests[0].signal.aborted).toBe(true);
    expect(first.getEventsStatus()).toBe("signed_out");
    expect(second.getEventsStatus()).toBe("signed_out");
    stopFirst();
    stopSecond();
  });

  test("merge minor 1: a tab brought back after a long freeze waits for the beats before judging", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const first = await loadTab();
    const second = await loadTab();
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, () => {});
    await withHeartbeats(6_000, live);

    // The second tab is put away and frozen for a minute; the first keeps beating to it meanwhile.
    const followerChannel = FakeChannel.created[1];
    Object.defineProperty(document, "visibilityState", { value: "hidden", configurable: true });
    FakeChannel.freeze(followerChannel);
    await withHeartbeats(60_000, live);

    // Back to the front: its clock says a minute of quiet, but the beats are still on their way.
    Object.defineProperty(document, "visibilityState", { value: "visible", configurable: true });
    document.dispatchEvent(new Event("visibilitychange"));
    await vi.advanceTimersByTimeAsync(0);
    expect(eventsRequests(requests)).toHaveLength(1);
    FakeChannel.thaw(followerChannel);
    await withHeartbeats(second.SHARE_THAW_GRACE_MS + 5_000, live);

    expect(eventsRequests(requests)).toHaveLength(1);
    Reflect.deleteProperty(document, "visibilityState");
    stopFirst();
    stopSecond();
  });

  test("merge minor 3: a sign-out for an older sign-in than a tab holds is not that tab's", async () => {
    const live = liveStreams();
    mockFetch(live.handler);
    const first = await loadTab();
    vi.resetModules();
    const second = await import("~/services/events");
    const secondApi = await import("~/services/api");
    const stopFirst = first.subscribeToEvent(first.EVENT_SETTINGS, () => {});
    const stopSecond = second.subscribeToEvent(second.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    const formsOpened = vi.fn();
    window.addEventListener("rikkahub:web-auth-required", formsOpened);
    const otherTab = new FakeChannel("rikkahub:events:phone");

    otherTab.postMessage({ type: "status", session: "an-older-sign-in", status: "signed_out" });
    await vi.advanceTimersByTimeAsync(0);
    expect(second.getEventsStatus()).toBe("live");
    expect(formsOpened).not.toHaveBeenCalled();

    otherTab.postMessage({ type: "status", session: secondApi.webAuthSessionKey(), status: "signed_out" });
    await vi.advanceTimersByTimeAsync(0);
    window.removeEventListener("rikkahub:web-auth-required", formsOpened);
    expect(second.getEventsStatus()).toBe("signed_out");
    expect(formsOpened).toHaveBeenCalledTimes(1);
    otherTab.close();
    stopFirst();
    stopSecond();
  });

  test("tabs with different assistant picks do not share", async () => {
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const first = await loadTab();
    const second = await loadTab();
    second.setEventsAssistant("web-assistant");
    const stopFirst = first.subscribeToEvent(first.EVENT_FOLDERS, () => {});
    const stopSecond = second.subscribeToEvent(second.EVENT_FOLDERS, () => {});
    await vi.advanceTimersByTimeAsync(0);

    const scopes = eventsRequests(requests).map((request) =>
      new URL(request.url).searchParams.get("assistantId"),
    );
    expect(scopes).toEqual([null, "web-assistant"]);
    stopFirst();
    stopSecond();
  });
});

describe("W14: per-node updates", () => {
  test("two nodes updated in one go (crew replies side by side) both show", async () => {
    storeToken();
    const live = liveStreams();
    mockFetch((request) =>
      new URL(request.url).pathname.endsWith("/stream")
        ? live.handler(request)
        : jsonResponse(404, { error: "x", code: 404 }),
    );
    const start = conversation("c1", [
      node("q", message("mq", "USER", "Plan it")),
      node("a", message("ma", "ASSISTANT", "Vera: I")),
      node("b", message("mb", "ASSISTANT", "Rex: We")),
    ]);
    const updateSummary = () => {};
    const { result } = renderHook(() => useConversationDetail("c1", updateSummary));
    await waitFor(() => expect(live.streams).toHaveLength(1));

    act(() => {
      live.streams[0].push(sseEvent("snapshot", { type: "snapshot", seq: 1, conversation: start, serverTime: 1 }, "1"));
    });
    await waitFor(() => expect(result.current.detail?.messages).toHaveLength(3));
    const update = (id: string, index: number, text: string) =>
      sseEvent(
        "node_update",
        {
          type: "node_update",
          seq: 2,
          conversationId: "c1",
          nodeId: id,
          nodeIndex: index,
          node: node(id, message(`m${id}`, "ASSISTANT", text)),
          updateAt: 3,
          isGenerating: true,
          serverTime: 3,
        },
        "2",
      );
    act(() => {
      live.streams[0].push(update("a", 1, "Vera: I think") + update("b", 2, "Rex: We could") + update("c", 3, "Ada: Also"));
    });

    await waitFor(() => expect(result.current.detail?.messages).toHaveLength(4));
    const texts = result.current.detail!.messages.map((each) => {
      const part = each.messages[0].parts[0];
      return part.type === "text" ? part.text : "";
    });
    expect(texts).toEqual(["Plan it", "Vera: I think", "Rex: We could", "Ada: Also"]);
  });
});

describe("M3: an update the view cannot place resyncs the chat", () => {
  function nodeUpdate(id: string, index: number, text: string) {
    return sseEvent(
      "node_update",
      {
        type: "node_update",
        seq: 2,
        conversationId: "c1",
        nodeId: id,
        nodeIndex: index,
        node: node(id, message(`m${id}`, "ASSISTANT", text)),
        updateAt: 3,
        isGenerating: true,
        serverTime: 3,
      },
      "2",
    );
  }

  for (const [name, update] of [
    ["one that would leave a gap", nodeUpdate("z", 5, "far ahead")],
    ["another node where this view has one", nodeUpdate("z", 1, "not the node here")],
  ] as const) {
    test(`${name}: the stream reconnects for a fresh snapshot`, async () => {
      storeToken();
      const live = liveStreams();
      const { requests } = mockFetch((request) =>
        new URL(request.url).pathname.endsWith("/stream")
          ? live.handler(request)
          : jsonResponse(404, { error: "x", code: 404 }),
      );
      const start = conversation("c1", [
        node("q", message("mq", "USER", "Hi")),
        node("a", message("ma", "ASSISTANT", "Hello")),
      ]);
      const updateSummary = () => {};
      const { result } = renderHook(() => useConversationDetail("c1", updateSummary));
      await waitFor(() => expect(live.streams).toHaveLength(1));
      act(() => {
        live.streams[0].push(sseEvent("snapshot", { type: "snapshot", seq: 1, conversation: start, serverTime: 1 }, "1"));
      });
      await waitFor(() => expect(result.current.detail?.messages).toHaveLength(2));

      act(() => {
        live.streams[0].push(update);
      });

      await waitFor(() => expect(live.streams).toHaveLength(2));
      const streamRequests = requests.filter((each) => new URL(each.url).pathname.endsWith("/stream"));
      expect(streamRequests[0].signal.aborted).toBe(true);
      expect(result.current.detail?.messages.map((each) => each.id)).toEqual(["q", "a"]);
    });
  }
});

describe("M2: the events stream drops a pick that names no assistant any more", () => {
  test("kept before the settings arrive, dropped once they show it gone", () => {
    const settings = (ids: string[]) =>
      ({ assistants: ids.map((id) => ({ id, name: id, tags: [] })) }) as unknown as Settings;

    expect(eventsAssistantFor(null, "web-assistant")).toBe("web-assistant");
    expect(eventsAssistantFor(settings(["web-assistant"]), "web-assistant")).toBe("web-assistant");
    expect(eventsAssistantFor(settings(["phone-assistant"]), "web-assistant")).toBeNull();
    expect(eventsAssistantFor(settings(["web-assistant"]), null)).toBeNull();
    // A crew member is never a browser's pick (the page falls back to the phone's, so does the stream).
    const withCrewMember = {
      assistants: [{ id: "vera", name: "Vera", tags: [CREW_MEMBERS_TAG_ID] }],
    } as unknown as Settings;
    expect(eventsAssistantFor(withCrewMember, "vera")).toBeNull();
  });

  test("review minor 1: a phone whose own assistant is a crew member falls back to one that is not", () => {
    const settings = {
      assistantId: "vera",
      assistants: [
        { id: "vera", name: "Vera", tags: [CREW_MEMBERS_TAG_ID] },
        { id: "helper", name: "Helper", tags: [] },
      ],
    } as unknown as Settings;
    expect(resolveCurrentAssistantId(settings, null)).toBe("helper");
    expect(resolveCurrentAssistantId(settings, "vera")).toBe("helper");
    expect(resolveCurrentAssistantId({ ...settings, assistantId: "helper" } as Settings, null)).toBe("helper");
  });
});
