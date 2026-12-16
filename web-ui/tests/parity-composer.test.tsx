import * as React from "react";

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { act, fireEvent, render, renderHook, screen, waitFor } from "@testing-library/react";
import type { useNavigate } from "react-router";
import { afterEach, beforeAll, beforeEach, describe, expect, test, vi } from "vitest";

vi.mock("sonner", () => ({
  toast: { error: vi.fn(), success: vi.fn(), loading: vi.fn(() => "t"), dismiss: vi.fn(), info: vi.fn(), warning: vi.fn() },
}));

import i18n from "~/i18n";
import { ConversationSearchButton } from "~/components/conversation-search-button";
import { ChatInput, type ChatInputProps } from "~/components/input/chat-input";
import { ModelList } from "~/components/input/model-list";
import { useConversationActions } from "~/hooks/use-conversation-actions";
import { useConversationList } from "~/hooks/use-conversation-list";
import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { useDraftInputController } from "~/hooks/use-draft-input-controller";
import { useFolders } from "~/hooks/use-folders";
import { useAppStore } from "~/stores";
import type { MessageQueueDto, Settings } from "~/types";

import {
  conversation,
  jsonResponse,
  liveStreams,
  mockFetch,
  sseEvent,
  storeToken,
} from "./helpers";

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

const SETTINGS = {
  assistantId: "phone-assistant",
  chatModelId: "model-a",
  assistants: [
    { id: "phone-assistant", name: "Phone's", tags: [], chatModelId: "model-a" },
    { id: "web-assistant", name: "Browser's", tags: [], chatModelId: "model-a" },
  ],
  providers: [
    {
      id: "p1",
      enabled: true,
      name: "Provider",
      models: [
        { id: "model-a", modelId: "alpha", displayName: "Alpha", type: "CHAT" },
        { id: "model-b", modelId: "beta", displayName: "Beta", type: "CHAT" },
      ],
    },
  ],
  favoriteModels: [],
  displaySetting: { sendOnEnter: true },
  searchServices: [],
  mcpServers: [],
  assistantTags: [],
} as unknown as Settings;

function withQuery(children: React.ReactNode) {
  return <QueryClientProvider client={new QueryClient()}>{children}</QueryClientProvider>;
}

beforeEach(() => {
  storeToken();
  useAppStore.setState({ settings: SETTINGS, webAssistantId: null, drafts: {} });
});

afterEach(() => {
  vi.useRealTimers();
});

function renderComposer(props: Partial<ChatInputProps>) {
  const handlers = {
    onSend: vi.fn(() => Promise.resolve()),
    onStop: vi.fn(() => Promise.resolve()),
    onSteer: vi.fn(() => Promise.resolve()),
    onValueChange: vi.fn(),
    onAddParts: vi.fn(),
    onRemovePart: vi.fn(),
  };
  render(
    withQuery(
      <ChatInput value="" attachments={[]} draftKey="c1" ready {...handlers} {...props} />,
    ),
  );
  return handlers;
}

describe("W9: typing while a reply runs", () => {
  test("the note goes into the running task, and Stop stays Stop", async () => {
    const handlers = renderComposer({ value: "use the blue one", isGenerating: true });

    fireEvent.click(screen.getByRole("button", { name: "Send into the running task" }));
    await waitFor(() => expect(handlers.onSteer).toHaveBeenCalledTimes(1));
    expect(handlers.onStop).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Stop the reply" })).toBeTruthy();
  });

  test("or waits for the reply: the queue arrow and Enter both queue it, never stop", async () => {
    const handlers = renderComposer({ value: "and then this", isGenerating: true });

    fireEvent.click(screen.getByRole("button", { name: "Send after this reply" }));
    await waitFor(() => expect(handlers.onSend).toHaveBeenCalledTimes(1));
    fireEvent.keyDown(screen.getByRole("textbox"), { key: "Enter" });
    await waitFor(() => expect(handlers.onSend).toHaveBeenCalledTimes(2));
    expect(handlers.onStop).not.toHaveBeenCalled();
    expect(handlers.onSteer).not.toHaveBeenCalled();
  });

  test("an attachment cannot steer: it waits for the reply", () => {
    renderComposer({
      value: "see this",
      attachments: [{ type: "image", url: "file:///a.png" }],
      isGenerating: true,
    });
    expect(screen.queryByRole("button", { name: "Send into the running task" })).toBeNull();
    expect(screen.getByRole("button", { name: "Send after this reply" })).toBeTruthy();
  });

  test("an open edit is sent at once", async () => {
    const handlers = renderComposer({ value: "fixed", isGenerating: true, isEditing: true });
    fireEvent.click(screen.getByRole("button", { name: "Send the edit" }));
    await waitFor(() => expect(handlers.onSend).toHaveBeenCalledTimes(1));
    expect(screen.queryByRole("button", { name: "Send into the running task" })).toBeNull();
  });

  test("with no reply running there is only Send", () => {
    renderComposer({ value: "hello" });
    expect(screen.queryByRole("button", { name: "Send into the running task" })).toBeNull();
    expect(screen.queryByRole("button", { name: "Send after this reply" })).toBeNull();
  });
});

