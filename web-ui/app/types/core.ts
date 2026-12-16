import type { z } from "zod";

import type * as S from "./schemas";

/**
 * Message role, as the server sends it (MessageDto.role is the enum's name).
 * @see ai/src/main/java/me/rerere/ai/core/MessageRole.kt
 */
export type MessageRole = z.infer<typeof S.MessageRoleSchema>;

/**
 * Token usage information
 * @see ai/src/main/java/me/rerere/ai/core/Usage.kt
 */
export type TokenUsage = z.infer<typeof S.TokenUsageSchema>;

/**
 * One model request of the turn that wrote a reply.
 * @see ai/src/main/java/me/rerere/ai/ui/Message.kt - StepUsage
 */
export type StepUsage = z.infer<typeof S.StepUsageSchema>;
