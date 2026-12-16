import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { beforeAll, beforeEach, describe, expect, test, vi } from "vitest";

const toastMock = vi.hoisted(() => ({
  loading: vi.fn(() => "t"),
  dismiss: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
  info: vi.fn(),
  warning: vi.fn(),
}));
vi.mock("sonner", () => ({ toast: toastMock, Toaster: () => null }));

import i18n from "~/i18n";
import { ChatMessage } from "~/components/message/chat-message";
import { chatCost, formatUsd } from "~/components/message/message-extras";
import { ToolPart } from "~/components/message/parts/tool-part";
import { visibleNodeMessages } from "~/hooks/use-conversation-detail";
import { describeError } from "~/lib/error";
import { convertConversationToMarkdown } from "~/lib/export-markdown";
import { ApiError } from "~/services/api";
import { useSettingsStore } from "~/stores";
import type { MessageDto, Settings, ToolPart as UIToolPart } from "~/types";

import { conversation, message, node } from "./helpers";

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

beforeEach(() => {
  toastMock.error.mockClear();
  useSettingsStore.setState({ settings: null });
});

const reply = (extra: Partial<MessageDto>): MessageDto => ({
  ...message("r1", "ASSISTANT", "Here you go."),
  ...extra,
});

describe("W7: what the phone hides, the browser hides", () => {
  const job: MessageDto = { ...message("m0", "USER", "[System] run the job"), appOrigin: "scheduled_job", hiddenInChat: true };
  const chat = conversation("c1", [
    node("n0", job),
    node("n1", message("m1", "USER", "thanks")),
    node("n2", message("m2", "ASSISTANT", "welcome")),
  ]);

  test("the timeline leaves out a message the server marks hidden", () => {
    expect(visibleNodeMessages(chat.messages).map(({ message }) => message.id)).toEqual(["m1", "m2"]);
  });

  test("so does the markdown export", () => {
    const markdown = convertConversationToMarkdown(chat, false);
    expect(markdown).not.toContain("run the job");
    expect(markdown).toContain("thanks");
  });
});

describe("W12: shown under a reply, like the app", () => {
  test("the plan card counts its steps and how far it got", () => {
    render(
      <ChatMessage
        node={node("n1")}
        message={reply({ annotations: [{ type: "plan", steps: ["Look", "Fix"], statuses: ["done", "running"] }] })}
      />,
    );
    const toggle = screen.getByRole("button", { name: /Plan · 2 steps · 1\/2/ });
    expect(screen.queryByText("2. Fix")).toBeNull();
    fireEvent.click(toggle);
    expect(screen.getByText("2. Fix")).toBeTruthy();
  });

  test("a reflection that gave up shows its reason at once", () => {
    render(
      <ChatMessage
        node={node("n1")}
        message={reply({ annotations: [{ type: "reflection", gaveUp: true, note: "Another try will not help." }] })}
      />,
    );
    expect(screen.getByText("Reflection · stopped")).toBeTruthy();
    expect(screen.getByText("Another try will not help.")).toBeTruthy();
  });

  test("the memories the turn used show as one chip", () => {
    render(
      <ChatMessage
        node={node("n1")}
        message={reply({
          annotations: [
            { type: "recalled_memory", ids: [1, 2], count: 2 },
            { type: "recalled_memory", ids: [3], count: 1 },
          ],
        })}
      />,
    );
    expect(screen.getByText("3 memories used")).toBeTruthy();
  });

  test("a reply ended early says why, in the phone's words", () => {
    render(<ChatMessage node={node("n1")} message={reply({ stopReason: "truncated", finishReason: "length" })} />);
    expect(screen.getByText("Stopped early - the reply was cut off (token limit)")).toBeTruthy();
  });

  test("the notes he sent while it worked show under the reply", () => {
    render(
      <ChatMessage
        node={node("n1")}
        message={reply({ annotations: [{ type: "steer", text: "use the blue one", partIndex: 1, atMs: 5 }] })}
      />,
    );
    expect(screen.getByText("You, while it worked")).toBeTruthy();
    expect(screen.getByText("use the blue one")).toBeTruthy();
  });

  test("a translation shows under the message", () => {
    render(<ChatMessage node={node("n1")} message={reply({ translation: "Voilà." })} />);
    expect(screen.getByText("Translation")).toBeTruthy();
    expect(screen.getByText("Voilà.")).toBeTruthy();
  });

  test("the cost shows with the token counts", () => {
    useSettingsStore.setState({
      settings: { displaySetting: { showTokenUsage: true } } as unknown as Settings,
    });
    render(
      <ChatMessage
        node={node("n1")}
        message={reply({
          usage: { promptTokens: 1000, completionTokens: 50, cachedTokens: 0, totalTokens: 1050 },
          cost: { usd: 0.0312, estimated: true },
        })}
      />,
    );
    expect(screen.getByText("~$0.03")).toBeTruthy();
  });

  test("a chat's total cost counts every version and says when it is a floor", () => {
    const priced = { ...message("a", "ASSISTANT", "x"), usage: { promptTokens: 1, completionTokens: 1, cachedTokens: 0, totalTokens: 2 }, cost: { usd: 0.5, estimated: false } };
    const older = { ...priced, id: "b", cost: { usd: 0.25, estimated: false } };
    const unpriced = { ...priced, id: "c", cost: null };
    expect(chatCost(conversation("c", [node("n", priced, older)]))).toEqual({ usd: 0.75, estimated: false });
    expect(chatCost(conversation("c", [node("n", priced), node("m", unpriced)]))).toEqual({ usd: 0.5, estimated: true });
    expect(formatUsd(0.004)).toBe("<$0.01");
    expect(formatUsd(4)).toBe("$4");
  });

  test("the more-actions menu stars and unstars the message", async () => {
    const onToggleFavorite = vi.fn(() => Promise.resolve());
    const starred = { ...node("n1", reply({})), isFavorite: true };
    const { rerender } = render(
      <ChatMessage node={node("n1", reply({}))} message={reply({})} onToggleFavorite={onToggleFavorite} />,
    );
    fireEvent.keyDown(screen.getByLabelText("More actions"), { key: "Enter" });
    fireEvent.click(await screen.findByText("Add favorite"));
    await waitFor(() => expect(onToggleFavorite).toHaveBeenCalledWith("n1", true));

    rerender(<ChatMessage node={starred} message={reply({})} onToggleFavorite={onToggleFavorite} />);
    fireEvent.keyDown(screen.getByLabelText("More actions"), { key: "Enter" });
    fireEvent.click(await screen.findByText("Remove favorite"));
    await waitFor(() => expect(onToggleFavorite).toHaveBeenLastCalledWith("n1", false));
  });
});

