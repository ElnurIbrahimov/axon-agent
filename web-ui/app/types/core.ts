/**
 * Message role, as the server sends it (MessageDto.role is the enum's name).
 * @see ai/src/main/java/me/rerere/ai/core/MessageRole.kt
 */
export type MessageRole = "SYSTEM" | "USER" | "ASSISTANT" | "TOOL";

/**
 * Token usage information
 * @see ai/src/main/java/me/rerere/ai/core/Usage.kt
 */
export interface TokenUsage {
  promptTokens: number;
  completionTokens: number;
  cachedTokens: number;
  totalTokens: number;
  /** Prompt-cache write tokens (billed above the plain input rate). */
  cacheWriteTokens?: number;
  /** The provider's own cost in USD (OpenRouter `usage.cost`); null when it reports none. */
  cost?: number | null;
  /** The prompt of the last request of a multi-step turn: the context the chat now fills. 0 = not recorded. */
  lastRequestPromptTokens?: number;
  /** Thinking tokens inside completionTokens, when the provider says. */
  reasoningTokens?: number;
  cacheWrite1hTokens?: number;
}

/**
 * One model request of the turn that wrote a reply.
 * @see ai/src/main/java/me/rerere/ai/ui/Message.kt - StepUsage
 */
export interface StepUsage {
  prompt: number;
  cached: number;
  completion: number;
  /** Why the step re-read its prompt at full price, if it did. */
  miss?: string | null;
}
