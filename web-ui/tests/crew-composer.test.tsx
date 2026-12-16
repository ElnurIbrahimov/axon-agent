import * as React from "react";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, fireEvent, render, renderHook, screen, waitFor, within } from "@testing-library/react";
import type { useNavigate } from "react-router";
import { beforeAll, beforeEach, describe, expect, test, vi } from "vitest";

vi.mock("sonner", () => ({
  toast: { error: vi.fn(), success: vi.fn(), loading: vi.fn(() => "t"), dismiss: vi.fn(), info: vi.fn(), warning: vi.fn() },
}));

// The crew list's change event, fired by the test.
const eventListeners = vi.hoisted(() => new Map<string, (data: unknown) => void>());
vi.mock("~/services/events", async (original) => ({
  ...(await original<typeof import("~/services/events")>()),
  subscribeToEvent: (type: string, listener: (data: unknown) => void) => {
    eventListeners.set(type, listener);
    return () => eventListeners.delete(type);
  },
}));

import i18n from "~/i18n";
import { CrewChatsSection } from "~/components/crew-chats-section";
import { ChatInput, type ChatInputProps } from "~/components/input/chat-input";
import { SidebarProvider } from "~/components/ui/sidebar";
import { useDraftInputController } from "~/hooks/use-draft-input-controller";
import { insertMention, mentionAt, mentionItems } from "~/lib/crew";
import { EVENT_CREW_LIST_INVALIDATE } from "~/services/events";
import { useAppStore } from "~/stores";
import { ConversationDtoSchema } from "~/types/schemas";
import type { ConversationDto, Settings } from "~/types";

import { jsonResponse, mockFetch, storeToken } from "./helpers";

// B8c WT3/W8: the composer's `@` palette over the crew and its whisper; the crew chats in the side panel.

function chat(name: string): ConversationDto {
  return ConversationDtoSchema.parse(JSON.parse(readFileSync(resolve(process.cwd(), "test/fixtures/contract", name), "utf-8")));
}

const crewChat = chat("crew-chat.json");
const oneToOne = chat("conversation.json");
const REX = "a0000000-0000-4000-8000-000000000002";
const VERA = "a0000000-0000-4000-8000-000000000003";

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

beforeEach(() => {
  storeToken();
  useAppStore.setState({
    settings: {
      assistantId: "a1",
      assistants: [],
      providers: [],
      displaySetting: { sendOnEnter: true },
      searchServices: [],
      mcpServers: [],
      assistantTags: [],
      favoriteModels: [],
    } as unknown as Settings,
    webAssistantId: null,
    drafts: {},
  });
});

/** The composer as the page holds it: the text lives in the page's state. */
function Composer({ conversation, onSend, ...props }: Partial<ChatInputProps> & { conversation: ConversationDto | null }) {
  const [value, setValue] = React.useState("");
  return (
    <QueryClientProvider client={new QueryClient()}>
      <ChatInput
        value={value}
        attachments={[]}
        draftKey={conversation?.id ?? "home"}
        ready
        conversation={conversation}
        onValueChange={setValue}
        onAddParts={vi.fn()}
        onRemovePart={vi.fn()}
        onSend={onSend ?? vi.fn()}
        {...props}
      />
    </QueryClientProvider>
  );
}

function type(text: string) {
  const box = screen.getByRole("textbox") as HTMLTextAreaElement;
  fireEvent.change(box, { target: { value: text } });
  return box;
}

function options() {
  return screen.queryAllByRole("option").map((option) => option.textContent);
}

