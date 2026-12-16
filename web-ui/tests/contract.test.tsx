import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import { render } from "@testing-library/react";
import { beforeAll, describe, expect, test } from "vitest";
import type { z } from "zod";

import i18n from "~/i18n";
import { ChatMessage } from "~/components/message/chat-message";
import { CrewProvider } from "~/components/message/crew";
import { MessageParts } from "~/components/message/message-part";
import { CREW_MEMBERS_TAG_ID } from "~/lib/crew";
import {
  ConversationDtoSchema,
  ConversationErrorEventDtoSchema,
  ConversationListDtoSchema,
  ConversationListInvalidateEventDtoSchema,
  ConversationNodeUpdateEventDtoSchema,
  ConversationSnapshotEventDtoSchema,
  CrewListInvalidateEventDtoSchema,
  DeviceConfirmationRequiredSchema,
  ErrorCodeBodySchema,
  ErrorResponseSchema,
  FolderDtoSchema,
  FolderListEventDtoSchema,
  MessageSearchResultDtoSchema,
  pagedResultSchema,
  RetiredPartSchema,
  StatusBodySchema,
  UIMessageAnnotationSchema,
  UploadFilesResponseDtoSchema,
  UIMessagePartSchema,
  WebAuthTokenResponseSchema,
} from "~/types/schemas";
import type { ConversationDto, UIMessageAnnotationType, UIMessagePart } from "~/types";

// B8c WT2: the fixtures the Kotlin side writes from the real DTOs (WebContractFixturesTest), parsed
// with the app's schemas. Each parse must keep every field: a key the schema does not know is
// dropped by zod, and the round trip then differs from the fixture.

function fixture(name: string): unknown {
  // Vitest runs from web-ui/.
  return JSON.parse(readFileSync(resolve(process.cwd(), "test/fixtures/contract", name), "utf-8"));
}

function record(name: string): Record<string, unknown> {
  return fixture(name) as Record<string, unknown>;
}

/** Parses [value] and checks nothing was dropped or changed on the way. */
function roundTrip<T extends z.ZodType>(schema: T, value: unknown) {
  const parsed = schema.parse(value);
  expect(parsed).toEqual(value);
  return parsed;
}

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

describe("WT2: every body the server sends parses with the app's schemas, losing nothing", () => {
  test("a 1:1 chat with a lead: every part kind but the crew chat's, a crew task, a queue", () => {
    roundTrip(ConversationDtoSchema, fixture("conversation.json"));
  });

  test("a crew chat: speakers, replies, whispers, a folded near-copy, reactions, a split, a pass", () => {
    const chat = roundTrip(ConversationDtoSchema, fixture("crew-chat.json"));
    expect(chat.crew?.everyone).toBe(true);
    expect(chat.roomMode).toBe("mention");
  });

  test("the conversation stream's snapshot, node update and error", () => {
    const events = record("events.json");
    roundTrip(ConversationSnapshotEventDtoSchema, events.snapshot);
    roundTrip(ConversationNodeUpdateEventDtoSchema, events.node_update);
    roundTrip(ConversationErrorEventDtoSchema, events.error);
  });

  test("the paged list, the crew list, folders, search and the list events", () => {
    const lists = record("lists.json");
    roundTrip(pagedResultSchema(ConversationListDtoSchema), lists.paged);
    const crew = roundTrip(ConversationListDtoSchema.array(), lists.crew);
    expect(crew.every((chat) => chat.isCrew)).toBe(true);
    roundTrip(FolderDtoSchema.array(), lists.folders);
    roundTrip(FolderListEventDtoSchema, lists.folderEvent);
    roundTrip(MessageSearchResultDtoSchema.array(), lists.search);
    roundTrip(ConversationListInvalidateEventDtoSchema, lists.invalidate);
    roundTrip(CrewListInvalidateEventDtoSchema, lists.crewInvalidate);
  });

  test("the sign-in, the 202, the 428 phone confirmation, the 409s and an error", () => {
    const responses = record("responses.json");
    roundTrip(WebAuthTokenResponseSchema, responses.token);
    roundTrip(StatusBodySchema, responses.accepted);
    roundTrip(DeviceConfirmationRequiredSchema, responses.deviceConfirmation);
    for (const key of ["generationInProgress", "notPending", "approveInApp", "noChatGrant"]) {
      roundTrip(ErrorCodeBodySchema, responses[key]);
    }
    roundTrip(ErrorResponseSchema, responses.error);
    for (const key of ["ended", "deleted", "updated"]) roundTrip(StatusBodySchema, responses[key]);
    roundTrip(ErrorCodeBodySchema, responses.noCrewTask);
    roundTrip(UploadFilesResponseDtoSchema, responses.upload);
  });

  test("the crew members' tag is the phone's", () => {
    expect(record("constants.json").crewMembersTagId).toBe(CREW_MEMBERS_TAG_ID);
  });
});

