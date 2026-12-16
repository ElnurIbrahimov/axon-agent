import type { z } from "zod";

import type * as S from "./schemas";

/**
 * Tool approval state
 * @see ai/src/main/java/me/rerere/ai/ui/Message.kt - ToolApprovalState
 */
export type ToolApprovalState = z.infer<typeof S.ToolApprovalStateSchema>;

export type TextPart = z.infer<typeof S.TextPartSchema>;
export type ImagePart = z.infer<typeof S.ImagePartSchema>;
export type VideoPart = z.infer<typeof S.VideoPartSchema>;
export type AudioPart = z.infer<typeof S.AudioPartSchema>;
export type DocumentPart = z.infer<typeof S.DocumentPartSchema>;
export type ReasoningPart = z.infer<typeof S.ReasoningPartSchema>;
export type ToolPart = z.infer<typeof S.ToolPartSchema>;

/**
 * @see ai/src/main/java/me/rerere/ai/ui/UIMessagePart.kt - ServerToolStatus
 */
export type ServerToolStatus = z.infer<typeof S.ServerToolStatusSchema>;

/**
 * A tool the provider ran on its own side (its web search, code run, file search).
 * It never asks for approval; input and output are the provider's own JSON.
 */
export type ServerToolPart = z.infer<typeof S.ServerToolPartSchema>;

/**
 * The finished result of a background helper (a crew helper). `status` is the run's final
 * state name, such as SUCCEEDED, FAILED, TIMED_OUT or CANCELLED.
 */
export type SubAgentResultPart = z.infer<typeof S.SubAgentResultPartSchema>;

/**
 * Union type for all message parts the app draws. The retired search, tool_call and tool_result
 * types are not listed: the renderers show them as unsupported content.
 * @see ai/src/main/java/me/rerere/ai/ui/UIMessagePart.kt - UIMessagePart
 */
export type UIMessagePart = z.infer<typeof S.UIMessagePartSchema>;
