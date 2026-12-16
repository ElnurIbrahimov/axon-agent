import { vi } from "vitest";

import type { ConversationDto, MessageDto, MessageNodeDto, MessageRole } from "~/types";

export type FetchHandler = (request: Request) => Response | Promise<Response>;

/**
 * Replaces `fetch` (ky calls the global one per request) with a queue of handlers, one per
 * request in order; the last handler repeats. `requests` records every request made, `bodies`
 * the text of each one's body ("" for none), read before the handler sees it.
 */
export function mockFetch(...handlers: FetchHandler[]) {
  const requests: Request[] = [];
  const bodies: string[] = [];
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const request = input instanceof Request ? input : new Request(String(input), init);
    requests.push(request);
    const index = requests.length - 1;
    bodies[index] = "";
    if (request.body) bodies[index] = await request.clone().text();
    const handler = handlers[Math.min(index, handlers.length - 1)];
    return handler(request);
  });
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, requests, bodies };
}

export function jsonResponse(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json" },
  });
}

export const networkError: FetchHandler = () => Promise.reject(new TypeError("Failed to fetch"));

/**
 * An event stream that sends [chunks] and then closes (or, with `keepOpen`, stays open until the
 * request is aborted, then fails like a real aborted fetch).
 */
export function sseResponse(
  request: Request,
  chunks: string[],
  options: { keepOpen?: boolean; failAfter?: boolean } = {},
): Response {
  const encoder = new TextEncoder();
  let next = 0;
  // Chunks go out one per read; an error raised while chunks are still queued would drop them.
  const body = new ReadableStream<Uint8Array>({
    pull(controller) {
      if (next < chunks.length) {
        controller.enqueue(encoder.encode(chunks[next]));
        next += 1;
        return;
      }
      if (options.failAfter) {
        controller.error(new TypeError("network connection lost"));
        return;
      }
      if (!options.keepOpen) {
        controller.close();
        return;
      }
      return new Promise<void>((resolve) => {
        const abort = () => {
          controller.error(new DOMException("The operation was aborted.", "AbortError"));
          resolve();
        };
        if (request.signal.aborted) abort();
        else request.signal.addEventListener("abort", abort);
      });
    },
  });
  return new Response(body, { status: 200, headers: { "content-type": "text/event-stream" } });
}

export function sseEvent(event: string, data: unknown, id?: string): string {
  return `${id ? `id: ${id}\n` : ""}event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
}

export function message(id: string, role: MessageRole, text: string): MessageDto {
  return { id, role, parts: [{ type: "text", text }], createdAt: "2026-12-15T10:00:00" };
}

export function node(id: string, ...messages: MessageDto[]): MessageNodeDto {
  return { id, messages, selectIndex: 0 };
}

export function conversation(id: string, nodes: MessageNodeDto[]): ConversationDto {
  return {
    id,
    assistantId: "a1",
    title: "Chat",
    messages: nodes,
    chatSuggestions: [],
    isPinned: false,
    createAt: 1,
    updateAt: 2,
    isGenerating: false,
  };
}

/** A token the api client will send (valid for an hour). */
export function storeToken(token = "tok-1") {
  window.localStorage.setItem(
    "rikkahub:web-auth",
    JSON.stringify({ token, expiresAt: Date.now() + 3_600_000 }),
  );
}

/**
 * An event stream the test writes to over time: `push` sends a chunk, `close` ends it; an abort of
 * the request fails it like a real fetch. `cancelled` turns true when the reader cancels the body.
 */
export function liveStream(request: Request) {
  const encoder = new TextEncoder();
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const state = { cancelled: false, closed: false };
  const body = new ReadableStream<Uint8Array>({
    start(c) {
      controller = c;
      request.signal.addEventListener("abort", () => {
        if (state.closed) return;
        state.closed = true;
        controller.error(new DOMException("The operation was aborted.", "AbortError"));
      });
    },
    cancel() {
      state.cancelled = true;
      state.closed = true;
    },
  });
  return {
    response: new Response(body, { status: 200, headers: { "content-type": "text/event-stream" } }),
    push(text: string) {
      if (!state.closed) controller.enqueue(encoder.encode(text));
    },
    close() {
      if (state.closed) return;
      state.closed = true;
      controller.close();
    },
    state,
  };
}

/** Collects the [liveStream]s a mocked fetch hands out, in order. */
export function liveStreams() {
  const streams: ReturnType<typeof liveStream>[] = [];
  const handler: FetchHandler = (request) => {
    const stream = liveStream(request);
    streams.push(stream);
    return stream.response;
  };
  return { streams, handler };
}
