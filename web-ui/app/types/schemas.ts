import { z } from "zod";

/*
 * B8c WT2: the server's DTOs as zod schemas. The types the app uses (core.ts, parts.ts,
 * annotations.ts, dto.ts) are derived from these, and the contract tests parse every fixture the
 * Kotlin side writes (test/fixtures/contract/) with them. The app imports these types only, so zod
 * stays out of the bundle unless a module parses at runtime.
 *
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt, WebCrewDto.kt
 */

// ---- core

/** Message role, as the server sends it (MessageDto.role is the enum's name). */
export const MessageRoleSchema = z.enum(["SYSTEM", "USER", "ASSISTANT", "TOOL"]);

/** @see ai/src/main/java/me/rerere/ai/core/Usage.kt */
export const TokenUsageSchema = z.object({
  promptTokens: z.number(),
  completionTokens: z.number(),
  cachedTokens: z.number(),
  totalTokens: z.number(),
  /** Prompt-cache write tokens (billed above the plain input rate). */
  cacheWriteTokens: z.number().optional(),
  /** The provider's own cost in USD (OpenRouter `usage.cost`); null when it reports none. */
  cost: z.number().nullish(),
  /** The prompt of the last request of a multi-step turn: the context the chat now fills. 0 = not recorded. */
  lastRequestPromptTokens: z.number().optional(),
  /** Thinking tokens inside completionTokens, when the provider says. */
  reasoningTokens: z.number().optional(),
  cacheWrite1hTokens: z.number().optional(),
});

/** One model request of the turn that wrote a reply. */
export const StepUsageSchema = z.object({
  prompt: z.number(),
  cached: z.number(),
  completion: z.number(),
  /** Why the step re-read its prompt at full price, if it did. */
  miss: z.string().nullish(),
});

// ---- parts

/** @see ai/src/main/java/me/rerere/ai/ui/UIMessagePart.kt - ToolApprovalState */
export const ToolApprovalStateSchema = z.discriminatedUnion("type", [
  z.object({ type: z.literal("auto") }),
  z.object({ type: z.literal("pending") }),
  z.object({ type: z.literal("approved") }),
  z.object({ type: z.literal("denied"), reason: z.string(), source: z.string().optional() }),
  z.object({ type: z.literal("answered"), answer: z.string() }),
]);

const metadata = z.record(z.string(), z.unknown()).nullish();

export const TextPartSchema = z.object({ type: z.literal("text"), text: z.string(), metadata });
export const ImagePartSchema = z.object({ type: z.literal("image"), url: z.string(), metadata });
export const VideoPartSchema = z.object({ type: z.literal("video"), url: z.string(), metadata });
export const AudioPartSchema = z.object({ type: z.literal("audio"), url: z.string(), metadata });
export const DocumentPartSchema = z.object({
  type: z.literal("document"),
  url: z.string(),
  fileName: z.string(),
  mime: z.string(),
  metadata,
});
export const ReasoningPartSchema = z.object({
  type: z.literal("reasoning"),
  reasoning: z.string(),
  createdAt: z.string().optional(),
  finishedAt: z.string().nullish(),
  reasoningType: z.string().optional(),
  metadata,
});

export const ServerToolStatusSchema = z.enum(["in_progress", "completed", "failed"]);

/**
 * A tool the provider ran on its own side (its web search, code run, file search). It never asks
 * for approval; input and output are the provider's own JSON.
 */
export const ServerToolPartSchema = z.object({
  type: z.literal("server_tool"),
  toolCallId: z.string(),
  toolName: z.string(),
  input: z.unknown().optional(),
  output: z.unknown().optional(),
  status: ServerToolStatusSchema,
  metadata,
});

/**
 * The finished result of a background helper (a crew helper). `status` is the run's final state
 * name, such as SUCCEEDED, FAILED, TIMED_OUT or CANCELLED.
 */
export const SubAgentResultPartSchema = z.object({
  type: z.literal("subagent_result"),
  runId: z.string(),
  label: z.string(),
  status: z.string(),
  result: z.string().nullish(),
  error: z.string().nullish(),
  requester: z.string().nullish(),
  metadata,
});

