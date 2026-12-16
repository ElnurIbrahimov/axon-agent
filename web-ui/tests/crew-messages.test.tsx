import * as React from "react";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import { act, fireEvent, render, renderHook, screen, waitFor, within } from "@testing-library/react";
import { beforeAll, beforeEach, describe, expect, test, vi } from "vitest";

import i18n from "~/i18n";
import { ChatMessage } from "~/components/message/chat-message";
import { CrewComposerHead, CrewProvider, CrewTaskCard, useCrew } from "~/components/message/crew";
import { useCrewActions } from "~/hooks/use-crew-actions";
import { visibleNodeMessages } from "~/hooks/use-conversation-detail";
import { resolveCurrentAssistantId } from "~/hooks/use-current-assistant";
import { convertConversationToMarkdown } from "~/lib/export-markdown";
import { CREW_MEMBERS_TAG_ID, pickableAssistants, pickableTags } from "~/lib/crew";
import { useAppStore, useSettingsStore } from "~/stores";
import { ConversationDtoSchema } from "~/types/schemas";
import type { ConversationDto, CrewDto, MessageDto, Settings } from "~/types";

import { jsonResponse, mockFetch, storeToken } from "./helpers";

// B8c WT3: ChatMessage and its parts for every part and annotation, the crew's cards included, read
// from the contract fixtures the server writes.

function chat(name: string): ConversationDto {
  return ConversationDtoSchema.parse(JSON.parse(readFileSync(resolve(process.cwd(), "test/fixtures/contract", name), "utf-8")));
}

const oneToOne = chat("conversation.json");
const crewChat = chat("crew-chat.json");

function message(conversation: ConversationDto, id: number): { node: ConversationDto["messages"][number]; message: MessageDto } {
  const messageId = `e0000000-0000-4000-8000-${String(id).padStart(12, "0")}`;
  const node = conversation.messages.find((item) => item.messages.some((m) => m.id === messageId))!;
  return { node, message: node.messages.find((m) => m.id === messageId)! };
}

function renderIn(conversation: ConversationDto, id: number) {
  const { node, message: shown } = message(conversation, id);
  return render(
    <CrewProvider crew={conversation.crew} nodes={conversation.messages}>
      <ChatMessage node={node} message={shown} />
    </CrewProvider>,
  );
}

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

beforeEach(() => {
  useSettingsStore.setState({ settings: null });
});

describe("WT3: every part draws", () => {
  test("what he sent: text, image, video, audio and a document", () => {
    const { container } = renderIn(oneToOne, 1);
    expect(screen.getByText("Plan the trip to Gabala")).toBeTruthy();
    expect(container.querySelector('img[src="/api/files/path/upload/map.png"]')).toBeTruthy();
    expect(container.querySelector('video[src="/api/files/path/upload/clip.mp4"]')).toBeTruthy();
    expect(container.querySelector('audio[src="/api/files/path/upload/note.m4a"]')).toBeTruthy();
    expect(screen.getByText("notes.txt")).toBeTruthy();
  });

  test("a reply's thinking, tools (run, provider-side, waiting, refused, answered) and text", () => {
    const { container } = renderIn(oneToOne, 3);
    expect(screen.getByText(/Take the morning train/)).toBeTruthy();
    fireEvent.click(screen.getByText(/Expand \d+ thinking step/));
    const text = container.textContent ?? "";
    expect(text).toContain("Trains or flights?");
    for (const shown of ["Web search: gabala", "Tool call: web_search", "Tool call: web_fetch", "Denied: Not now"]) {
      expect(text, shown).toContain(shown);
    }
  });

  test("the tool waiting for approval offers the phone's standing grant", () => {
    const { node, message: shown } = message(oneToOne, 3);
    render(<ChatMessage node={node} message={shown} onToolApproval={vi.fn()} />);
    fireEvent.click(screen.getByText(/Expand \d+ thinking step/));
    expect(screen.getByRole("button", { name: "Allow in this chat" })).toBeTruthy();
  });

  test("a crew helper's result, and one that failed", () => {
    renderIn(oneToOne, 9);
    expect(screen.getByText("Two trains a day")).toBeTruthy();
    renderIn(oneToOne, 10);
    expect(screen.getByText("Timed out")).toBeTruthy();
  });

  test("retired parts say what they are", () => {
    const { container } = renderIn(oneToOne, 11);
    for (const type of ["search", "tool_call", "tool_result"]) {
      expect(container.textContent).toContain(`Unsupported content: ${type}`);
    }
  });
});

