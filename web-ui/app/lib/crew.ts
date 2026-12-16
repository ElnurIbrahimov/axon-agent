import type {
  AssistantProfile,
  AssistantTag,
  CrewDto,
  CrewMemberDto,
  MessageDto,
  RoomTurnAnnotation,
  Settings,
} from "~/types";

// B8c: the crew rules the browser needs, as the phone keeps them (data/model/Crew.kt,
// room/RoomProjection.kt, RoomMentionCompletionProvider.kt). The server sends who is in a chat and
// what the crew is doing (ConversationDto.crew); these read it.

/** The reserved tag of the hidden group "Crew members" (Crew.kt CREW_MEMBERS_TAG_ID). */
export const CREW_MEMBERS_TAG_ID = "c7e3a9d2-5b14-4f60-9e8a-2d71b0c4f9e5";

/** A crew member: a hidden assistant the pickers leave out. */
export function isCrewMember(assistant: AssistantProfile): boolean {
  return Array.isArray(assistant.tags) && assistant.tags.includes(CREW_MEMBERS_TAG_ID);
}

/** The assistants a chat can be started with or moved to: everyone but the crew members. */
export function pickableAssistants(settings: Settings | null): AssistantProfile[] {
  return (settings?.assistants ?? []).filter((assistant) => !isCrewMember(assistant));
}

/** The picker's tag chips: the crew members' own tag would pick nobody there. */
export function pickableTags(settings: Settings | null): AssistantTag[] {
  return (settings?.assistantTags ?? []).filter((tag) => tag.id !== CREW_MEMBERS_TAG_ID);
}

/** A crew chat (not a 1:1 chat with a lead): only there do members speak in the chat. */
export function isCrewChat(crew: CrewDto | null | undefined): crew is CrewDto {
  return Boolean(crew?.everyone);
}

/** A member of the chat, or someone who spoke here and left (their old messages keep a face). */
export function crewMember(crew: CrewDto | null | undefined, id: string | null | undefined): CrewMemberDto | null {
  if (!crew || !id) return null;
  return crew.members.find((member) => member.id === id) ?? crew.speakers?.find((member) => member.id === id) ?? null;
}

/**
 * In the chat now and able to answer (not removed, not deleted): the roster the phone's split card
 * and reply bar offer, and the only members the server accepts a pick, a reply or a whisper for.
 */
export function isCurrentMember(crew: CrewDto | null | undefined, id: string | null | undefined): boolean {
  return Boolean(crew && id && crew.members.some((member) => member.id === id && !member.gone));
}

export function crewLead(crew: CrewDto | null | undefined): CrewMemberDto | null {
  return crew?.members.find((member) => member.lead) ?? null;
}

/** A member's name as the chat shows it: "Former member" once its assistant is gone. */
export function memberName(member: CrewMemberDto | null | undefined): string {
  if (!member) return "An assistant";
  return member.gone || !member.name.trim() ? "Former member" : member.name;
}

/** Who wrote an assistant message in a crew chat: its speaker, or the lead. Null outside a crew chat. */
export function speakerOf(crew: CrewDto | null | undefined, message: MessageDto): CrewMemberDto | null {
  if (!isCrewChat(crew) || message.role !== "ASSISTANT") return null;
  const id = message.speakerId ?? crewLead(crew)?.id;
  return crewMember(crew, id) ?? (id ? { id, name: "", role: "", lead: false, gone: true } : null);
}

function turnsOf(message: MessageDto): RoomTurnAnnotation[] {
  return (message.annotations ?? []).filter((annotation): annotation is RoomTurnAnnotation => annotation.type === "room_turn");
}

/** His message that answers one member: "Replying to Rex" (RoomProjection.REPLY_REASON). */
export function replyTarget(crew: CrewDto | null | undefined, message: MessageDto): CrewMemberDto | null {
  if (!isCrewChat(crew) || message.role !== "USER") return null;
  const turn = turnsOf(message).find((item) => item.reason === "reply");
  return crewMember(crew, turn?.addressedBy);
}

/** Who alone sees a whisper, or the answer to one (RoomProjection.whisperFor). */
export function whisperTarget(crew: CrewDto | null | undefined, message: MessageDto): CrewMemberDto | null {
  if (!isCrewChat(crew)) return null;
  const turn = turnsOf(message).find((item) => item.reason === "whisper");
  if (!turn) return null;
  const id = message.role === "ASSISTANT" ? (message.speakerId ?? crewLead(crew)?.id) : turn.addressedBy;
  return crewMember(crew, id);
}

/** "Vera changed their mind · was: …": a reply that records the view it moved from. */
export function mindChange(crew: CrewDto | null | undefined, message: MessageDto): string | null {
  const speaker = speakerOf(crew, message);
  if (!speaker) return null;
  const turn = turnsOf(message).find((item) => item.changedFrom != null);
  if (!turn) return null;
  const was = (turn.changedFrom ?? "").trim();
  return was ? `${memberName(speaker)} changed their mind · was: ${was}` : `${memberName(speaker)} changed their mind`;
}

/** A turn that said nothing (RoomPass.isDropped): a pass, or a call that failed. */
export function passOf(message: MessageDto): "passed" | "failed" | null {
  if (message.role !== "ASSISTANT") return null;
  if (message.stopReason === "room_passed") return "passed";
  if (message.stopReason === "room_failed") return "failed";
  return null;
}

// ---- the @ palette (RoomMentionCompletionProvider.kt)