describe("WT2: every part and annotation the server can send has a renderer", () => {
  const constants = record("constants.json") as { partTypes: string[]; annotationTypes: string[] };
  const messages = [fixture("conversation.json"), fixture("crew-chat.json")].flatMap((chat) =>
    (chat as { messages: { messages: { parts: { type: string }[]; annotations: { type: string }[] }[] }[] }).messages.flatMap(
      (node) => node.messages,
    ),
  );
  const parts = messages.flatMap((message) => message.parts);
  const retired = new Set(["search", "tool_call", "tool_result"]);
  const chats = [fixture("conversation.json"), fixture("crew-chat.json")].map((chat) => ConversationDtoSchema.parse(chat) as ConversationDto);

  // Where each annotation shows in a drawn message; null = the app reads it and never draws it.
  const MARKERS: Record<UIMessageAnnotationType, string | null> = {
    url_citation: '[data-annotation="url_citation"]',
    recalled_memory: '[data-chip="memories"]',
    plan: '[data-card="plan"]',
    reflection: '[data-card="reflection"]',
    steer: "[data-steer-note]",
    sender: "[data-sender]",
    room_turn: "[data-crew-reply], [data-crew-whisper], [data-crew-mind-change]",
    reactions: "[data-crew-reactions]",
    room_split: "[data-crew-split]",
    team_report: "[data-crew-proofs]",
    // "I trust this chat" marks: the phone reads them for the shell's outside-text rule only.
    outside_text_cleared: null,
  };

  test.each(constants.partTypes)("part %s", (type) => {
    const part = parts.find((item) => item.type === type);
    expect(part, `the fixtures carry a ${type} part`).toBeDefined();
    const { container } = render(<MessageParts parts={[part as UIMessagePart]} />);
    if (retired.has(type)) {
      // A retired part is drawn as what it is: unsupported content, by name.
      expect(RetiredPartSchema.safeParse(part).success).toBe(true);
      expect(container.textContent).toContain(`Unsupported content: ${type}`);
    } else {
      expect(UIMessagePartSchema.safeParse(part).success).toBe(true);
      expect(container.textContent).not.toContain("Unsupported content");
      expect(container.innerHTML.length).toBeGreaterThan(0);
    }
  });

  test.each(constants.annotationTypes)("annotation %s", (type) => {
    const carrying = chats.flatMap((chat) =>
      chat.messages.flatMap((node) => node.messages.map((message) => ({ chat, node, message }))),
    ).filter(({ message }) => (message.annotations ?? []).some((annotation) => annotation.type === type));
    expect(carrying.length, `the fixtures carry a ${type} annotation`).toBeGreaterThan(0);
    for (const { message } of carrying) {
      for (const annotation of message.annotations ?? []) expect(UIMessageAnnotationSchema.safeParse(annotation).success).toBe(true);
    }
    const marker = MARKERS[type as UIMessageAnnotationType];
    if (marker === null) return; // read by the app, never drawn (as on the phone)
    const drawn = carrying.some(({ chat, node, message }) => {
      const { container, unmount } = render(
        <CrewProvider crew={chat.crew} nodes={chat.messages}>
          <ChatMessage node={node} message={message} />
        </CrewProvider>,
      );
      const found = container.querySelector(marker) !== null;
      unmount();
      return found;
    });
    expect(drawn, `${type} is drawn (${marker})`).toBe(true);
  });

  test("and every annotation the server can send is listed here", () => {
    expect(Object.keys(MARKERS).sort()).toEqual([...constants.annotationTypes].sort());
  });
});