/** What a tool's output holds: any part but another tool. */
export const ToolOutputPartSchema = z.discriminatedUnion("type", [
  TextPartSchema,
  ImagePartSchema,
  VideoPartSchema,
  AudioPartSchema,
  DocumentPartSchema,
  ReasoningPartSchema,
  ServerToolPartSchema,
  SubAgentResultPartSchema,
]);

export const ToolPartSchema = z.object({
  type: z.literal("tool"),
  toolCallId: z.string(),
  toolName: z.string(),
  input: z.string(),
  output: z.array(ToolOutputPartSchema),
  approvalState: ToolApprovalStateSchema,
  /** Set when the app started running it (a kill mid-run is never re-run). */
  executionStartedAt: z.number().nullish(),
  metadata,
});

/** Every part the app draws. */
export const UIMessagePartSchema = z.discriminatedUnion("type", [
  TextPartSchema,
  ImagePartSchema,
  VideoPartSchema,
  AudioPartSchema,
  DocumentPartSchema,
  ReasoningPartSchema,
  ToolPartSchema,
  ServerToolPartSchema,
  SubAgentResultPartSchema,
]);

/**
 * Part kinds an old transcript can still carry (search, tool_call, tool_result). The server sends
 * them as stored; the app draws them as unsupported content, so the app's type leaves them out.
 */
export const RetiredPartSchema = z.discriminatedUnion("type", [
  z.object({ type: z.literal("search") }),
  z.object({
    type: z.literal("tool_call"),
    toolCallId: z.string(),
    toolName: z.string(),
    arguments: z.string(),
    approvalState: ToolApprovalStateSchema,
    metadata,
  }),
  z.object({
    type: z.literal("tool_result"),
    toolCallId: z.string(),
    toolName: z.string(),
    content: z.unknown(),
    arguments: z.unknown(),
    metadata,
  }),
]);

/** A part as it comes over the wire: a live part, or a retired one (typed as a part). */
export const WirePartSchema = z.union([
  UIMessagePartSchema,
  RetiredPartSchema.transform((part) => part as unknown as z.infer<typeof UIMessagePartSchema>),
]);

// ---- annotations

export const UrlCitationAnnotationSchema = z.object({ type: z.literal("url_citation"), title: z.string(), url: z.string() });

/** The memories injected into this turn's prompt ("N memories used"). */
export const RecalledMemoryAnnotationSchema = z.object({
  type: z.literal("recalled_memory"),
  ids: z.array(z.number()),
  count: z.number(),
  /** Per-id recall signals as "id:ARM:bucket:detail" codes. */
  signals: z.array(z.string()).optional(),
});

/** The plan drafted before a task-shaped turn; `statuses` per step: pending, running, done, failed. */
export const PlanAnnotationSchema = z.object({
  type: z.literal("plan"),
  steps: z.array(z.string()),
  statuses: z.array(z.string()).optional(),
});

/** The reflection on a turn that force-ended: a retry's new approach, or why it stopped. */
export const ReflectionAnnotationSchema = z.object({ type: z.literal("reflection"), gaveUp: z.boolean(), note: z.string() });

/** Crew: why this member spoke (a reply, a whisper, a folded near-copy, a changed mind...). */
export const RoomTurnAnnotationSchema = z.object({
  type: z.literal("room_turn"),
  reason: z.string(),
  addressedBy: z.string().nullish(),
  target: z.string().nullish(),
  stance: z.string().nullish(),
  gist: z.string().nullish(),
  blind: z.boolean().nullish(),
  changedFrom: z.string().nullish(),
  changeLabel: z.string().nullish(),
  changeQuote: z.string().nullish(),
  changeBy: z.string().nullish(),
  changedLater: z.boolean().nullish(),
  aside: z.string().nullish(),
  asideWith: z.array(z.string()).nullish(),
  asideUpTo: z.string().nullish(),
});

export const ReactionSchema = z.object({
  emoji: z.string(),
  from: z.string(),
  /** "dup" / "agree": an agreement ("Rex agrees"); "react": an emoji; "pass": a member that passed. */
  kind: z.string().optional(),
  /** A "dup": the folded near-copy it stands for. */
  messageId: z.string().nullish(),
});

