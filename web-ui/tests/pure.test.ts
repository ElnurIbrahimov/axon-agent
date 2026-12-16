import { describe, expect, test } from "vitest";

import { groupMessageParts } from "~/components/message/message-part";
import { applyNodeUpdate } from "~/hooks/use-conversation-detail";
import { resolveFileUrl } from "~/lib/files";
import type { ConversationNodeUpdateEventDto, MessageNodeDto, UIMessagePart } from "~/types";

import { conversation, message, node } from "./helpers";

function update(
  nodeDto: MessageNodeDto,
  nodeIndex: number,
  overrides: Partial<ConversationNodeUpdateEventDto> = {},
): ConversationNodeUpdateEventDto {
  return {
    type: "node_update",
    seq: 2,
    conversationId: "c1",
    nodeId: nodeDto.id,
    nodeIndex,
    node: nodeDto,
    updateAt: 99,
    isGenerating: true,
    serverTime: 1,
    ...overrides,
  };
}

describe("applyNodeUpdate", () => {
  const base = conversation("c1", [
    node("n1", message("m1", "USER", "hi")),
    node("n2", message("m2", "ASSISTANT", "Hel")),
  ]);

  test("replaces a node by id and takes the event's time and generating flag", () => {
    const grown = node("n2", message("m2", "ASSISTANT", "Hello"));
    const next = applyNodeUpdate(base, update(grown, 5));
    expect(next.messages.map((n) => n.id)).toEqual(["n1", "n2"]);
    expect(next.messages[1]).toBe(grown);
    expect(next.updateAt).toBe(99);
    expect(next.isGenerating).toBe(true);
    expect(base.messages[1].messages[0].parts).toEqual([{ type: "text", text: "Hel" }]);
  });

  test("appends the next node by index", () => {
    const added = node("n3", message("m3", "USER", "more"));
    expect(applyNodeUpdate(base, update(added, 2)).messages.map((n) => n.id)).toEqual([
      "n1",
      "n2",
      "n3",
    ]);
  });

  test("ignores another conversation's event and one that would leave a gap", () => {
    const added = node("n9", message("m9", "USER", "x"));
    expect(applyNodeUpdate(base, update(added, 2, { conversationId: "other" }))).toBe(base);
    expect(applyNodeUpdate(base, update(added, 4))).toBe(base);
    expect(applyNodeUpdate(base, update(added, -1))).toBe(base);
  });
});

describe("groupMessageParts", () => {
  const reasoning: UIMessagePart = { type: "reasoning", reasoning: "think" };
  const tool: UIMessagePart = {
    type: "tool",
    toolCallId: "t1",
    toolName: "search_web",
    input: "{}",
    output: [],
    approvalState: { type: "auto" },
  };
  const serverTool: UIMessagePart = {
    type: "server_tool",
    toolCallId: "s1",
    toolName: "web_search",
    status: "completed",
  };
  const text = (value: string): UIMessagePart => ({ type: "text", text: value });

  test("folds consecutive reasoning and tool steps into one thinking block", () => {
    const blocks = groupMessageParts([reasoning, tool, serverTool, text("answer")]);
    expect(blocks).toHaveLength(2);
    expect(blocks[0]).toEqual({
      type: "thinking",
      steps: [
        { type: "reasoning", reasoning },
        { type: "tool", tool },
        { type: "server_tool", serverTool },
      ],
    });
    expect(blocks[1]).toEqual({ type: "content", part: text("answer"), index: 3 });
  });

  test("content splits thinking blocks and keeps its index", () => {
    const blocks = groupMessageParts([text("a"), reasoning, text("b"), tool]);
    expect(blocks.map((block) => block.type)).toEqual([
      "content",
      "thinking",
      "content",
      "thinking",
    ]);
    expect(blocks[2]).toEqual({ type: "content", part: text("b"), index: 2 });
  });

  test("no parts, no blocks", () => {
    expect(groupMessageParts([])).toEqual([]);
  });
});

describe("resolveFileUrl", () => {
  test("data and http(s) URLs pass through", () => {
    expect(resolveFileUrl("data:image/png;base64,AAAA")).toBe("data:image/png;base64,AAAA");
    expect(resolveFileUrl("https://example.com/a.png")).toBe("https://example.com/a.png");
    expect(resolveFileUrl("http://example.com/a.png")).toBe("http://example.com/a.png");
  });

  test("an app file URL maps to the files route", () => {
    expect(resolveFileUrl("file:///data/user/0/me.rerere.rikkahub/files/upload/abc.png")).toBe(
      "/api/files/path/upload/abc.png",
    );
  });

  test("a file URL outside the files folder is left as it is", () => {
    expect(resolveFileUrl("file:///sdcard/Download/a.png")).toBe("file:///sdcard/Download/a.png");
  });

  test("a relative path maps to the files route, with or without a leading slash", () => {
    expect(resolveFileUrl("upload/abc.png")).toBe("/api/files/path/upload/abc.png");
    expect(resolveFileUrl("/upload/abc.png")).toBe("/api/files/path/upload/abc.png");
  });
});