describe("W8/WT3: @ names the crew, like the phone's one palette", () => {
  test("a crew chat offers its members, then @everyone; a deleted member is not offered", () => {
    render(<Composer conversation={crewChat} />);
    type("@");
    expect(options()).toEqual(["Lead", "Rex", "Vera", "everyone"]);
  });

  test("typing narrows it, and Enter puts the name in with a space after it", () => {
    render(<Composer conversation={crewChat} />);
    const box = type("hi @ve");
    expect(options()).toEqual(["Vera"]);
    fireEvent.keyDown(box, { key: "Enter" });
    expect(box.value).toBe("hi @Vera ");
    expect(options()).toEqual([]);
  });

  test("arrows move the pick and Tab takes it; a click takes one too", () => {
    render(<Composer conversation={crewChat} />);
    const box = type("@");
    fireEvent.keyDown(box, { key: "ArrowDown" });
    expect(screen.getByRole("option", { selected: true }).textContent).toBe("Rex");
    fireEvent.keyDown(box, { key: "Tab" });
    expect(box.value).toBe("@Rex ");
    type("@Rex and @ev");
    fireEvent.click(screen.getByRole("option", { name: /everyone/ }));
    expect(box.value).toBe("@Rex and @everyone ");
  });

  test("Escape closes it, and Enter then sends as usual", async () => {
    const onSend = vi.fn(() => Promise.resolve());
    render(<Composer conversation={crewChat} onSend={onSend} />);
    const box = type("@R");
    fireEvent.keyDown(box, { key: "Escape" });
    expect(options()).toEqual([]);
    fireEvent.keyDown(box, { key: "Enter" });
    await waitFor(() => expect(onSend).toHaveBeenCalledTimes(1));
  });

  test("a 1:1 chat with a lead offers its crew with what each is good at, and no everyone", () => {
    render(<Composer conversation={oneToOne} />);
    type("@");
    expect(options()).toEqual(["RexFinds sources"]);
  });

  test("a chat with no crew has no palette", () => {
    render(<Composer conversation={{ ...oneToOne, crew: null }} />);
    type("@");
    expect(options()).toEqual([]);
  });

  test("the palette's rules: a name with spaces, a word with @ in it, the 1:1 ranking", () => {
    expect(mentionAt("ask @Writer B", 13, ["Writer Bot"])).toEqual({ start: 4, query: "Writer B" });
    expect(mentionAt("mail me@ex", 10, ["Rex"])).toBeNull();
    const crew = { ...oneToOne.crew!, mentions: [{ id: "1", name: "Bex" }, { id: "2", name: "Exa" }] };
    expect(mentionItems(crew, "ex").map((item) => item.label)).toEqual(["Exa", "Bex"]);
    expect(insertMention("hey @ex!", 4, 7, mentionItems(crew, "ex")[0])).toEqual({ text: "hey @Exa !", caret: 9 });
  });
});

describe("W8: to one member: a reply, a whisper, Hear X out", () => {
  async function pick(item: string) {
    fireEvent.keyDown(screen.getByRole("button", { name: "To…" }), { key: "Enter" });
    fireEvent.click(await screen.findByText(item));
  }

  test("a whisper: the composer says who alone will see it; x takes it back", async () => {
    render(<Composer conversation={crewChat} />);
    await pick("Whisper to Vera");
    expect(screen.getByText("Whisper to Vera")).toBeTruthy();
    expect(useAppStore.getState().drafts[crewChat.id]?.crewTo).toEqual({ memberId: VERA, whisper: true });
    fireEvent.click(screen.getByRole("button", { name: "To everyone" }));
    expect(screen.queryByText("Whisper to Vera")).toBeNull();
    expect(useAppStore.getState().drafts[crewChat.id]?.crewTo).toBeUndefined();
  });

  test("a reply to one member, as the phone's reply bar", async () => {
    render(<Composer conversation={crewChat} />);
    await pick("Reply to Rex");
    expect(screen.getByText("Replying to Rex")).toBeTruthy();
    expect(useAppStore.getState().drafts[crewChat.id]?.crewTo).toEqual({ memberId: REX, whisper: false });
  });

  test("Hear Vera out is sent at once, tagged for her", async () => {
    const { requests, bodies } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    render(<Composer conversation={crewChat} />);
    await pick("Hear Vera out");
    await waitFor(() => expect(requests).toHaveLength(1));
    expect(new URL(requests[0].url).pathname).toBe(`/api/conversations/${crewChat.id}/messages`);
    expect(JSON.parse(bodies[0])).toEqual({ parts: [{ type: "text", text: "Hear Vera out" }], replyTo: VERA, hearOut: true });
  });

  test("B8d merge: a reply to a member who left the chat since is dropped, not sent", async () => {
    useAppStore.getState().setDraftCrewTo(crewChat.id, { memberId: REX, whisper: false });
    const crew = { ...crewChat.crew!, members: crewChat.crew!.members.filter((member) => member.id !== REX) };
    render(<Composer conversation={{ ...crewChat, crew }} />);
    await waitFor(() => expect(useAppStore.getState().drafts[crewChat.id]?.crewTo).toBeUndefined());
    expect(screen.queryByText("Replying to Rex")).toBeNull();
  });

  test("merge I1: another chat's crew, still shown right after a switch, leaves this draft's target alone", async () => {
    // Chat B's draft whispers to a member chat A does not have; the page still holds chat A.
    const onlyInB = "a0000000-0000-4000-8000-0000000000bb";
    useAppStore.getState().setDraftCrewTo("chat-b", { memberId: onlyInB, whisper: true });
    render(<Composer conversation={crewChat} draftKey="chat-b" />);
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(useAppStore.getState().drafts["chat-b"]?.crewTo).toEqual({ memberId: onlyInB, whisper: true });
  });

  test("a 1:1 chat has nobody to reply to or whisper to", () => {
    render(<Composer conversation={oneToOne} />);
    expect(screen.queryByRole("button", { name: "To…" })).toBeNull();
  });

  function useOpenCrewChat() {
    const [homeDraftId, setHomeDraftId] = React.useState("home");
    return useDraftInputController({
      activeId: crewChat.id,
      isHomeRoute: false,
      homeDraftId,
      setHomeDraftId,
      useConversationPromptInjection: false,
      navigate: vi.fn() as unknown as ReturnType<typeof useNavigate>,
      refreshList: () => {},
    });
  }

  test("the send names the member and asks for a whisper, then the composer forgets it", async () => {
    const { bodies, requests } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    const { result } = renderHook(() => useOpenCrewChat());
    act(() => {
      result.current.handleInputTextChange("keep it short");
      useAppStore.getState().setDraftCrewTo(crewChat.id, { memberId: VERA, whisper: true });
    });
    await act(async () => {
      await result.current.handleSubmit();
    });
    expect(new URL(requests[0].url).pathname).toBe(`/api/conversations/${crewChat.id}/messages`);
    expect(JSON.parse(bodies[0])).toEqual({ parts: [{ type: "text", text: "keep it short" }], replyTo: VERA, whisper: true });
    expect(useAppStore.getState().drafts[crewChat.id]?.crewTo).toBeUndefined();
  });

  test("a reply names the member, and is no whisper", async () => {
    const { bodies } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    const { result } = renderHook(() => useOpenCrewChat());
    act(() => {
      result.current.handleInputTextChange("good point");
      useAppStore.getState().setDraftCrewTo(crewChat.id, { memberId: REX, whisper: false });
    });
    await act(async () => {
      await result.current.handleSubmit();
    });
    expect(JSON.parse(bodies[0])).toEqual({ parts: [{ type: "text", text: "good point" }], replyTo: REX });
  });

  test("a whisper typed while a round runs waits as a message, never a steer", async () => {
    const { requests, bodies } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    const { result } = renderHook(() => useOpenCrewChat());
    act(() => {
      result.current.handleInputTextChange("only you");
      useAppStore.getState().setDraftCrewTo(crewChat.id, { memberId: VERA, whisper: true });
    });
    await act(async () => {
      await result.current.handleSteer();
    });
    expect(new URL(requests[0].url).pathname).toBe(`/api/conversations/${crewChat.id}/messages`);
    expect(JSON.parse(bodies[0]).whisper).toBe(true);
  });

  test("a plain message names nobody", async () => {
    const { bodies } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    const { result } = renderHook(() => useOpenCrewChat());
    act(() => result.current.handleInputTextChange("hello all"));
    await act(async () => {
      await result.current.handleSubmit();
    });
    expect(JSON.parse(bodies[0])).toEqual({ parts: [{ type: "text", text: "hello all" }] });
  });
});

