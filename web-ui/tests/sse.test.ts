import { afterEach, describe, expect, test, vi } from "vitest";

import { createSseParser, sse, type ApiError, type SSEEvent } from "~/services/api";

import {
  jsonResponse,
  liveStreams,
  mockFetch,
  networkError,
  sseEvent,
  sseResponse,
  storeToken,
} from "./helpers";

function collect(chunks: string[]): SSEEvent<unknown>[] {
  const events: SSEEvent<unknown>[] = [];
  const parser = createSseParser<unknown>((event) => events.push(event));
  for (const chunk of chunks) parser.push(chunk);
  return events;
}

describe("SSE parser", () => {
  const stream =
    sseEvent("snapshot", { seq: 1, title: "a" }, "1") +
    ": heartbeat\n\n" +
    sseEvent("node_update", { seq: 2 }, "2");

  test("reads events with their name, data and id", () => {
    expect(collect([stream])).toEqual([
      { event: "snapshot", data: { seq: 1, title: "a" }, id: "1" },
      { event: "node_update", data: { seq: 2 }, id: "2" },
    ]);
  });

  test("gives the same events however the stream is split", () => {
    const whole = collect([stream]);
    for (let at = 1; at < stream.length; at += 1) {
      expect(collect([stream.slice(0, at), stream.slice(at)])).toEqual(whole);
    }
    expect(collect(stream.split(""))).toEqual(whole);
  });

  test("accepts CRLF line endings, also split between CR and LF", () => {
    const crlf = stream.replaceAll("\n", "\r\n");
    expect(collect([crlf])).toEqual(collect([stream]));
    const cut = crlf.indexOf("\r\n") + 1;
    expect(collect([crlf.slice(0, cut), crlf.slice(cut)])).toEqual(collect([stream]));
  });

  test("skips heartbeats and comments", () => {
    expect(collect([": heartbeat\n\n", ":\n\n", ": ping\n"])).toEqual([]);
  });

  test("joins multi-line data with newlines", () => {
    const events = collect(["event: x\n", 'data: {"a":\n', "data: 1}\n", "\n"]);
    expect(events).toEqual([{ event: "x", data: { a: 1 }, id: undefined }]);
  });

  test("defaults the event name to message and drops data that is not JSON", () => {
    expect(collect(["data: not json\n\n", 'data: {"ok":true}\n\n'])).toEqual([
      { event: "message", data: { ok: true }, id: undefined },
    ]);
  });

  test("does not hand on an event the stream never finished", () => {
    expect(collect(['event: snapshot\ndata: {"seq":1}\n'])).toEqual([]);
  });
});

