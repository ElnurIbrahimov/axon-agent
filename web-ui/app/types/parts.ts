/**
 * Tool approval state
 * @see ai/src/main/java/me/rerere/ai/ui/Message.kt - ToolApprovalState
 */
export type ToolApprovalState =
  | { type: "auto" }
  | { type: "pending" }
  | { type: "approved" }
  | { type: "denied"; reason: string }
  | { type: "answered"; answer: string };

interface BaseMessagePart {
  metadata?: Record<string, unknown> | null;
}

export interface TextPart extends BaseMessagePart {
  type: "text";
  text: string;
}

export interface ImagePart extends BaseMessagePart {
  type: "image";
  url: string;
}

export interface VideoPart extends BaseMessagePart {
  type: "video";
  url: string;
}

export interface AudioPart extends BaseMessagePart {
  type: "audio";
  url: string;
}

export interface DocumentPart extends BaseMessagePart {
  type: "document";
  url: string;
  fileName: string;
  mime: string;
}

export interface ReasoningPart extends BaseMessagePart {
  type: "reasoning";
  reasoning: string;
  createdAt?: string;
  finishedAt?: string | null;
}

export interface ToolPart extends BaseMessagePart {
  type: "tool";
  toolCallId: string;
  toolName: string;
  input: string;
  output: UIMessagePart[];
  approvalState: ToolApprovalState;
}

/**
 * @see ai/src/main/java/me/rerere/ai/ui/UIMessagePart.kt - ServerToolStatus
 */
export type ServerToolStatus = "in_progress" | "completed" | "failed";

/**
 * A tool the provider ran on its own side (its web search, code run, file search).
 * It never asks for approval; input and output are the provider's own JSON.
 */
export interface ServerToolPart extends BaseMessagePart {
  type: "server_tool";
  toolCallId: string;
  toolName: string;
  input?: unknown;
  output?: unknown;
  status: ServerToolStatus;
}

/**
 * The finished result of a background helper (sub-agent). `status` is the run's final
 * state name, such as SUCCEEDED, FAILED, TIMED_OUT or CANCELLED.
 */
export interface SubAgentResultPart extends BaseMessagePart {
  type: "subagent_result";
  runId: string;
  label: string;
  status: string;
  result?: string | null;
  error?: string | null;
  requester?: string | null;
}

/**
 * Union type for all message parts the server still sends. The retired search, tool_call
 * and tool_result types are not listed: the renderers show them as unsupported content.
 * @see ai/src/main/java/me/rerere/ai/ui/UIMessagePart.kt - UIMessagePart
 */
export type UIMessagePart =
  | TextPart
  | ImagePart
  | VideoPart
  | AudioPart
  | DocumentPart
  | ReasoningPart
  | ToolPart
  | ServerToolPart
  | SubAgentResultPart;