describe("W9: what the composer sends while a reply runs", () => {
  function useOpenChatComposer() {
    return useDraftInputController({
      activeId: "c1",
      isHomeRoute: false,
      homeDraftId: "home-x",
      setHomeDraftId: () => {},
      useConversationPromptInjection: false,
      navigate: vi.fn() as unknown as ReturnType<typeof useNavigate>,
      refreshList: () => {},
    });
  }

  test("a text note is steered into the running task and leaves the composer", async () => {
    const { requests, bodies } = mockFetch(() => jsonResponse(202, { status: "steered" }));
    const { result } = renderHook(() => useOpenChatComposer());
    act(() => result.current.handleInputTextChange("use the blue one"));
    await act(async () => {
      await result.current.handleSteer();
    });

    expect(new URL(requests[0].url).pathname).toBe("/api/conversations/c1/steer");
    expect(JSON.parse(bodies[0])).toEqual({ text: "use the blue one" });
    expect(result.current.inputText).toBe("");
  });

  test("a note with an attachment waits for the reply instead", async () => {
    const { requests } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    const { result } = renderHook(() => useOpenChatComposer());
    act(() => {
      result.current.handleInputTextChange("see this");
      result.current.handleAddInputParts([{ type: "image", url: "file:///a.png" }]);
    });
    await act(async () => {
      await result.current.handleSteer();
    });

    expect(new URL(requests[0].url).pathname).toBe("/api/conversations/c1/messages");
  });
});

describe("W11/W12/W9: the chat's own actions ask the phone", () => {
  test("Allow in this chat sends scope chat with the tool it covers", async () => {
    const { requests, bodies } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    const { result } = renderHook(() => useConversationActions("c1"));
    await act(async () => {
      await result.current.handleToolApproval("call-1", true, "", undefined, "chat", "web_fetch");
      await result.current.handleToolApproval("call-2", true, "");
    });

    expect(new URL(requests[0].url).pathname).toBe("/api/conversations/c1/tool-approval");
    expect(JSON.parse(bodies[0])).toEqual({
      toolCallId: "call-1",
      approved: true,
      reason: "",
      scope: "chat",
      toolName: "web_fetch",
    });
    expect(JSON.parse(bodies[1])).toEqual({ toolCallId: "call-2", approved: true, reason: "" });
  });

  test("a star, a queued message taken back, and Resume each reach their route", async () => {
    const { requests, bodies } = mockFetch(() => jsonResponse(200, { status: "ok" }));
    const { result } = renderHook(() => useConversationActions("c1"));
    await act(async () => {
      await result.current.handleToggleFavorite("n7", true);
      await result.current.handleRemoveQueued("q1");
      await result.current.handleResumeQueue();
    });

    expect(requests.map((request) => `${request.method} ${new URL(request.url).pathname}`)).toEqual([
      "POST /api/conversations/c1/nodes/n7/favorite",
      "DELETE /api/conversations/c1/queue/q1",
      "POST /api/conversations/c1/queue/resume",
    ]);
    expect(JSON.parse(bodies[0])).toEqual({ favorite: true });
  });
});