describe("W11: Allow in this chat", () => {
  const pending: UIToolPart = {
    type: "tool",
    toolCallId: "call-1",
    toolName: "web_fetch",
    input: JSON.stringify({ url: "https://example.com" }),
    output: [],
    approvalState: { type: "pending" },
  };

  test("the card offers the standing grant the phone offers, and asks for scope chat", async () => {
    const onToolApproval = vi.fn(() => Promise.resolve());
    render(
      <ToolPart
        tool={pending}
        onToolApproval={onToolApproval}
        grantOffer={{ toolCallId: "call-1", scope: "chat" }}
      />,
    );
    fireEvent.click(screen.getByRole("button", { name: "Allow in this chat" }));
    await waitFor(() =>
      expect(onToolApproval).toHaveBeenCalledWith("call-1", true, "", undefined, "chat", "web_fetch"),
    );
  });

  test("a shell read of one host offers that host for the task", () => {
    render(
      <ToolPart
        tool={pending}
        onToolApproval={vi.fn()}
        grantOffer={{ toolCallId: "call-1", scope: "host", host: "api.example.com" }}
      />,
    );
    expect(screen.getByRole("button", { name: "Allow api.example.com for this task" })).toBeTruthy();
  });

  test("a grant the app does not offer reads plainly, and the button goes", async () => {
    expect(describeError(new ApiError("no_chat_grant", 409), "x")).toMatch(/only be allowed once/);
    const onToolApproval = vi.fn(() => Promise.reject(new ApiError("no_chat_grant", 409)));
    render(
      <ToolPart tool={pending} onToolApproval={onToolApproval} grantOffer={{ toolCallId: "call-1", scope: "chat" }} />,
    );
    fireEvent.click(screen.getByRole("button", { name: "Allow in this chat" }));

    await waitFor(() => expect(toastMock.error).toHaveBeenCalledTimes(1));
    expect(toastMock.error.mock.calls[0][0]).toMatch(/only be allowed once/);
    expect(screen.queryByRole("button", { name: "Allow in this chat" })).toBeNull();
    expect(screen.getByLabelText("Approve")).toBeTruthy();
  });

  test("no offer, no standing grant: Approve stays once", () => {
    render(<ToolPart tool={pending} onToolApproval={vi.fn()} />);
    expect(screen.queryByRole("button", { name: /Allow in this chat|for this task/ })).toBeNull();
  });

  test("the reply passes each pending tool its own offer", () => {
    const withTool = reply({
      parts: [pending],
      grantOffers: [{ toolCallId: "call-1", scope: "task" }],
    });
    const { container } = render(<ChatMessage node={node("n1")} message={withTool} onToolApproval={vi.fn()} />);
    expect(within(container).getByRole("button", { name: "Allow for this task" })).toBeTruthy();
  });
});
