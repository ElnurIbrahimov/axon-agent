import { act, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";

vi.mock("sonner", () => ({
  toast: { error: vi.fn(), success: vi.fn(), loading: vi.fn(), dismiss: vi.fn() },
}));

import { ConnectionStatusBar, StreamStatusBanner } from "~/components/stream-status-banner";
import { subscribeToEvent } from "~/services/events";
import { CONVERSATION_STREAM_RETRY, useConversationDetail } from "~/hooks/use-conversation-detail";

import {
  conversation,
  jsonResponse,
  liveStreams,
  message,
  mockFetch,
  networkError,
  node,
  sseEvent,
  sseResponse,
  storeToken,
  type FetchHandler,
} from "./helpers";

const CHAT = conversation("c1", [node("n1", message("m1", "USER", "hi"))]);
const noSummary = () => {};

function Harness() {
  const { detail, streamStatus, retryStream } = useConversationDetail("c1", noSummary);
  return (
    <div>
      {detail ? <StreamStatusBanner status={streamStatus} onRetry={retryStream} /> : null}
      <span data-testid="title">{detail?.title ?? ""}</span>
    </div>
  );
}

/** The detail GET answers [CHAT]; stream requests go through [streams] in order. */
function serve(...streams: FetchHandler[]) {
  let streamCalls = 0;
  return mockFetch((request) => {
    if (new URL(request.url).pathname === "/api/conversations/c1") return jsonResponse(200, CHAT);
    const handler = streams[Math.min(streamCalls, streams.length - 1)];
    streamCalls += 1;
    return handler(request);
  });
}

const streamCount = (requests: Request[]) =>
  requests.filter((request) => request.url.endsWith("/stream")).length;

describe("conversation stream banner", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    storeToken();
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  test("shows Reconnecting… while a dropped stream is retried, and clears once it is back", async () => {
    const renamed = { ...CHAT, title: "Back live" };
    const { requests } = serve(networkError, (request) =>
      sseResponse(
        request,
        [
          sseEvent(
            "snapshot",
            { type: "snapshot", seq: 1, conversation: renamed, serverTime: 1 },
            "1",
          ),
        ],
        {
          keepOpen: true,
        },
      ),
    );

    render(<Harness />);
    await act(() => vi.advanceTimersByTimeAsync(0));

    expect(screen.getByRole("status").textContent).toContain("Reconnecting…");

    await act(() => vi.advanceTimersByTimeAsync(CONVERSATION_STREAM_RETRY.baseDelayMs));

    expect(streamCount(requests)).toBe(2);
    expect(screen.queryByRole("status")).toBeNull();
    expect(screen.getByTestId("title").textContent).toBe("Back live");
  });

  test("says the connection is lost when retries run out, and Retry connects again", async () => {
    const { requests } = serve(
      ...Array.from({ length: CONVERSATION_STREAM_RETRY.maxAttempts + 1 }, () => networkError),
      (request) => sseResponse(request, [], { keepOpen: true }),
    );

    render(<Harness />);
    await act(() => vi.advanceTimersByTimeAsync(60_000));

    expect(streamCount(requests)).toBe(CONVERSATION_STREAM_RETRY.maxAttempts + 1);
    expect(screen.getByRole("alert").textContent).toContain("Lost the connection");

    fireEvent.click(screen.getByText("Retry"));
    await act(() => vi.advanceTimersByTimeAsync(0));

    expect(streamCount(requests)).toBe(CONVERSATION_STREAM_RETRY.maxAttempts + 2);
    expect(screen.queryByRole("alert")).toBeNull();
  });

  test("a 401 on the chat stream says signed out, not lost", async () => {
    serve(() => jsonResponse(401, { error: "Unauthorized", code: 401 }));

    render(<Harness />);
    await act(() => vi.advanceTimersByTimeAsync(0));

    const bar = screen.getByRole("alert");
    expect(bar.textContent).toContain("Signed out");
    expect(bar.textContent).not.toContain("Lost the connection");
    expect(screen.queryByText("Retry")).toBeNull();
  });

  test("a chat stream that goes quiet for 5 s shows Reconnecting…", async () => {
    const live = liveStreams();
    serve(live.handler);

    render(<Harness />);
    await act(() => vi.advanceTimersByTimeAsync(0));
    live.streams[0].push(
      sseEvent("snapshot", { type: "snapshot", seq: 1, conversation: CHAT, serverTime: 1 }, "1"),
    );
    await act(() => vi.advanceTimersByTimeAsync(CONVERSATION_STREAM_RETRY.idleTimeoutMs - 1));
    expect(screen.queryByRole("status")).toBeNull();

    await act(() => vi.advanceTimersByTimeAsync(1));

    expect(screen.getByRole("status").textContent).toContain("Reconnecting…");
  });

  test("the detail GET answering after the stream's snapshot does not overwrite it", async () => {
    let answerGet: (response: Response) => void = () => {};
    mockFetch((request) => {
      if (new URL(request.url).pathname === "/api/conversations/c1") {
        return new Promise<Response>((resolve) => {
          answerGet = resolve;
        });
      }
      return sseResponse(
        request,
        [
          sseEvent(
            "snapshot",
            { type: "snapshot", seq: 1, conversation: { ...CHAT, title: "From the stream" }, serverTime: 1 },
            "1",
          ),
        ],
        { keepOpen: true },
      );
    });

    render(<Harness />);
    await act(() => vi.advanceTimersByTimeAsync(0));
    expect(screen.getByTestId("title").textContent).toBe("From the stream");

    answerGet(jsonResponse(200, { ...CHAT, title: "Older copy" }));
    await act(() => vi.advanceTimersByTimeAsync(0));

    expect(screen.getByTestId("title").textContent).toBe("From the stream");
  });
});

describe("the bar also covers /api/events", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    storeToken();
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  test("a dropped events stream shows Reconnecting… with no chat open", async () => {
    mockFetch(networkError);
    render(<ConnectionStatusBar chatStatus="live" onRetry={() => {}} />);
    expect(screen.queryByRole("status")).toBeNull();

    const stop = subscribeToEvent("settings", () => {});
    await act(() => vi.advanceTimersByTimeAsync(0));

    expect(screen.getByRole("status").textContent).toContain("Reconnecting…");
    act(() => stop());
    expect(screen.queryByRole("status")).toBeNull();
  });
});