/** Crew: reactions on this message. */
export const ReactionsAnnotationSchema = z.object({ type: z.literal("reactions"), items: z.array(ReactionSchema) });

export const TeamProofItemSchema = z.object({
  ref: z.string(),
  title: z.string().optional(),
  by: z.string().nullish(),
  verdict: z.string(),
  tools: z.array(z.string()).optional(),
});

/** Crew: a crew task's final answer and how each item it cites is backed. */
export const TeamReportAnnotationSchema = z.object({
  type: z.literal("team_report"),
  taskId: z.string(),
  goal: z.string().optional(),
  proofs: z.array(TeamProofItemSchema).optional(),
});

export const SplitPositionItemSchema = z.object({ member: z.string(), gist: z.string(), messageId: z.string() });

/** Crew: members that answered with different options. */
export const RoomSplitAnnotationSchema = z.object({
  type: z.literal("room_split"),
  positions: z.array(SplitPositionItemSchema),
  decided: z.string().nullish(),
});

/** Who wrote a user message that is not his (someone in a bridged Telegram chat). */
export const SenderAnnotationSchema = z.object({ type: z.literal("sender"), name: z.string() });

/** A note he sent while this reply was being written; the model read it before part `partIndex`. */
export const SteerAnnotationSchema = z.object({
  type: z.literal("steer"),
  text: z.string(),
  partIndex: z.number(),
  atMs: z.number().optional(),
});

/** His "I trust this chat", tapped at `atMs`. */
export const OutsideTextClearedAnnotationSchema = z.object({ type: z.literal("outside_text_cleared"), atMs: z.number() });

export const UIMessageAnnotationSchema = z.discriminatedUnion("type", [
  UrlCitationAnnotationSchema,
  RecalledMemoryAnnotationSchema,
  PlanAnnotationSchema,
  ReflectionAnnotationSchema,
  RoomTurnAnnotationSchema,
  ReactionsAnnotationSchema,
  TeamReportAnnotationSchema,
  RoomSplitAnnotationSchema,
  SenderAnnotationSchema,
  SteerAnnotationSchema,
  OutsideTextClearedAnnotationSchema,
]);

// ---- messages and conversations

/** A price in USD; `estimated` when worked out from list prices rather than reported. */
export const CostDtoSchema = z.object({ usd: z.number(), estimated: z.boolean() });

/**
 * The second Allow button of an approval card: "chat" (Allow in this chat), "task" (a shell tool:
 * for this task) or "host" (`host` for this task).
 */
export const GrantOfferDtoSchema = z.object({
  toolCallId: z.string(),
  scope: z.enum(["chat", "task", "host"]),
  host: z.string().nullish(),
});

/** One message as the web companion reads it. `sentContext` is never part of it. */
export const MessageDtoSchema = z.object({
  id: z.string(),
  role: MessageRoleSchema,
  parts: z.array(WirePartSchema),
  annotations: z.array(UIMessageAnnotationSchema).optional(),
  createdAt: z.string(),
  finishedAt: z.string().nullish(),
  modelId: z.string().nullish(),
  usage: TokenUsageSchema.nullish(),
  translation: z.string().nullish(),
  /** Crew: the member that wrote this turn; null = the chat's own assistant (a crew chat: its lead). */
  speakerId: z.string().nullish(),
  /** Set when the app wrote this message itself (a job's task, a helper's brief...). */
  appOrigin: z.string().nullish(),
  /** The research depth picked for this message ("research" | "deep"). */
  researchDepth: z.string().nullish(),
  /** Why the turn ended early (turn_budget, loop_guard, truncated, cancelled, room_passed...); null = it finished. */
  stopReason: z.string().nullish(),
  /** The provider's own end reason (length, max_tokens, content_filter...). */
  finishReason: z.string().nullish(),
  stepUsages: z.array(StepUsageSchema).optional(),
  /** The chat does not show it: the phone's own rule, decided on the server. */
  hiddenInChat: z.boolean().optional(),
  /** Crew: a near-copy the chat folds under the reply it repeats ("Rex agrees"): the phone's rule. */
  foldedCopy: z.boolean().optional(),
  /** For each tool waiting for approval: the standing grant its card offers. */
  grantOffers: z.array(GrantOfferDtoSchema).optional(),
  /** What it cost, priced on the phone as the app prices it; null when it cannot be priced. */
  cost: CostDtoSchema.nullish(),
});