describe("WT3: every annotation draws where the phone draws it", () => {
  test("citations, memories, plan, reflection, the note sent while it worked, translation", () => {
    renderIn(oneToOne, 3);
    expect(screen.getByText("Gabala guide")).toBeTruthy();
    expect(screen.getByText("2 memories used")).toBeTruthy();
    expect(screen.getByRole("button", { name: /Plan · 2 steps · 1\/2/ })).toBeTruthy();
    expect(screen.getByText("Reflection · new approach")).toBeTruthy();
    expect(screen.getByText("use the blue one")).toBeTruthy();
    expect(screen.getByText("Prenez le train du matin.")).toBeTruthy();
  });

  test("who wrote a bridged message", () => {
    renderIn(oneToOne, 5);
    expect(screen.getByText("From Sam")).toBeTruthy();
  });

  test("a truncated reply and a stopped one say why", () => {
    renderIn(oneToOne, 6);
    expect(screen.getByText("Stopped early - the reply was cut off (token limit)")).toBeTruthy();
    renderIn(oneToOne, 8);
    expect(screen.getByText("Stopped - you cancelled this reply")).toBeTruthy();
  });

  test("a crew task's answer shows how each item is backed, in a 1:1 chat too", () => {
    const { container } = renderIn(oneToOne, 12);
    expect(screen.getByText("Backed by a tool result: 1/2")).toBeTruthy();
    const proofs = container.querySelector("[data-crew-proofs]")!;
    expect(within(proofs as HTMLElement).getByText("#i1 verified · Rex · search_web")).toBeTruthy();
    expect(within(proofs as HTMLElement).getByText("#i2 not done")).toBeTruthy();
  });

  test("a 1:1 chat with a lead shows no speaker: the lead's own turns only", () => {
    const { container } = renderIn(oneToOne, 3);
    expect(container.querySelector("[data-crew-speaker]")).toBeNull();
  });
});