export const EVERYONE = "everyone";
const MAX_NAME_QUERY = 41;

export interface MentionItem {
  label: string;
  insertText: string;
  memberId: string | null;
  detail: string | null;
  score: number;
}

/** The `@` being typed at [caret]: where it starts and what follows it. Null when none is. */
export function mentionAt(
  text: string,
  caret: number,
  names: string[],
): { start: number; query: string } | null {
  if (caret < 0 || caret > text.length) return null;
  const before = text.slice(0, caret);
  const start = before.lastIndexOf("@");
  if (start < 0 || caret - start > MAX_NAME_QUERY) return null;
  if (start > 0 && !/[\s([{"'“‘,.;:!?]/.test(text[start - 1])) return null;
  const query = before.slice(start + 1);
  if (query.includes("\n")) return null;
  // A name with spaces ("@Writer B|" for "Writer Bot"): the query may span spaces while a name starts with it.
  if (/\s/.test(query)) {
    const lower = query.toLowerCase();
    if (!query.trim() || !names.some((name) => name.toLowerCase().startsWith(lower) && name.length > query.length)) {
      return null;
    }
  }
  return { start, query };
}

/**
 * What the palette offers for [query]: a crew chat's members then `@everyone`; a 1:1 chat's crew
 * (no everyone), a name that starts with the query before one that only contains it.
 */
export function mentionItems(crew: CrewDto | null | undefined, query: string): MentionItem[] {
  if (!crew) return [];
  const trimmed = query.trim().toLowerCase();
  const everyone = crew.everyone;
  const named = crew.mentions
    .filter((member) => member.name.trim().length > 0)
    .filter((member) => !trimmed || member.name.toLowerCase().includes(trimmed))
    .map((member, index): MentionItem => {
      const prefix = member.name.toLowerCase().startsWith(trimmed);
      const score = everyone
        ? (trimmed ? 900 : 60) - index
        : !trimmed
          ? 70 - index
          : (prefix ? 950 : 910) - index;
      return { label: member.name, insertText: `@${member.name} `, memberId: member.id, detail: member.detail ?? null, score };
    });
  const all =
    everyone && (!trimmed || EVERYONE.startsWith(trimmed))
      ? [{ label: `@${EVERYONE}`, insertText: `@${EVERYONE} `, memberId: null, detail: null, score: trimmed ? 890 : 50 }]
      : [];
  return [...named, ...all].sort((left, right) => right.score - left.score);
}

/** The text with the `@` at [start]..[caret] replaced by the item, and where the caret goes. */
export function insertMention(
  text: string,
  start: number,
  caret: number,
  item: MentionItem,
): { text: string; caret: number } {
  const next = text.slice(0, start) + item.insertText + text.slice(caret);
  return { text: next, caret: start + item.insertText.length };
}

// ---- the crew-task card (TeamTask.kt)

const PHASE_LINES: Record<string, (lead: string, done: number, total: number) => string> = {
  planning: (lead) => `${lead} is planning`,
  running: (_lead, done, total) => `Working · done ${done}/${total}`,
  check: (lead) => `${lead} is checking the work`,
  review: () => "A colleague is reviewing",
  final: (lead) => `${lead} is writing the answer`,
};

export const TASK_PAUSED = "Paused. Your next message carries it on.";
export const CREW_GONE =
  "The crew is gone: no crew members are left to work on this task. End it, or add a crew member and start again.";

/** The card's status line, in the phone's words; [idle]: nothing runs in the chat. */
export function crewTaskStatus(crew: CrewDto, idle: boolean): string {
  const task = crew.task;
  if (!task) return "";
  if (crew.crewGone) return CREW_GONE;
  if (idle && task.phase !== "ask_owner") return TASK_PAUSED;
  if (task.phase === "ask_owner") return task.question ? `Waiting on you: ${task.question}` : TASK_PAUSED;
  const lead = memberName(crewMember(crew, task.lead));
  const done = task.items.filter((item) => item.status === "done").length;
  return PHASE_LINES[task.phase]?.(lead, done, task.items.length) ?? "";
}

// ---- the phone's crew actions, as plain sends (RoomChatState.kt, RoomChatHost.kt, TeamTask.kt)

/** "Carry on" under a paused crew task: the phone sends these words. */
export const CARRY_ON = "Carry on";

/** What "Go with Rex" sends to Rex (strings.xml room_split_go_with_text). */
export function goWithText(gist: string): string {
  return `Let's go with this: ${gist}`;
}

/** What "Let them settle it" sends, after an @ for each member of the split (room_split_settle_text). */
export function settleText(names: string[]): string {
  const at = names.map((name) => `@${name}`).join(" ");
  return `${at} you disagree. Answer each other's point in one or two sentences and agree on one option.`;
}

/** What "Hear Vera out" sends to Vera (room_hear_out). */
export function hearOutText(name: string): string {
  return `Hear ${name} out`;
}

/** How a crew task starts (RoomTaskFlow.STARTER). */
export const CREW_TASK_STARTER = "Crew task: ";
const PROPOSAL = /^\s*(?:CREW|TEAM) TASK:\s*(.+)$/m;
const GOAL_MAX = 300;

/** A member's proposal line ("CREW TASK: compare three hotels"), for "Run as crew task" (RoomTaskFlow.proposalIn). */
export function proposalIn(text: string): string | null {
  const goal = PROPOSAL.exec(text)?.[1]?.trim();
  return goal ? goal.slice(0, GOAL_MAX) : null;
}