export const MessageNodeDtoSchema = z.object({
  id: z.string(),
  messages: z.array(MessageDtoSchema),
  selectIndex: z.number(),
  /** Starred in the app. */
  isFavorite: z.boolean().optional(),
});

export const QueuedMessageDtoSchema = z.object({
  id: z.string(),
  parts: z.array(WirePartSchema),
  /** Kept from before the app closed: waits for Resume. */
  restored: z.boolean().optional(),
  /** Being edited on the phone. */
  isEditing: z.boolean().optional(),
});

/** Messages waiting to be sent after the running reply. */
export const MessageQueueDtoSchema = z.object({
  messages: z.array(QueuedMessageDtoSchema),
  paused: z.boolean(),
  /** A paused queue, or messages kept from before the app closed: only Resume sends them. */
  waitsForResume: z.boolean(),
});

/** One crew member as a header or the crew-task card draws it: a name and a face, nothing else. */
export const CrewMemberDtoSchema = z.object({
  id: z.string(),
  /** Blank when its assistant was deleted (`gone`). */
  name: z.string(),
  emoji: z.string().nullish(),
  imageUrl: z.string().nullish(),
  /** What it is good at, in one line. */
  role: z.string(),
  /** Leads the crew. */
  lead: z.boolean(),
  /** Its assistant was deleted ("Former member"). */
  gone: z.boolean(),
});

/** A name the `@` palette offers. */
export const CrewMentionDtoSchema = z.object({ id: z.string(), name: z.string(), detail: z.string().nullish() });

export const CrewTaskItemDtoSchema = z.object({
  id: z.string(),
  title: z.string(),
  /** open, claimed, blocked, done or dropped. */
  status: z.string(),
  assignee: z.string().nullish(),
  /** "read" or "act". */
  kind: z.string(),
  /** The crew helper run working it in the background, if one does. */
  runId: z.string().nullish(),
});

/** The crew task the card shows, while it runs or waits on him. */
export const CrewTaskDtoSchema = z.object({
  id: z.string(),
  goal: z.string(),
  /** planning, running, check, review, final or ask_owner. */
  phase: z.string(),
  lead: z.string(),
  question: z.string().nullish(),
  turnsUsed: z.number(),
  turnCap: z.number(),
  items: z.array(CrewTaskItemDtoSchema),
});

/** A crew chat, or a 1:1 chat with a lead whose crew can work. */
export const CrewDtoSchema = z.object({
  /** Lead first. */
  members: z.array(CrewMemberDtoSchema),
  mentions: z.array(CrewMentionDtoSchema),
  /** `@everyone` is offered (a crew chat). */
  everyone: z.boolean(),
  /** "social" (talk-only) or "work". */
  kind: z.string(),
  capUsd: z.number().nullish(),
  spentUsd: z.number(),
  overBudget: z.boolean(),
  task: CrewTaskDtoSchema.nullish(),
  /** A 1:1 crew task whose crew is gone: his next message ends it. */
  crewGone: z.boolean(),
  /** A crew chat: those who spoke here and are no longer members (their old messages keep a face). */
  speakers: z.array(CrewMemberDtoSchema),
});

