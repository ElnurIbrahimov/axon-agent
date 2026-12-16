import type { MessageRole, TokenUsage } from "./core";
import type { UIMessageAnnotation } from "./annotations";
import type { UIMessagePart } from "./parts";

/**
 * UI Message
 * @see ai/src/main/java/me/rerere/ai/ui/Message.kt - UIMessage
 */
export interface UIMessage {
  id: string;
  role: MessageRole;
  parts: UIMessagePart[];
  annotations: UIMessageAnnotation[];
  createdAt: string;
  finishedAt?: string | null;
  modelId?: string | null;
  usage?: TokenUsage | null;
  translation?: string | null;
}

/**
 * Answers a tool waiting for approval. `scope` "chat" asks for the standing grant the card offers
 * (the phone confirms it); `toolName` names the tool it covers.
 */
export type ToolApprovalHandler = (
  toolCallId: string,
  approved: boolean,
  reason: string,
  answer?: string,
  scope?: "chat",
  toolName?: string,
) => void | Promise<void>;