describe("W8: crew chats are listed across assistants", () => {
  const listed = (n: number) =>
    Array.from({ length: n }, (_, i) => ({
      id: `crew-${i}`, assistantId: `lead-${i}`, title: `Crew ${i}`, isPinned: false, folderId: null,
      createAt: 1, updateAt: 2, isGenerating: i === 0, isCrew: true,
    }));

  test("the side panel reads them from the phone and again when they change", async () => {
    const { requests } = mockFetch(
      () => jsonResponse(200, listed(2)),
      () => jsonResponse(200, listed(3)),
    );
    const onSelect = vi.fn();
    render(
      <SidebarProvider>
        <CrewChatsSection activeId={null} onSelect={onSelect} />
      </SidebarProvider>,
    );
    const section = await screen.findByText("Crew");
    expect(new URL(requests[0].url).pathname).toBe("/api/conversations/crew");
    await screen.findByText("Crew 1");
    fireEvent.click(screen.getByText("Crew 1"));
    expect(onSelect).toHaveBeenCalledWith("crew-1");
    expect(section).toBeTruthy();

    act(() => eventListeners.get(EVENT_CREW_LIST_INVALIDATE)?.({ type: "crew_invalidate", timestamp: 3 }));
    await screen.findByText("Crew 2");
  });

  test("folded after five, like the phone's", async () => {
    mockFetch(() => jsonResponse(200, listed(7)));
    const { container } = render(
      <SidebarProvider>
        <CrewChatsSection activeId={null} onSelect={vi.fn()} />
      </SidebarProvider>,
    );
    const more = await screen.findByText("Show all crew chats (7)");
    const group = container.querySelector("[data-crew-chats]") as HTMLElement;
    expect(within(group).queryByText("Crew 6")).toBeNull();
    fireEvent.click(more);
    expect(within(group).getByText("Crew 6")).toBeTruthy();
  });

  test("no crew chats, no section", async () => {
    const { requests } = mockFetch(() => jsonResponse(200, []));
    const { container } = render(
      <SidebarProvider>
        <CrewChatsSection activeId={null} onSelect={vi.fn()} />
      </SidebarProvider>,
    );
    await waitFor(() => expect(requests).toHaveLength(1));
    expect(container.querySelector("[data-crew-chats]")).toBeNull();
  });
});
