import { act, fireEvent, render, renderHook, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeAll, beforeEach, describe, expect, test, vi } from "vitest";

const toastMock = vi.hoisted(() => ({
  loading: vi.fn(() => "t"),
  dismiss: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
}));
vi.mock("sonner", () => ({ toast: toastMock, Toaster: () => null }));

import i18n from "~/i18n";
import { DailyBriefDivider } from "~/components/daily-brief-divider";
import { MemorySheet, MemorySheetContext } from "~/components/memory-sheet";
import { ChatMessage } from "~/components/message/chat-message";
import { WebAuthGate } from "~/components/web-auth-gate";
import { WebSessionMenu } from "~/components/web-session-menu";
import { addCosts, CHILD_COST_POLL_MS, CHILD_COST_SETTLE_MS, useChildCost } from "~/hooks/use-child-cost";
import { dailyBriefLabel, dailyBriefTurnsBefore } from "~/lib/daily-brief";
import { showNoticeFromBeforeReload } from "~/lib/reload-notice";
import type { MessageDto } from "~/types";

import { jsonResponse, message, mockFetch, node, storeToken } from "./helpers";

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

beforeEach(() => {
  storeToken();
});

afterEach(() => {
  vi.useRealTimers();
});

function turn(id: string, text: string, appOrigin: string, createdAt = "2026-11-25T07:00:00"): MessageDto {
  return { ...message(id, "USER", text), appOrigin, hiddenInChat: true, createdAt };
}

describe("leftover: the Daily brief divider", () => {
  test("each brief's first shown reply opens with its turn, the turn itself stays hidden", () => {
    const legacy = node("n1", turn("t1", "(Daily brief for Tuesday, November 24)", "scheduled_job"));
    const tuesday = node("n2", message("m2", "ASSISTANT", "Tuesday brief"));
    const question = node("n3", message("m3", "USER", "more on rates?"));
    const answer = node("n4", message("m4", "ASSISTANT", "Rates held."));
    const today = node("n5", turn("t5", "[System] ... Compose", "daily_brief"));
    const wednesday = node("n6", message("m6", "ASSISTANT", "Wednesday brief"));
    const shown = new Set(["m2", "m3", "m4", "m6"]);

    const turns = dailyBriefTurnsBefore([legacy, tuesday, question, answer, today, wednesday], shown);

    expect([...turns.entries()].map(([id, brief]) => [id, brief.id])).toEqual([
      ["m2", "t1"],
      ["m6", "t5"],
    ]);
  });

  test("a brief still waiting for its reply has none yet, and other jobs never do", () => {
    const job = node("n1", turn("t1", "[System] Check the server", "scheduled_job"));
    const jobReply = node("n2", message("m2", "ASSISTANT", "Server is up"));
    const pending = node("n3", turn("t3", "[System] ... Compose", "daily_brief"));

    expect(dailyBriefTurnsBefore([job, jobReply, pending], new Set(["m2"])).size).toBe(0);
  });

  test("it names the brief and its day, as the phone does", () => {
    const brief = turn("t1", "x", "daily_brief", "2026-11-25T07:00:00");
    expect(dailyBriefLabel(brief)).toBe("Daily brief · Wednesday, November 25");
    render(<DailyBriefDivider turn={brief} />);
    expect(screen.getByText("Daily brief · Wednesday, November 25")).toBeTruthy();
  });
});

describe("leftover: the memory chip opens the memories", () => {
  const reply: MessageDto = {
    ...message("m1", "ASSISTANT", "Your sister lives in Baku."),
    annotations: [{ type: "recalled_memory", ids: [7, 3], count: 2 }],
  };

  test("tapping the chip opens the sheet for that reply", () => {
    const open = vi.fn();
    render(
      <MemorySheetContext.Provider value={open}>
        <ChatMessage node={node("n1", reply)} message={reply} />
      </MemorySheetContext.Provider>,
    );

    fireEvent.click(screen.getByText("2 memories used"));

    expect(open).toHaveBeenCalledWith("m1");
  });

  test("the sheet lists what the reply used, read from the phone", async () => {
    const { requests } = mockFetch(() =>
      jsonResponse(200, [
        { id: 7, content: "Sister lives in Baku", pinned: true },
        { id: 3, content: "Prefers short answers", pinned: false },
      ]),
    );
    render(<MemorySheet conversationId="c1" messageId="m1" onClose={() => {}} />);

    expect(await screen.findByText("Sister lives in Baku")).toBeTruthy();
    expect(screen.getByText("Prefers short answers")).toBeTruthy();
    expect(screen.getByLabelText("Pinned")).toBeTruthy();
    expect(new URL(requests[0].url).pathname).toBe("/api/conversations/c1/messages/m1/memories");
  });

  test("memories since forgotten say so", async () => {
    mockFetch(() => jsonResponse(200, []));
    render(<MemorySheet conversationId="c1" messageId="m1" onClose={() => {}} />);
    expect(await screen.findByText("These memories are no longer on the phone.")).toBeTruthy();
  });
});

