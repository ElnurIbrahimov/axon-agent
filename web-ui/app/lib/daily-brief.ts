import type { MessageDto, MessageNodeDto } from "~/types";

// The Daily brief writes every morning into one shared chat. Its request turn is hidden; the
// phone opens each brief with a divider, "Daily brief · Wednesday, November 25", in its place
// (ChatDatePresentation.kt DailyBriefDivider, AutoCompactionMessageGroup.kt dailyBriefTurnsBefore).

const DAILY_BRIEF_ORIGIN = "daily_brief";
const SCHEDULED_JOB_ORIGIN = "scheduled_job";
/** How a brief turn written before its own origin existed reads (DailyBriefContext.kt). */
const BRIEF_LABEL_PREFIX = "(Daily brief for ";

function messageText(message: MessageDto): string {
  return message.parts
    .map((part) => (part.type === "text" ? part.text : ""))
    .join("");
}

/** A Daily brief run's request turn (DailyBriefContext.kt isDailyBriefTurn). */
export function isDailyBriefTurn(message: MessageDto): boolean {
  if (message.role !== "USER") return false;
  if (message.appOrigin === DAILY_BRIEF_ORIGIN) return true;
  return message.appOrigin === SCHEDULED_JOB_ORIGIN && messageText(message).startsWith(BRIEF_LABEL_PREFIX);
}

/**
 * For each shown message that opens a brief, the brief's turn (it carries the day): walking the
 * chat, a brief turn waits for the next shown message; a hidden one passes it on. A brief still
 * waiting for its reply has no divider yet.
 */
export function dailyBriefTurnsBefore(
  nodes: MessageNodeDto[],
  shownIds: ReadonlySet<string>,
): Map<string, MessageDto> {
  const turns = new Map<string, MessageDto>();
  let pending: MessageDto | null = null;
  for (const node of nodes) {
    const message = node.messages[node.selectIndex] ?? node.messages[0];
    if (!message) continue;
    if (isDailyBriefTurn(message)) {
      pending = message;
    } else if (shownIds.has(message.id)) {
      if (pending) turns.set(message.id, pending);
      pending = null;
    }
  }
  return turns;
}

/** "Daily brief · Wednesday, November 25", the day read from the turn's own time. */
export function dailyBriefLabel(turn: MessageDto): string {
  const day = new Date(turn.createdAt);
  if (Number.isNaN(day.getTime())) return "Daily brief";
  const date = new Intl.DateTimeFormat("en-US", {
    weekday: "long",
    month: "long",
    day: "numeric",
  }).format(day);
  return `Daily brief · ${date}`;
}
