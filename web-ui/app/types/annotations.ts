import type { z } from "zod";

import type * as S from "./schemas";

/**
 * Message annotations: every kind the server sends.
 * @see ai/src/main/java/me/rerere/ai/ui/UIMessageAnnotation.kt
 */
export type UrlCitationAnnotation = z.infer<typeof S.UrlCitationAnnotationSchema>;

/** The memories injected into this turn's prompt ("N memories used"). */
export type RecalledMemoryAnnotation = z.infer<typeof S.RecalledMemoryAnnotationSchema>;

/** The plan drafted before a task-shaped turn; `statuses` per step: pending, running, done, failed. */
export type PlanAnnotation = z.infer<typeof S.PlanAnnotationSchema>;

/** The reflection on a turn that force-ended: a retry's new approach, or why it stopped. */
export type ReflectionAnnotation = z.infer<typeof S.ReflectionAnnotationSchema>;

/** Crew: why this member spoke. */
export type RoomTurnAnnotation = z.infer<typeof S.RoomTurnAnnotationSchema>;

export type Reaction = z.infer<typeof S.ReactionSchema>;

/** Crew: reactions on this message. */
export type ReactionsAnnotation = z.infer<typeof S.ReactionsAnnotationSchema>;

export type TeamProofItem = z.infer<typeof S.TeamProofItemSchema>;

/** Crew: a crew task's final answer and how each item it cites is backed. */
export type TeamReportAnnotation = z.infer<typeof S.TeamReportAnnotationSchema>;

export type SplitPositionItem = z.infer<typeof S.SplitPositionItemSchema>;

/** Crew: members that answered with different options. */
export type RoomSplitAnnotation = z.infer<typeof S.RoomSplitAnnotationSchema>;

/** Who wrote a user message that is not his (someone in a bridged Telegram chat). */
export type SenderAnnotation = z.infer<typeof S.SenderAnnotationSchema>;

/** A note he sent while this reply was being written; the model read it before part `partIndex`. */
export type SteerAnnotation = z.infer<typeof S.SteerAnnotationSchema>;

/** His "I trust this chat", tapped at `atMs`. */
export type OutsideTextClearedAnnotation = z.infer<typeof S.OutsideTextClearedAnnotationSchema>;

/** Union of the 11 annotation types. */
export type UIMessageAnnotation = z.infer<typeof S.UIMessageAnnotationSchema>;

export type UIMessageAnnotationType = UIMessageAnnotation["type"];