describe("W9: the queue, as the phone shows it", () => {
  const queue: MessageQueueDto = {
    messages: [
      { id: "q1", parts: [{ type: "text", text: "after the reply" }] },
      { id: "q2", parts: [{ type: "image", url: "file:///a.png" }] },
    ],
    paused: false,
    waitsForResume: false,
  };

  test("lists what waits and takes one back", async () => {
    const onRemoveQueued = vi.fn(() => Promise.resolve());
    renderComposer({ queue, onRemoveQueued, onResumeQueue: vi.fn() });

    expect(screen.getByText("Queued · 2")).toBeTruthy();
    expect(screen.getByText("1. after the reply")).toBeTruthy();
    expect(screen.getByText("2. [Image]")).toBeTruthy();
    expect(screen.queryByText("Resume sending")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Remove queued message 2" }));
    await waitFor(() => expect(onRemoveQueued).toHaveBeenCalledWith("q2"));
  });

  test("a paused queue says so and resumes", async () => {
    const onResumeQueue = vi.fn(() => Promise.resolve());
    renderComposer({
      queue: { ...queue, paused: true, waitsForResume: true, messages: [queue.messages[0]] },
      onRemoveQueued: vi.fn(),
      onResumeQueue,
    });
    expect(screen.getByText("Queue paused · 1")).toBeTruthy();
    fireEvent.click(screen.getByRole("button", { name: "Resume sending" }));
    await waitFor(() => expect(onResumeQueue).toHaveBeenCalledTimes(1));
  });

  test("messages kept from before the app closed wait for Resume", () => {
    renderComposer({
      queue: { messages: [{ ...queue.messages[0], restored: true }], paused: false, waitsForResume: true },
      onRemoveQueued: vi.fn(),
      onResumeQueue: vi.fn(),
    });
    expect(screen.getByText("1 message you queued before Axon closed is waiting — Resume sends it")).toBeTruthy();
    expect(screen.getByRole("button", { name: "Resume sending" })).toBeTruthy();
  });
});

describe("W10: the model is this chat's own", () => {
  async function pick(name: string) {
    fireEvent.click(screen.getByRole("button", { name: /Alpha/ }));
    fireEvent.click(await screen.findByText(name));
  }

  test("a pick in an open chat sets that chat's model, not the assistant's", async () => {
    const { requests, bodies } = mockFetch(() => jsonResponse(200, { status: "updated" }));
    render(withQuery(<ModelList conversation={conversation("c1", [])} draftKey="c1" />));

    await pick("Beta");

    await waitFor(() => expect(requests).toHaveLength(1));
    expect(new URL(requests[0].url).pathname).toBe("/api/conversations/c1/model");
    expect(JSON.parse(bodies[0])).toEqual({ modelId: "model-b" });
  });

  test("the chat's own model is the one shown", () => {
    render(withQuery(<ModelList conversation={{ ...conversation("c1", []), chatModelId: "model-b" }} />));
    expect(screen.getByRole("button", { name: /Beta/ })).toBeTruthy();
  });

  test("a new chat keeps the pick and sends it, under the browser's assistant, with its first message", async () => {
    const { requests, bodies } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    render(withQuery(<ModelList draftKey="home-1" />));
    await pick("Beta");
    expect(requests).toHaveLength(0);
    expect(useAppStore.getState().drafts["home-1"]?.chatModelId).toBe("model-b");

    const navigate = vi.fn() as unknown as ReturnType<typeof useNavigate>;
    const { result } = renderHook(() =>
      useDraftInputController({
        activeId: null,
        isHomeRoute: true,
        homeDraftId: "home-1",
        setHomeDraftId: () => {},
        useConversationPromptInjection: false,
        navigate,
        refreshList: () => {},
        assistantId: "web-assistant",
      }),
    );
    act(() => result.current.handleInputTextChange("hello"));
    await act(async () => {
      await result.current.handleSubmit();
    });

    const body = JSON.parse(bodies[0]);
    expect(body.chatModelId).toBe("model-b");
    expect(body.assistantId).toBe("web-assistant");
  });
});

describe("W10: a picked model that is gone", () => {
  test("shows as gone, with the default standing in", () => {
    useAppStore.setState({ drafts: { "home-1": { text: "", parts: [], chatModelId: "deleted-model" } } });
    render(withQuery(<ModelList draftKey="home-1" />));
    expect(screen.getByText("picked model gone")).toBeTruthy();
    expect(screen.getByRole("button", { name: /Alpha/ })).toBeTruthy();
  });

  test("a model whose provider is turned off counts as gone", () => {
    useAppStore.setState({
      settings: {
        ...SETTINGS,
        providers: [
          ...SETTINGS.providers,
          { id: "p2", enabled: false, name: "Off", models: [{ id: "model-off", modelId: "off", displayName: "Off model", type: "CHAT" }] },
        ],
      } as Settings,
    });
    render(withQuery(<ModelList conversation={{ ...conversation("c1", []), chatModelId: "model-off" }} />));
    expect(screen.getByText("picked model gone")).toBeTruthy();
  });

  test("the first message goes without it instead of being refused", async () => {
    const { bodies } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    useAppStore.setState({ drafts: { "home-1": { text: "", parts: [], chatModelId: "deleted-model" } } });
    const { result } = renderHook(() =>
      useDraftInputController({
        activeId: null,
        isHomeRoute: true,
        homeDraftId: "home-1",
        setHomeDraftId: () => {},
        useConversationPromptInjection: false,
        navigate: vi.fn() as unknown as ReturnType<typeof useNavigate>,
        refreshList: () => {},
      }),
    );
    act(() => result.current.handleInputTextChange("hello"));
    await act(async () => {
      await result.current.handleSubmit();
    });
    expect(JSON.parse(bodies[0])).not.toHaveProperty("chatModelId");
  });
});

describe("W10: the assistant is this browser's own", () => {
  test("picking one changes nothing on the phone and is kept in this browser", () => {
    const { fetchMock } = mockFetch(() => jsonResponse(200, {}));
    const { result } = renderHook(() => useCurrentAssistant());
    expect(result.current.currentAssistantId).toBe("phone-assistant");

    act(() => result.current.selectAssistant("web-assistant"));

    expect(result.current.currentAssistantId).toBe("web-assistant");
    expect(window.localStorage.getItem("rikkahub:web-assistant")).toBe("web-assistant");
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("a pick that no longer names an assistant falls back to the phone's", () => {
    useAppStore.setState({ webAssistantId: "deleted-one" });
    const { result } = renderHook(() => useCurrentAssistant());
    expect(result.current.currentAssistantId).toBe("phone-assistant");
  });

  test("the chat list and the folders ask for the browser's assistant", async () => {
    const { requests, bodies } = mockFetch((request) =>
      new URL(request.url).pathname === "/api/folders"
        ? jsonResponse(request.method === "POST" ? 201 : 200, request.method === "POST" ? { id: "f1" } : [])
        : jsonResponse(200, { items: [], hasMore: false }),
    );
    renderHook(() => useConversationList({ currentAssistantId: "web-assistant" }));
    const folders = renderHook(() => useFolders("web-assistant"));
    await waitFor(() => expect(requests.length).toBeGreaterThanOrEqual(2));
    await act(async () => {
      await folders.result.current.createFolder("Work");
    });

    const paged = requests.find((request) => request.url.includes("/api/conversations/paged"))!;
    expect(new URL(paged.url).searchParams.get("assistantId")).toBe("web-assistant");
    const listed = requests.find((request) => request.method === "GET" && request.url.includes("/api/folders"))!;
    expect(new URL(listed.url).searchParams.get("assistantId")).toBe("web-assistant");
    const created = requests.findIndex((request) => request.method === "POST");
    expect(JSON.parse(bodies[created])).toEqual({ name: "Work", assistantId: "web-assistant" });
  });

  test("message search looks in the browser's assistant", async () => {
    useAppStore.setState({ webAssistantId: "web-assistant" });
    const { requests } = mockFetch(() => jsonResponse(200, []));
    render(<ConversationSearchButton onSelect={vi.fn()} />);
    fireEvent.click(screen.getByRole("button", { name: "Search conversations" }));
    fireEvent.change(await screen.findByPlaceholderText("Search message content..."), {
      target: { value: "blue" },
    });

    await waitFor(() => expect(requests).toHaveLength(1), { timeout: 2_000 });
    const url = new URL(requests[0].url);
    expect(url.pathname).toBe("/api/conversations/search");
    expect(url.searchParams.get("assistantId")).toBe("web-assistant");
  });

  test("the events stream follows the browser's pick and reconnects when it changes", async () => {
    vi.useFakeTimers();
    vi.resetModules();
    const { streams, handler } = liveStreams();
    const { requests } = mockFetch(handler);
    const events = await import("~/services/events");
    const unsubscribe = events.subscribeToEvent(events.EVENT_SETTINGS, () => {});
    await vi.advanceTimersByTimeAsync(0);
    expect(new URL(requests[0].url).searchParams.get("assistantId")).toBeNull();
    streams[0].push(sseEvent("settings", {}));
    await vi.advanceTimersByTimeAsync(0);

    events.setEventsAssistant("web-assistant");
    await vi.advanceTimersByTimeAsync(0);

    expect(requests).toHaveLength(2);
    expect(new URL(requests[1].url).searchParams.get("assistantId")).toBe("web-assistant");
    unsubscribe();
  });
});
