/**
 * Message annotations: every kind the server sends.
 * @see ai/src/main/java/me/rerere/ai/ui/UIMessageAnnotation.kt
 */
export interface UrlCitationAnnotation {
  type: "url_citation";
  title: string;
  url: string;
}

/** The memories injected into this turn's prompt ("N memories used"). */
export interface RecalledMemoryAnnotation {
  type: "recalled_memory";
  ids: number[];
  count: number;
  /** Per-id recall signals as "id:ARM:bucket:detail" codes. */
  signals?: string[];
}

/** The plan drafted before a task-shaped turn; `statuses` per step: pending, running, done, failed. */
export interface PlanAnnotation {
  type: "plan";
  steps: string[];
  statuses?: string[];
}

/** The reflection on a turn that force-ended: a retry's new approach, or why it stopped. */
export interface ReflectionAnnotation {
  type: "reflection";
  gaveUp: boolean;
  note: string;
}

/** Crew: why this member spoke. */
export interface RoomTurnAnnotation {
  type: "room_turn";
  reason: string;
  addressedBy?: string | null;
  target?: string | null;
  stance?: string | null;
  gist?: string | null;
  blind?: boolean | null;
  changedFrom?: string | null;
  changeLabel?: string | null;
  changeQuote?: string | null;
  changeBy?: string | null;
  changedLater?: boolean | null;
  aside?: string | null;
  asideWith?: string[] | null;
  asideUpTo?: string | null;
}

export interface Reaction {
  emoji: string;
  from: string;
  kind?: string;
  messageId?: string | null;
}

/** Crew: reactions on this message. */
export interface ReactionsAnnotation {
  type: "reactions";
  items: Reaction[];
}

export interface TeamProofItem {
  ref: string;
  title?: string;
  by?: string | null;
  verdict: string;
  tools?: string[];
}

/** Crew: a team task's final answer and how each item it cites is backed. */
export interface TeamReportAnnotation {
  type: "team_report";
  taskId: string;
  goal?: string;
  proofs?: TeamProofItem[];
}

export interface SplitPositionItem {
  member: string;
  gist: string;
  messageId: string;
}

/** Crew: agents that answered with different options. */
export interface RoomSplitAnnotation {
  type: "room_split";
  positions: SplitPositionItem[];
  decided?: string | null;
}

/** Who wrote a user message that is not his (someone in a bridged Telegram chat). */
export interface SenderAnnotation {
  type: "sender";
  name: string;
}

/** A note he sent while this reply was being written; the model read it before part `partIndex`. */
export interface SteerAnnotation {
  type: "steer";
  text: string;
  partIndex: number;
  atMs?: number;
}

/** His "I trust this chat", tapped at `atMs`. */
export interface OutsideTextClearedAnnotation {
  type: "outside_text_cleared";
  atMs: number;
}

/** Union of the 11 annotation types. */
export type UIMessageAnnotation =
  | UrlCitationAnnotation
  | RecalledMemoryAnnotation
  | PlanAnnotation
  | ReflectionAnnotation
  | RoomTurnAnnotation
  | ReactionsAnnotation
  | TeamReportAnnotation
  | RoomSplitAnnotation
  | SenderAnnotation
  | SteerAnnotation
  | OutsideTextClearedAnnotation;

export type UIMessageAnnotationType = UIMessageAnnotation["type"];