describe("W8: a crew chat in the browser", () => {
  test("each member's message shows its name and face; a deleted member is a former member", () => {
    const { container } = renderIn(crewChat, 22);
    const speaker = container.querySelector("[data-crew-speaker]")!;
    expect(speaker.getAttribute("data-crew-speaker")).toBe("a0000000-0000-4000-8000-000000000002");
    expect(within(speaker as HTMLElement).getByText("Rex")).toBeTruthy();
    expect(within(speaker as HTMLElement).getByText("🦖")).toBeTruthy();
    renderIn(crewChat, 29);
    expect(screen.getByText("Former member")).toBeTruthy();
  });

  test("his reply to one member says so, and a whisper says who alone sees it (both ways)", () => {
    renderIn(crewChat, 21);
    expect(screen.getByText("Rex", { selector: "[data-crew-reply] span" })).toBeTruthy();
    renderIn(crewChat, 25);
    renderIn(crewChat, 26);
    expect(screen.getAllByText("Whisper · only Vera sees this")).toHaveLength(2);
  });

  test("a member that passed is one quiet chip, not an empty bubble", () => {
    const { container } = renderIn(crewChat, 27);
    expect(screen.getByText("Rex passed")).toBeTruthy();
    expect(container.querySelector("[data-message-bubble]")).toBeNull();
  });

  test("a near-copy folds under the reply it repeats: 'Vera agrees' opens it", () => {
    const shown = visibleNodeMessages(crewChat.messages).map(({ message: m }) => m.id);
    expect(shown).not.toContain("e0000000-0000-4000-8000-000000000023");
    expect(shown).toContain("e0000000-0000-4000-8000-000000000022");

    renderIn(crewChat, 22);
    expect(screen.queryByText("The train to Gabala, yes.")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Vera agrees" }));
    expect(screen.getByText("Vera said much the same:")).toBeTruthy();
    expect(screen.getByText("The train to Gabala, yes.")).toBeTruthy();
    expect(screen.getByTitle("Lead").textContent).toContain("🎉");
  });

  test("the crew's notes stay hidden, in the chat and the export", () => {
    const shown = visibleNodeMessages(crewChat.messages).map(({ message: m }) => m.id);
    expect(shown).not.toContain("e0000000-0000-4000-8000-000000000028");
    const markdown = convertConversationToMarkdown(crewChat, false);
    expect(markdown).not.toContain("in the crew's words");
    expect(markdown).not.toContain("The train to Gabala, yes.");
  });

  test("a split shows each member's option, and a changed mind what it was", () => {
    renderIn(crewChat, 24);
    expect(screen.getByText("They disagree")).toBeTruthy();
    expect(screen.getByText("Train")).toBeTruthy();
    expect(screen.getByText("Fly")).toBeTruthy();
    expect(screen.getByText("Vera changed their mind · was: Take the train")).toBeTruthy();
  });

  test("a split he settled says what he chose", () => {
    const { node, message: shown } = message(crewChat, 24);
    const decided: MessageDto = {
      ...shown,
      annotations: shown.annotations?.map((a) => (a.type === "room_split" ? { ...a, decided: "a0000000-0000-4000-8000-000000000002" } : a)),
    };
    render(
      <CrewProvider crew={crewChat.crew} nodes={crewChat.messages}>
        <ChatMessage node={node} message={decided} />
      </CrewProvider>,
    );
    expect(screen.getByText("You went with Rex")).toBeTruthy();
    expect(screen.queryByText("They disagree")).toBeNull();
  });
});

describe("W8: the crew-task card", () => {
  const crew = oneToOne.crew as CrewDto;

  test("goal, where it stands, and each item with who does it (a helper item works in the background)", () => {
    const { container } = render(<CrewTaskCard crew={crew} idle={false} />);
    expect(screen.getByText("Plan the trip")).toBeTruthy();
    expect(screen.getByText("Working · done 0/2")).toBeTruthy();
    const items = Array.from(container.querySelectorAll("[data-item-status]")).map((item) => item.textContent);
    expect(items).toEqual(["Find flightsCrew helper workingRex", "Book itLead"]);
    expect(screen.getByText("Crew task")).toBeTruthy();
  });

  test("paused, waiting on him, or with its crew gone, in the phone's words", () => {
    const { rerender } = render(<CrewTaskCard crew={crew} idle />);
    expect(screen.getByText("Paused. Your next message carries it on.")).toBeTruthy();
    rerender(<CrewTaskCard crew={{ ...crew, task: { ...crew.task!, phase: "ask_owner", question: "Which day?" } }} idle />);
    expect(screen.getByText("Waiting on you: Which day?")).toBeTruthy();
    rerender(<CrewTaskCard crew={{ ...crew, crewGone: true }} idle />);
    expect(screen.getByText(/The crew is gone/)).toBeTruthy();
  });

  test("over today's budget, the lead answers alone", () => {
    render(<CrewComposerHead crew={{ ...(crewChat.crew as CrewDto), overBudget: true }} idle />);
    expect(screen.getByText("Today's crew budget is used up ($1). Only the lead answers.")).toBeTruthy();
  });
});

describe("W7: crew members are hidden assistants", () => {
  const settings = {
    assistantId: "lead",
    assistants: [
      { id: "lead", name: "Lead", tags: [] },
      { id: "rex", name: "Rex", tags: [CREW_MEMBERS_TAG_ID] },
    ],
    assistantTags: [
      { id: "work", name: "Work" },
      { id: CREW_MEMBERS_TAG_ID, name: "Crew members" },
    ],
  } as unknown as Settings;

  test("never listed where the phone hides them, and never the browser's pick", () => {
    expect(pickableAssistants(settings).map((a) => a.id)).toEqual(["lead"]);
    expect(pickableTags(settings).map((tag) => tag.id)).toEqual(["work"]);
    expect(resolveCurrentAssistantId(settings, "rex")).toBe("lead");
  });
});

describe("fix round 1: what the reaction row leaves out, and who left", () => {
  test("a member's pass is never drawn; his own heart is the emoji alone", () => {
    const { container } = renderIn(crewChat, 21);
    expect(container.querySelector("[data-crew-reactions]")).toBeNull();
    renderIn(crewChat, 22);
    const heart = document.querySelector('[data-reaction="❤️"]')!;
    expect(heart.textContent).toBe("❤️");
    expect(screen.queryByText(/Former member/)).toBeNull();
  });

  test("someone who spoke and left the chat keeps a name and a face", () => {
    const { container } = renderIn(crewChat, 20);
    const speaker = container.querySelector("[data-crew-speaker]")!;
    expect(within(speaker as HTMLElement).getByText("Juno")).toBeTruthy();
    expect(within(speaker as HTMLElement).getByText("🦉")).toBeTruthy();
  });
});

function fakeActions() {
  return {
    endTask: vi.fn(() => Promise.resolve()),
    carryOn: vi.fn(() => Promise.resolve()),
    goWith: vi.fn(() => Promise.resolve()),
    settle: vi.fn(() => Promise.resolve()),
    hearOut: vi.fn(() => Promise.resolve()),
    runAsTask: vi.fn(),
  };
}

describe("fix round 1: the crew actions the phone has", () => {
  test("a split card: Go with Rex, or Let them settle it", async () => {
    const actions = fakeActions();
    const { node, message: split } = message(crewChat, 24);
    render(
      <CrewProvider crew={crewChat.crew} nodes={crewChat.messages} actions={actions}>
        <ChatMessage node={node} message={split} />
      </CrewProvider>,
    );
    fireEvent.click(screen.getByRole("button", { name: "Go with Rex" }));
    await waitFor(() => expect(actions.goWith).toHaveBeenCalledWith(split.id, "a0000000-0000-4000-8000-000000000002", "Train"));
    fireEvent.click(screen.getByRole("button", { name: "Let them settle it" }));
    await waitFor(() => expect(actions.settle).toHaveBeenCalledWith(split.id, ["Rex", "Vera"]));
  });

  test("B8d merge: a member who left the chat since is not offered to go with", async () => {
    const actions = fakeActions();
    const { node, message: split } = message(crewChat, 24);
    const rex = crewChat.crew!.members.find((member) => member.name === "Rex")!;
    // Rex was removed from the chat: his old messages keep his face (speakers), the card no button.
    const crew = {
      ...crewChat.crew!,
      members: crewChat.crew!.members.filter((member) => member.id !== rex.id),
      speakers: [...(crewChat.crew!.speakers ?? []), rex],
    };
    render(
      <CrewProvider crew={crew} nodes={crewChat.messages} actions={actions}>
        <ChatMessage node={node} message={split} />
      </CrewProvider>,
    );
    expect(screen.getByText("Rex")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "Go with Rex" })).toBeNull();
    expect(screen.getByRole("button", { name: "Go with Vera" })).toBeTruthy();
    // "Let them settle it" names only those still in the chat, as the phone's does.
    fireEvent.click(screen.getByRole("button", { name: "Let them settle it" }));
    await waitFor(() => expect(actions.settle).toHaveBeenCalledWith(split.id, ["Vera"]));
  });

  test("the task card: Carry on while it waits on him, and End task", async () => {
    const actions = fakeActions();
    const crew = oneToOne.crew as CrewDto;
    const { rerender } = render(<CrewTaskCard crew={crew} idle actions={actions} />);
    fireEvent.click(screen.getByRole("button", { name: "Carry on" }));
    await waitFor(() => expect(actions.carryOn).toHaveBeenCalledTimes(1));
    fireEvent.click(screen.getByRole("button", { name: "End task" }));
    await waitFor(() => expect(actions.endTask).toHaveBeenCalledTimes(1));
    rerender(<CrewTaskCard crew={crew} idle={false} actions={actions} />);
    expect(screen.queryByRole("button", { name: "Carry on" })).toBeNull();
    rerender(<CrewTaskCard crew={{ ...crew, crewGone: true }} idle actions={actions} />);
    expect(screen.queryByRole("button", { name: "Carry on" })).toBeNull();
    expect(screen.getByRole("button", { name: "End task" })).toBeTruthy();
  });

  test("a member's proposal: Run as crew task puts it in the composer", () => {
    const actions = fakeActions();
    const { node, message: said } = message(crewChat, 22);
    const proposing: MessageDto = { ...said, parts: [{ type: "text", text: "We could split it up.\nCREW TASK: compare three hotels" }] };
    render(
      <CrewProvider crew={crewChat.crew} nodes={crewChat.messages} actions={actions}>
        <ChatMessage node={node} message={proposing} />
      </CrewProvider>,
    );
    fireEvent.click(screen.getByRole("button", { name: "Run as crew task" }));
    expect(actions.runAsTask).toHaveBeenCalledWith("compare three hotels");
  });

  test("each action asks the phone what the phone's own button does", async () => {
    storeToken();
    const { requests, bodies } = mockFetch(() => jsonResponse(200, { status: "ok" }));
    const { result } = renderHook(() => useCrewActions("c2"));
    const actions = result.current!;
    await act(async () => {
      await actions.goWith("m24", "rex", "Train");
      await actions.settle("m24", ["Rex", "Vera"]);
      await actions.endTask();
      await actions.carryOn();
      await actions.hearOut("vera", "Vera");
    });
    const sent = requests.map((request, index) => [new URL(request.url).pathname, bodies[index] ? JSON.parse(bodies[index]) : null]);
    expect(sent).toEqual([
      ["/api/conversations/c2/split", { messageId: "m24", decided: "rex" }],
      ["/api/conversations/c2/messages", { parts: [{ type: "text", text: "Let's go with this: Train" }], replyTo: "rex" }],
      ["/api/conversations/c2/split", { messageId: "m24", decided: "settle" }],
      [
        "/api/conversations/c2/messages",
        { parts: [{ type: "text", text: "@Rex @Vera you disagree. Answer each other's point in one or two sentences and agree on one option." }] },
      ],
      ["/api/conversations/c2/crew-task/end", null],
      ["/api/conversations/c2/messages", { parts: [{ type: "text", text: "Carry on" }] }],
      ["/api/conversations/c2/messages", { parts: [{ type: "text", text: "Hear Vera out" }], replyTo: "vera", hearOut: true }],
    ]);
    act(() => actions.runAsTask("compare three hotels"));
    expect(useAppStore.getState().drafts.c2?.text).toBe("Crew task: compare three hotels");
  });
});

describe("fix round 1: a streamed chunk does not re-draw the timeline", () => {
  test("the crew stays the same while the messages change; only the reaction rows read them", () => {
    let crewReads = 0;
    const Probe = React.memo(() => {
      useCrew();
      crewReads += 1;
      return null;
    });
    const { rerender } = render(
      <CrewProvider crew={crewChat.crew} nodes={crewChat.messages}>
        <Probe />
      </CrewProvider>,
    );
    // A node update: new messages, and a snapshot's new but equal crew.
    const chunk = crewChat.messages.map((node) => ({ ...node }));
    rerender(
      <CrewProvider crew={JSON.parse(JSON.stringify(crewChat.crew))} nodes={chunk}>
        <Probe />
      </CrewProvider>,
    );
    expect(crewReads).toBe(1);
    rerender(
      <CrewProvider crew={{ ...(crewChat.crew as CrewDto), overBudget: true }} nodes={chunk}>
        <Probe />
      </CrewProvider>,
    );
    expect(crewReads).toBe(2);
  });
});