describe("leftover: the chat's cost includes its sub-agents' spend", () => {
  test("their spend adds to the chat's own, an estimate keeps the ~", () => {
    expect(addCosts({ usd: 0.3, estimated: false }, { usd: 0.2, estimated: true })).toEqual({
      usd: 0.5,
      estimated: true,
    });
    expect(addCosts(null, { usd: 0.2, estimated: false })).toEqual({ usd: 0.2, estimated: false });
    expect(addCosts({ usd: 0.3, estimated: false }, { usd: 0, estimated: false })).toEqual({
      usd: 0.3,
      estimated: false,
    });
  });

  test("it is asked once the chat's own cost holds still, and again when it changes", async () => {
    vi.useFakeTimers();
    const { requests } = mockFetch(
      () => jsonResponse(200, { usd: 0.2, estimated: false }),
      () => jsonResponse(200, { usd: 0.25, estimated: true }),
    );
    const { result, rerender } = renderHook(({ key }) => useChildCost("c1", key), {
      initialProps: { key: "0.1|true" },
    });
    await act(() => vi.advanceTimersByTimeAsync(CHILD_COST_SETTLE_MS - 1));
    expect(requests).toHaveLength(0);
    await act(() => vi.advanceTimersByTimeAsync(1));
    await act(() => vi.advanceTimersByTimeAsync(0));
    expect(new URL(requests[0].url).pathname).toBe("/api/conversations/c1/child-cost");
    expect(result.current).toEqual({ usd: 0.2, estimated: false });

    rerender({ key: "0.3|false" });
    await act(() => vi.advanceTimersByTimeAsync(CHILD_COST_SETTLE_MS));
    await act(() => vi.advanceTimersByTimeAsync(0));
    expect(requests).toHaveLength(2);
    expect(result.current).toEqual({ usd: 0.25, estimated: true });
  });
});

describe("M10: the sub-agents' spend while a reply runs", () => {
  test("is asked again every few seconds, not only when the chat's own cost moves", async () => {
    vi.useFakeTimers();
    const { requests } = mockFetch(() => jsonResponse(200, { usd: 0.1, estimated: true }));
    renderHook(() => useChildCost("c1", "0.1|true", CHILD_COST_POLL_MS));
    await act(() => vi.advanceTimersByTimeAsync(CHILD_COST_SETTLE_MS));
    expect(requests).toHaveLength(1);

    // A second at a time: each ask is set up when React renders the tick.
    for (let second = 0; second < 2 * CHILD_COST_POLL_MS / 1_000 + 1; second += 1) {
      await act(() => vi.advanceTimersByTimeAsync(1_000));
    }

    expect(requests).toHaveLength(3);
  });
});

describe("leftover: signing out a sign-in older than sessions", () => {
  beforeEach(() => {
    window.sessionStorage.clear();
    toastMock.success.mockClear();
    toastMock.warning.mockClear();
    toastMock.error.mockClear();
  });

  async function signOutWith(answer: () => Response) {
    mockFetch((request) =>
      new URL(request.url).pathname === "/api/auth/logout" ? answer() : jsonResponse(200, []),
    );
    // The page reloads on sign-out: nothing said before it would be seen.
    const onSignedOut = vi.fn(() => {
      expect(toastMock.warning).not.toHaveBeenCalled();
      expect(toastMock.error).not.toHaveBeenCalled();
    });
    render(<WebSessionMenu onSignedOut={onSignedOut} />);
    fireEvent.click(screen.getByLabelText("Sign out and devices"));
    fireEvent.click(await screen.findByText("Sign out of this browser"));
    await waitFor(() => expect(onSignedOut).toHaveBeenCalledTimes(1));
    expect(window.localStorage.getItem("rikkahub:web-auth")).toBeNull();
  }

  test("I3: says, on the page that loads next, that the phone could not end it", async () => {
    await signOutWith(() => jsonResponse(200, { status: "signed_out", sessionEnded: false }));

    showNoticeFromBeforeReload();

    expect(toastMock.success).not.toHaveBeenCalled();
    expect(toastMock.warning).toHaveBeenCalledTimes(1);
    expect(toastMock.warning.mock.calls[0][0]).toMatch(/could not end this sign-in/);
    expect(toastMock.warning.mock.calls[0][1]).toMatchObject({ duration: Number.POSITIVE_INFINITY });
    // Once: a later page load says nothing.
    showNoticeFromBeforeReload();
    expect(toastMock.warning).toHaveBeenCalledTimes(1);
  });

  test("I3: and that the phone could not be reached", async () => {
    await signOutWith(() => jsonResponse(503, { error: "Phone unreachable", code: 503 }));

    showNoticeFromBeforeReload();

    expect(toastMock.error).toHaveBeenCalledTimes(1);
    expect(toastMock.error.mock.calls[0][0]).toMatch(/Could not reach the phone/);
  });
});

describe("M11: a sign-in in another tab closes this tab's form", () => {
  test("the form goes and the page starts again with the new sign-in", async () => {
    window.localStorage.removeItem("rikkahub:web-auth");
    const reload = vi.spyOn(window.location, "reload").mockImplementation(() => {});
    render(<WebAuthGate />);
    act(() => {
      window.dispatchEvent(
        new CustomEvent("rikkahub:web-auth-required", { detail: { message: "Signed out", code: 401 } }),
      );
    });
    expect(await screen.findByPlaceholderText("Access password")).toBeTruthy();

    const auth = JSON.stringify({ token: "tok-other-tab", expiresAt: Date.now() + 3_600_000 });
    window.localStorage.setItem("rikkahub:web-auth", auth);
    act(() => {
      window.dispatchEvent(new StorageEvent("storage", { key: "rikkahub:web-auth", newValue: auth }));
    });

    await waitFor(() => expect(screen.queryByPlaceholderText("Access password")).toBeNull());
    expect(reload).toHaveBeenCalledTimes(1);
  });
});