describe("sse() reconnects", () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  test("retries a dropped connection with exponential backoff, then delivers", async () => {
    vi.useFakeTimers();
    storeToken();
    const { requests } = mockFetch(networkError, networkError, (request) =>
      sseResponse(request, [sseEvent("snapshot", { seq: 1 }, "1")]),
    );
    const onReconnect = vi.fn();
    const onMessage = vi.fn();
    const onError = vi.fn();
    const onClose = vi.fn();

    const done = sse(
      "conversations/c1/stream",
      { onMessage, onReconnect, onError, onClose },
      {},
      {
        maxAttempts: 5,
        baseDelayMs: 500,
        maxDelayMs: 8_000,
      },
    );

    await vi.advanceTimersByTimeAsync(0);
    expect(onReconnect).toHaveBeenLastCalledWith(1, 500);
    await vi.advanceTimersByTimeAsync(500);
    expect(onReconnect).toHaveBeenLastCalledWith(2, 1000);
    await vi.advanceTimersByTimeAsync(1000);
    await done;

    expect(requests).toHaveLength(3);
    expect(onMessage).toHaveBeenCalledWith({ event: "snapshot", data: { seq: 1 }, id: "1" });
    expect(onError).not.toHaveBeenCalled();
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  test("a reconnect sends the last event id back", async () => {
    vi.useFakeTimers();
    const { requests } = mockFetch(
      (request) =>
        sseResponse(request, [sseEvent("snapshot", { seq: 7 }, "7")], { failAfter: true }),
      (request) => sseResponse(request, []),
    );

    const done = sse("conversations/c1/stream", { onMessage: () => {} }, {}, { baseDelayMs: 100 });
    await vi.advanceTimersByTimeAsync(100);
    await done;

    expect(requests).toHaveLength(2);
    expect(requests[0].headers.get("Last-Event-ID")).toBeNull();
    expect(requests[1].headers.get("Last-Event-ID")).toBe("7");
  });

  test("stops at once on 401 and asks for sign-in", async () => {
    vi.useFakeTimers();
    storeToken();
    const { requests } = mockFetch(() => jsonResponse(401, { error: "Unauthorized", code: 401 }));
    const authRequired = vi.fn();
    window.addEventListener("rikkahub:web-auth-required", authRequired);
    const onError = vi.fn();
    const onReconnect = vi.fn();

    await sse("events", { onMessage: () => {}, onError, onReconnect });
    await vi.advanceTimersByTimeAsync(60_000);

    window.removeEventListener("rikkahub:web-auth-required", authRequired);
    expect(requests).toHaveLength(1);
    expect(onReconnect).not.toHaveBeenCalled();
    expect((onError.mock.calls[0][0] as ApiError).code).toBe(401);
    expect(authRequired).toHaveBeenCalledTimes(1);
    expect(window.localStorage.getItem("rikkahub:web-auth")).toBeNull();
  });

  test("gives up after maxAttempts with the backoff capped", async () => {
    vi.useFakeTimers();
    const { requests } = mockFetch(() => jsonResponse(503, { error: "busy", code: 503 }));
    const delays: number[] = [];
    const onError = vi.fn();

    const done = sse(
      "events",
      { onMessage: () => {}, onError, onReconnect: (_attempt, delay) => delays.push(delay) },
      {},
      { maxAttempts: 4, baseDelayMs: 1000, maxDelayMs: 3000 },
    );
    await vi.advanceTimersByTimeAsync(20_000);
    await done;

    expect(delays).toEqual([1000, 2000, 3000, 3000]);
    expect(requests).toHaveLength(5);
    expect((onError.mock.calls[0][0] as ApiError).code).toBe(503);
  });

  test("an abort during the backoff stops without another request", async () => {
    vi.useFakeTimers();
    const { requests } = mockFetch(networkError);
    const controller = new AbortController();
    const onClose = vi.fn();
    const onError = vi.fn();

    const done = sse(
      "events",
      { onMessage: () => {}, onClose, onError },
      { signal: controller.signal },
    );
    await vi.advanceTimersByTimeAsync(0);
    controller.abort();
    await done;
    await vi.advanceTimersByTimeAsync(60_000);

    expect(requests).toHaveLength(1);
    expect(onError).not.toHaveBeenCalled();
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  test("a clean close by the server is not reconnected", async () => {
    vi.useFakeTimers();
    const { requests } = mockFetch((request) => sseResponse(request, [": heartbeat\n\n"]));
    const onReconnect = vi.fn();

    await sse("events", { onMessage: () => {}, onReconnect });
    await vi.advanceTimersByTimeAsync(60_000);

    expect(requests).toHaveLength(1);
    expect(onReconnect).not.toHaveBeenCalled();
  });
});

describe("sse() watchdog and clean-up", () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  test("a stream that brings nothing for the idle time is dropped and reconnected", async () => {
    vi.useFakeTimers();
    const live = liveStreams();
    const { requests } = mockFetch(live.handler);
    const onReconnect = vi.fn();
    const controller = new AbortController();

    void sse(
      "conversations/c1/stream",
      { onMessage: () => {}, onReconnect },
      { signal: controller.signal },
      { baseDelayMs: 500, idleTimeoutMs: 5_000 },
    );
    await vi.advanceTimersByTimeAsync(0);
    // Heartbeats count as life: twenty seconds of them and nothing reconnects.
    for (let second = 0; second < 20; second += 1) {
      live.streams[0].push(": heartbeat\n\n");
      await vi.advanceTimersByTimeAsync(1_000);
    }
    expect(onReconnect).not.toHaveBeenCalled();

    // Then the connection goes quiet without erroring or ending (the last heartbeat was 1 s ago).
    await vi.advanceTimersByTimeAsync(3_999);
    expect(onReconnect).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(1);
    expect(onReconnect).toHaveBeenCalledWith(1, 500);
    expect(requests[0].signal.aborted).toBe(true);
    await vi.advanceTimersByTimeAsync(500);
    expect(requests).toHaveLength(2);
    controller.abort();
  });

  test("the server's signed_out event stops the stream like a 401", async () => {
    vi.useFakeTimers();
    storeToken();
    const { requests } = mockFetch((request) =>
      sseResponse(request, [sseEvent("snapshot", { seq: 1 }, "1"), sseEvent("signed_out", {})], {
        keepOpen: true,
      }),
    );
    const authRequired = vi.fn();
    window.addEventListener("rikkahub:web-auth-required", authRequired);
    const onMessage = vi.fn();
    const onError = vi.fn();

    await sse("events", { onMessage, onError });
    await vi.advanceTimersByTimeAsync(60_000);

    window.removeEventListener("rikkahub:web-auth-required", authRequired);
    expect(onMessage).toHaveBeenCalledTimes(1);
    expect((onError.mock.calls[0][0] as ApiError).code).toBe(401);
    expect(requests).toHaveLength(1);
    expect(authRequired).toHaveBeenCalledTimes(1);
    expect(window.localStorage.getItem("rikkahub:web-auth")).toBeNull();
  });

  test("a failed stream cancels its body, not only its reader lock", async () => {
    vi.useFakeTimers();
    const live = liveStreams();
    mockFetch(live.handler);
    const onError = vi.fn();

    const done = sse(
      "events",
      {
        onMessage: () => {
          throw new Error("listener broke");
        },
        onError,
      },
      {},
      { maxAttempts: 0 },
    );
    await vi.advanceTimersByTimeAsync(0);
    live.streams[0].push(sseEvent("settings", {}));
    await done;

    expect(live.streams[0].state.cancelled).toBe(true);
    expect(onError).toHaveBeenCalledTimes(1);
  });

  test("the retry count resets only after an event was handled", async () => {
    vi.useFakeTimers();
    // Every attempt opens and delivers an event, but handling it fails: that is not a stream
    // that works again, so the attempts run out instead of looping forever.
    const { requests } = mockFetch((request) =>
      sseResponse(request, [sseEvent("snapshot", { seq: 1 })], { keepOpen: true }),
    );
    const onError = vi.fn();

    const done = sse(
      "events",
      {
        onMessage: () => {
          throw new TypeError("handler failed");
        },
        onError,
      },
      {},
      { maxAttempts: 2, baseDelayMs: 100 },
    );
    await vi.advanceTimersByTimeAsync(10_000);
    await done;

    expect(requests).toHaveLength(3);
    expect(onError).toHaveBeenCalledTimes(1);
  });

  test("backoffs leave no abort listeners behind", async () => {
    vi.useFakeTimers();
    mockFetch(networkError);
    const controller = new AbortController();
    let listening = 0;
    const add = controller.signal.addEventListener.bind(controller.signal);
    const remove = controller.signal.removeEventListener.bind(controller.signal);
    vi.spyOn(controller.signal, "addEventListener").mockImplementation((type, listener, options) => {
      if (type === "abort") listening += 1;
      add(type, listener, options);
    });
    vi.spyOn(controller.signal, "removeEventListener").mockImplementation((type, listener, options) => {
      if (type === "abort") listening -= 1;
      remove(type, listener, options);
    });

    const done = sse(
      "events",
      { onMessage: () => {} },
      { signal: controller.signal },
      { maxAttempts: 6, baseDelayMs: 100, maxDelayMs: 100 },
    );
    await vi.advanceTimersByTimeAsync(5_000);
    await done;

    expect(listening).toBe(0);
  });
});