export const ConversationDtoSchema = z.object({
  id: z.string(),
  assistantId: z.string(),
  title: z.string(),
  messages: z.array(MessageNodeDtoSchema),
  chatSuggestions: z.array(z.string()),
  isPinned: z.boolean(),
  customSystemPrompt: z.string().nullish(),
  modeInjectionIds: z.array(z.string()).optional(),
  lorebookIds: z.array(z.string()).optional(),
  workspaceCwd: z.string().nullish(),
  folderId: z.string().nullish(),
  createAt: z.number(),
  updateAt: z.number(),
  isGenerating: z.boolean(),
  /** The model picked for this chat only; null = the assistant's default. */
  chatModelId: z.string().nullish(),
  /** Memory recall for this chat only; null = the assistant's setting. */
  memoryEnabled: z.boolean().nullish(),
  queue: MessageQueueDtoSchema.optional(),
  /** Crew chats: the members; empty in a 1:1 chat. */
  participants: z.array(z.string()).optional(),
  /** Crew chats: how the chat picks who answers; "" = a 1:1 chat. */
  roomMode: z.string().optional(),
  /** Crew chats: the lead. */
  roomHostId: z.string().nullish(),
  /** The chat's crew; null for a chat with none. */
  crew: CrewDtoSchema.nullish(),
});

export const ConversationListDtoSchema = z.object({
  id: z.string(),
  assistantId: z.string(),
  title: z.string(),
  isPinned: z.boolean(),
  folderId: z.string().nullish(),
  createAt: z.number(),
  updateAt: z.number(),
  isGenerating: z.boolean(),
  /** A crew chat (listed in its own Crew section). */
  isCrew: z.boolean().optional(),
});

/** Folder (conversation grouping within an assistant). */
export const FolderDtoSchema = z.object({
  id: z.string(),
  assistantId: z.string(),
  name: z.string(),
  sortIndex: z.number(),
  createAt: z.number(),
});

/** Folder list change event (pushed on the shared `/api/events` stream). */
export const FolderListEventDtoSchema = z.object({ assistantId: z.string(), folders: z.array(FolderDtoSchema) });

/** One page of a paged list. */
export function pagedResultSchema<T extends z.ZodType>(item: T) {
  return z.object({ items: z.array(item), nextOffset: z.number().nullish(), hasMore: z.boolean() });
}

export const UploadedFileDtoSchema = z.object({
  id: z.number(),
  url: z.string(),
  fileName: z.string(),
  mime: z.string(),
  size: z.number(),
});

export const UploadFilesResponseDtoSchema = z.object({ files: z.array(UploadedFileDtoSchema) });

export const ConversationListInvalidateEventDtoSchema = z.object({
  type: z.literal("invalidate"),
  assistantId: z.string(),
  timestamp: z.number(),
});

/** The crew chats (listed across assistants) changed. */
export const CrewListInvalidateEventDtoSchema = z.object({ type: z.literal("crew_list_invalidate"), timestamp: z.number() });

export const ConversationSnapshotEventDtoSchema = z.object({
  type: z.literal("snapshot"),
  seq: z.number(),
  conversation: ConversationDtoSchema,
  serverTime: z.number(),
});

export const ConversationNodeUpdateEventDtoSchema = z.object({
  type: z.literal("node_update"),
  seq: z.number(),
  conversationId: z.string(),
  nodeId: z.string(),
  nodeIndex: z.number(),
  node: MessageNodeDtoSchema,
  updateAt: z.number(),
  isGenerating: z.boolean(),
  serverTime: z.number(),
});

export const ConversationErrorEventDtoSchema = z.object({ type: z.literal("error"), message: z.string() });

export const MessageSearchResultDtoSchema = z.object({
  nodeId: z.string(),
  messageId: z.string(),
  conversationId: z.string(),
  title: z.string(),
  updateAt: z.number(),
  snippet: z.string(),
});

// ---- small response bodies

export const WebAuthTokenResponseSchema = z.object({ token: z.string(), expiresAt: z.number() });

/** A route's plain answer: `{"status":"accepted"}` and the like. */
export const StatusBodySchema = z.object({ status: z.string() });

/** A 409's body: `{"error":"generation_in_progress"}` and the like. */
export const ErrorCodeBodySchema = z.object({ error: z.string() });

/** The 428 a destructive action answers until the phone confirms it. */
export const DeviceConfirmationRequiredSchema = z.object({
  error: z.string(),
  code: z.literal(428),
  confirmationId: z.string(),
  action: z.string(),
});

/** Any other failure. */
export const ErrorResponseSchema = z.object({ error: z.string(), code: z.number() });
