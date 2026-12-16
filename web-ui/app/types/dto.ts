import type { MessageRole, StepUsage, TokenUsage } from "./core";
import type { UIMessageAnnotation } from "./annotations";
import type { UIMessagePart } from "./parts";

export interface ConversationListDto {
  id: string;
  assistantId: string;
  title: string;
  isPinned: boolean;
  folderId?: string | null;
  createAt: number;
  updateAt: number;
  isGenerating: boolean;
}

/**
 * Folder (conversation grouping within an assistant)
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt - FolderDto
 */
export interface FolderDto {
  id: string;
  assistantId: string;
  name: string;
  sortIndex: number;
  createAt: number;
}

/**
 * Folder list change event (pushed on the shared `/api/events` stream)
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt - FolderListEvent
 */
export interface FolderListEventDto {
  assistantId: string;
  folders: FolderDto[];
}

export interface PagedResult<T> {
  items: T[];
  nextOffset?: number | null;
  hasMore: boolean;
}

export interface UploadedFileDto {
  id: number;
  url: string;
  fileName: string;
  mime: string;
  size: number;
}

export interface UploadFilesResponseDto {
  files: UploadedFileDto[];
}

export interface ConversationListInvalidateEventDto {
  type: "invalidate";
  assistantId: string;
  timestamp: number;
}

/**
 * Message DTO (for API response)
 * @see app/src/main/java/me/rerere/rikkahub/web/dto/WebDto.kt - MessageDto
 */
export interface MessageDto {
  id: string;
  role: MessageRole;
  parts: UIMessagePart[];
  annotations?: UIMessageAnnotation[];
  createdAt: string;
  finishedAt?: string | null;
  modelId?: string | null;
  usage?: TokenUsage | null;
  translation?: string | null;
  /** Crew: the assistant that wrote this turn; null = the chat's own. */
  speakerId?: string | null;
  /** Set when the app wrote this message itself (a job's task, a helper's brief...). */
  appOrigin?: string | null;
  /** The research depth picked for this message ("research" | "deep"). */
  researchDepth?: string | null;
  /** Why the turn ended early (turn_budget, loop_guard, truncated, cancelled...); null = it finished. */
  stopReason?: string | null;
  /** The provider's own end reason (length, max_tokens, content_filter...). */
  finishReason?: string | null;
  stepUsages?: StepUsage[];
  /** The chat does not show it: the phone's own rule, decided on the server. */
  hiddenInChat?: boolean;
  /** For each tool waiting for approval: the standing grant its card offers. */
  grantOffers?: GrantOfferDto[];
  /** What it cost, priced on the phone as the app prices it; null when it cannot be priced. */
  cost?: CostDto | null;
}

/** A price in USD; `estimated` when worked out from list prices rather than reported. */
export interface CostDto {
  usd: number;
  estimated: boolean;
}

/**
 * The second Allow button of an approval card: "chat" (Allow in this chat), "task" (a shell
 * tool: for this task) or "host" (`host` for this task).
 */
export interface GrantOfferDto {
  toolCallId: string;
  scope: "chat" | "task" | "host";
  host?: string | null;
}

export interface MessageNodeDto {
  id: string;
  messages: MessageDto[];
  selectIndex: number;
  /** Starred in the app. */
  isFavorite?: boolean;
}

export interface QueuedMessageDto {
  id: string;
  parts: UIMessagePart[];
  /** Kept from before the app closed: waits for Resume. */
  restored?: boolean;
  /** Being edited on the phone. */
  isEditing?: boolean;
}

/** Messages waiting to be sent after the running reply. */
export interface MessageQueueDto {
  messages: QueuedMessageDto[];
  paused: boolean;
  /** A paused queue, or messages kept from before the app closed: only Resume sends them. */
  waitsForResume: boolean;
}

export interface ConversationDto {
  id: string;
  assistantId: string;
  title: string;
  messages: MessageNodeDto[];
  chatSuggestions: string[];
  isPinned: boolean;
  customSystemPrompt?: string | null;
  modeInjectionIds?: string[];
  lorebookIds?: string[];
  workspaceCwd?: string | null;
  folderId?: string | null;
  createAt: number;
  updateAt: number;
  isGenerating: boolean;
  /** The model picked for this chat only; null = the assistant's default. */
  chatModelId?: string | null;
  /** Memory recall for this chat only; null = the assistant's setting. */
  memoryEnabled?: boolean | null;
  queue?: MessageQueueDto;
}

export interface ConversationSnapshotEventDto {
  type: "snapshot";
  seq: number;
  conversation: ConversationDto;
  serverTime: number;
}

export interface ConversationNodeUpdateEventDto {
  type: "node_update";
  seq: number;
  conversationId: string;
  nodeId: string;
  nodeIndex: number;
  node: MessageNodeDto;
  updateAt: number;
  isGenerating: boolean;
  serverTime: number;
}

export interface ConversationErrorEventDto {
  type: "error";
  message: string;
}

export interface MessageSearchResultDto {
  nodeId: string;
  messageId: string;
  conversationId: string;
  title: string;
  updateAt: number;
  snippet: string;
}
