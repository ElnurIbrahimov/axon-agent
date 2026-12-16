import * as React from "react";

import {
  AlertTriangle,
  CircleCheck,
  CircleMinus,
  CircleX,
  Clock3,
  EyeOff,
  ListTodo,
  Reply,
  Users,
} from "lucide-react";

import Markdown from "~/components/markdown/markdown";
import { UIAvatar } from "~/components/ui/ui-avatar";
import type { CrewActions } from "~/hooks/use-crew-actions";
import {
  crewMember,
  crewTaskStatus,
  isCrewChat,
  memberName,
  mindChange,
  proposalIn,
  replyTarget,
  whisperTarget,
  isCurrentMember,
} from "~/lib/crew";
import { toastError } from "~/lib/error";
import { cn } from "~/lib/utils";
import type { CrewDto, CrewMemberDto, MessageDto, MessageNodeDto, RoomSplitAnnotation, TeamReportAnnotation } from "~/types";

import { formatUsd } from "./message-extras";

// B8c W8: a crew chat in the browser, worded as the phone's crew rows are (CrewRows.kt, RoomLive.kt,
// RoomExtras.kt, TeamTask.kt): who speaks, whom his message answers or whispers to, who agrees, where
// the members split, how a crew task's answer is backed, and the crew task itself.

interface CrewView {
  crew: CrewDto | null;
  /** The phone's crew actions for this chat; null where none can be taken (a test, a preview). */
  actions: CrewActions | null;
}

const EMPTY_VIEW: CrewView = { crew: null, actions: null };
const CrewContext = React.createContext<CrewView>(EMPTY_VIEW);

/**
 * Every message of the chat by id, folded near-copies included (an "agrees" chip opens one). Kept
 * apart from the crew: it changes with every streamed chunk, and only the reaction rows read it,
 * so a chunk re-draws those rows, never the whole timeline.
 */
const CrewMessagesContext = React.createContext<Map<string, MessageDto>>(new Map());

/** [value], or the earlier one while it is the same JSON (a snapshot sends a new but equal crew). */
function useStableByValue<T>(value: T): T {
  const kept = React.useRef<{ value: T; json: string } | null>(null);
  const json = JSON.stringify(value ?? null);
  if (!kept.current || kept.current.json !== json) kept.current = { value, json };
  return kept.current.value;
}

/** The open chat's crew, for every message under it. A chat with no crew provides none. */
export function CrewProvider({
  crew,
  nodes,
  actions = null,
  children,
}: {
  crew: CrewDto | null | undefined;
  nodes: MessageNodeDto[] | undefined;
  actions?: CrewActions | null;
  children: React.ReactNode;
}) {
  const stableCrew = useStableByValue(crew ?? null);
  const view = React.useMemo<CrewView>(
    () => (stableCrew ? { crew: stableCrew, actions } : EMPTY_VIEW),
    [stableCrew, actions],
  );
  const byId = React.useMemo(() => {
    const map = new Map<string, MessageDto>();
    if (!stableCrew) return map;
    for (const node of nodes ?? []) for (const message of node.messages) map.set(message.id, message);
    return map;
  }, [stableCrew, nodes]);
  return (
    <CrewContext.Provider value={view}>
      <CrewMessagesContext.Provider value={byId}>{children}</CrewMessagesContext.Provider>
    </CrewContext.Provider>
  );
}

export function useCrew(): CrewView {
  return React.useContext(CrewContext);
}

/** Runs a crew action, and says so in a toast when the phone refuses it. */
function useRun() {
  const [busy, setBusy] = React.useState(false);
  const run = React.useCallback(async (action: () => Promise<void>, failure: string) => {
    setBusy(true);
    try {
      await action();
    } catch (error) {
      toastError(error, failure);
    } finally {
      setBusy(false);
    }
  }, []);
  return { busy, run };
}

const INKS = ["text-sky-600", "text-amber-600", "text-emerald-600", "text-rose-600", "text-violet-600", "text-teal-600"];

/** A member's colour, by its place in the crew (the lead first). */
export function memberInk(crew: CrewDto | null, id: string | null | undefined): string {
  const index = crew?.members.findIndex((member) => member.id === id) ?? -1;
  return index < 0 ? "text-muted-foreground" : INKS[index % INKS.length];
}

export function CrewFace({ member, className }: { member: CrewMemberDto; className?: string }) {
  return (
    <UIAvatar
      name={memberName(member)}
      avatar={member.gone ? null : { content: member.emoji ?? undefined, url: member.imageUrl ?? undefined }}
      className={className ?? "size-7"}
    />
  );
}

/** Above a member's message in a crew chat: its face and name (the lead says so). */
export function CrewSpeakerHeader({ member }: { member: CrewMemberDto }) {
  const { crew } = useCrew();
  return (
    <div data-crew-speaker={member.id} className="flex items-center gap-2">
      <CrewFace member={member} />
      <span className={cn("truncate text-sm font-medium", memberInk(crew, member.id))}>{memberName(member)}</span>
      {member.lead ? (
        <span className="rounded-full border border-border px-1.5 text-[10px] text-muted-foreground">Lead</span>
      ) : null}
    </div>
  );
}

/** Above a message: the member his message answers, and who alone sees a whisper (ReplyStubs). */
export function CrewTurnStubs({ message }: { message: MessageDto }) {
  const { crew } = useCrew();
  const replied = replyTarget(crew, message);
  const whisper = whisperTarget(crew, message);
  if (!replied && !whisper) return null;
  const alignRight = message.role === "USER";
  return (
    <div className={cn("flex w-full flex-col gap-0.5 text-[11px] text-muted-foreground", alignRight ? "items-end" : "items-start")}>
      {replied ? (
        <span data-crew-reply className="inline-flex items-center gap-1">
          <Reply className="size-3" />
          Replying to <span className={cn("font-medium", memberInk(crew, replied.id))}>{memberName(replied)}</span>
        </span>
      ) : null}
      {whisper ? (
        <span data-crew-whisper className="inline-flex items-center gap-1">
          <EyeOff className="size-3" />
          {`Whisper · only ${memberName(whisper)} sees this`}
        </span>
      ) : null}
    </div>
  );
}

/** A turn that said nothing: "Rex passed", or "Rex couldn't answer" for a call that failed. */
export function CrewPassChip({ name, failed }: { name: string; failed: boolean }) {
  return (
    <span
      data-crew-pass={failed ? "failed" : "passed"}
      className="inline-flex items-center gap-1.5 rounded-full bg-muted/60 px-2.5 py-1 text-xs text-muted-foreground"
    >
      {failed ? <CircleX className="size-3" /> : <CircleMinus className="size-3" />}
      {failed ? `${name} couldn't answer` : `${name} passed`}
    </span>
  );
}

/** Under a member's reply: "Vera changed their mind · was: …". */
export function CrewMindChange({ message }: { message: MessageDto }) {
  const { crew } = useCrew();
  const line = mindChange(crew, message);
  if (!line) return null;
  return (
    <p data-crew-mind-change className="truncate text-xs text-muted-foreground">
      {line}
    </p>
  );
}

/**
 * Under a message: "Vera agrees" for each near-copy folded under it (tap to read it, as the phone's
 * chip opens it), then the emoji reactions with the members who left them. A member's pass is kept
 * for the members' history only and draws nothing; his own reaction is the emoji alone (no face),
 * as on the phone (ChatMessage.kt, RoomLive.kt).
 */
export function CrewReactionRow({ message }: { message: MessageDto }) {
  const { crew } = useCrew();
  const byId = React.useContext(CrewMessagesContext);
  const [open, setOpen] = React.useState<string | null>(null);
  if (!isCrewChat(crew)) return null;
  const reactions = (message.annotations ?? [])
    .flatMap((annotation) => (annotation.type === "reactions" ? annotation.items : []))
    .filter((reaction) => reaction.kind !== "pass");
  if (reactions.length === 0) return null;
  const agreements = reactions.filter((reaction) => reaction.kind === "dup" || reaction.kind === "agree");
  const emojis = new Map<string, string[]>();
  for (const reaction of reactions) {
    if (reaction.kind === "dup" || reaction.kind === "agree") continue;
    const names = emojis.get(reaction.emoji) ?? [];
    const peer = crewMember(crew, reaction.from);
    if (peer) names.push(memberName(peer));
    emojis.set(reaction.emoji, names);
  }
  const opened = open ? byId.get(open) : undefined;
  const openedBy = opened ? crewMember(crew, opened.speakerId) : null;
  return (
    <div data-crew-reactions className="flex w-full flex-col gap-2">
      <div className="flex flex-wrap gap-1.5">
        {agreements.map((reaction, index) => {
          const peer = crewMember(crew, reaction.from);
          if (!peer) return null;
          return (
            <button
              key={`${reaction.from}-${index}`}
              type="button"
              aria-expanded={reaction.messageId != null && open === reaction.messageId}
              className="inline-flex items-center gap-1 rounded-full border border-border bg-background px-2 py-0.5 text-xs"
              onClick={() => {
                if (reaction.messageId) setOpen((current) => (current === reaction.messageId ? null : (reaction.messageId ?? null)));
              }}
            >
              <span className={cn("font-medium", memberInk(crew, peer.id))}>{memberName(peer)}</span> agrees
            </button>
          );
        })}
        {Array.from(emojis.entries()).map(([emoji, names]) => (
          <span
            key={emoji}
            data-reaction={emoji}
            title={names.join(", ") || undefined}
            className="inline-flex items-center gap-1 rounded-full border border-border bg-background px-2 py-0.5 text-xs"
          >
            <span>{emoji}</span>
            {names.length > 0 ? <span className="text-muted-foreground">{names.slice(0, 3).join(", ")}</span> : null}
          </span>
        ))}
      </div>
      {opened ? (
        <div data-crew-folded-copy className="rounded-lg bg-muted/40 px-3 py-2 text-sm">
          <p className="mb-1 text-[11px] text-muted-foreground">{`${memberName(openedBy)} said much the same:`}</p>
          <Markdown content={opened.parts.map((part) => (part.type === "text" ? part.text : "")).join("\n")} />
        </div>
      ) : null}
    </div>
  );
}

/**
 * Under the round's last answer when the members back different options: each one, "Go with Rex",
 * or "Let them settle it". Once he answered (here or on the phone) it shrinks to what he chose.
 */
export function CrewSplitCard({ message }: { message: MessageDto }) {
  const { crew, actions } = useCrew();
  const { busy, run } = useRun();
  if (!isCrewChat(crew)) return null;
  const split = (message.annotations ?? []).find((annotation): annotation is RoomSplitAnnotation => annotation.type === "room_split");
  if (!split) return null;
  const positions = split.positions
    .map((position) => ({ position, peer: crewMember(crew, position.member) }))
    .filter((entry): entry is { position: (typeof split.positions)[number]; peer: CrewMemberDto } => entry.peer !== null);
  if (positions.length < 2) return null;
  if (split.decided != null) {
    const chosen = crewMember(crew, split.decided);
    return (
      <p data-crew-split="decided" className="text-xs text-muted-foreground">
        {chosen ? `You went with ${memberName(chosen)}` : "You let them settle it"}
      </p>
    );
  }
  return (
    <div data-crew-split="open" className="w-full rounded-lg bg-muted/40 px-3 py-2 text-xs">
      <p className="mb-1.5 font-semibold text-foreground">They disagree</p>
      <ul className="space-y-1">
        {positions.map(({ position, peer }) => (
          <li key={position.member} className="flex items-center gap-2">
            <span className={cn("shrink-0 font-medium", memberInk(crew, peer.id))}>{memberName(peer)}</span>
            <span className="min-w-0 flex-1 text-foreground">{position.gist}</span>
            {/* Only a member still in the chat can be gone with (the phone offers its roster). */}
            {actions && isCurrentMember(crew, peer.id) ? (
              <button
                type="button"
                disabled={busy}
                className="shrink-0 rounded-full px-2 py-0.5 text-primary hover:bg-primary/10 disabled:opacity-50"
                onClick={() => void run(() => actions.goWith(message.id, peer.id, position.gist), "Could not send your pick.")}
              >
                {`Go with ${memberName(peer)}`}
              </button>
            ) : null}
          </li>
        ))}
      </ul>
      {actions ? (
        <button
          type="button"
          disabled={busy}
          className="mt-1.5 rounded-full px-2 py-0.5 text-muted-foreground hover:bg-muted disabled:opacity-50"
          onClick={() =>
            void run(
              () =>
                actions.settle(
                  message.id,
                  // As the phone's: only those still in the chat are named (its roster's peers).
                  positions.filter(({ peer }) => isCurrentMember(crew, peer.id)).map(({ peer }) => memberName(peer)),
                ),
              "Could not ask them to settle it.",
            )
          }
        >
          Let them settle it
        </button>
      ) : null}
    </div>
  );
}

/** Under a member's reply that proposes a crew task: the button that puts it in the composer. */
export function CrewProposal({ message }: { message: MessageDto }) {
  const { crew, actions } = useCrew();
  if (!isCrewChat(crew) || !actions || message.role !== "ASSISTANT") return null;
  const goal = proposalIn(message.parts.map((part) => (part.type === "text" ? part.text : "")).join("\n"));
  if (!goal) return null;
  return (
    <button
      type="button"
      data-crew-proposal
      className="inline-flex items-center gap-1.5 rounded-full px-2 py-1 text-xs text-primary hover:bg-primary/10"
      onClick={() => actions.runAsTask(goal)}
    >
      <ListTodo className="size-3.5" />
      Run as crew task
    </button>
  );
}

const VERDICTS: Record<string, string> = {
  verified: "verified",
  not_done: "not done",
  unknown: "unknown item",
};

/** Under a crew task's answer: each cited item and whether a tool result backs it (any chat). */
export function TeamProofRow({ message }: { message: MessageDto }) {
  const report = (message.annotations ?? []).find((annotation): annotation is TeamReportAnnotation => annotation.type === "team_report");
  const proofs = report?.proofs ?? [];
  if (proofs.length === 0) return null;
  const backed = proofs.filter((proof) => proof.verdict === "verified").length;
  return (
    <div data-crew-proofs className="flex w-full flex-col gap-1">
      <p className="text-xs text-muted-foreground">{`Backed by a tool result: ${backed}/${proofs.length}`}</p>
      <div className="flex flex-wrap gap-1.5">
        {proofs.map((proof) => {
          const verified = proof.verdict === "verified";
          const tools = (proof.tools ?? []).slice(0, 2).join(", ");
          let label = `#${proof.ref} ${VERDICTS[proof.verdict] ?? "no proof"}`;
          if (proof.by) label += ` · ${proof.by}`;
          if (verified && tools) label += ` · ${tools}`;
          return (
            <span
              key={proof.ref}
              data-verdict={proof.verdict}
              className={cn(
                "inline-flex items-center gap-1 rounded-md px-2 py-0.5 text-[11px]",
                verified ? "bg-secondary text-secondary-foreground" : "bg-amber-500/15 text-foreground",
              )}
            >
              {verified ? <CircleCheck className="size-3" /> : <AlertTriangle className="size-3" />}
              {label}
            </span>
          );
        })}
      </div>
    </div>
  );
}

/**
 * The crew task above the composer, in a crew chat or a 1:1 chat with a lead: its goal, where it
 * stands (the phone's words; [idle]: nothing runs in the chat), each item with who does it, and the
 * card's Carry on (while it waits on him) and End task.
 */
export function CrewTaskCard({ crew, idle, actions = null }: { crew: CrewDto; idle: boolean; actions?: CrewActions | null }) {
  const [open, setOpen] = React.useState(true);
  const { busy, run } = useRun();
  const task = crew.task;
  if (!task) return null;
  const lead = crewMember(crew, task.lead);
  const waiting = !crew.crewGone && (task.phase === "ask_owner" || idle);
  return (
    <div data-crew-task={task.id} className="w-full rounded-2xl bg-muted/50 px-3 py-2 text-xs">
      <button
        type="button"
        aria-expanded={open}
        className="flex w-full items-center gap-2 text-left"
        onClick={() => setOpen((value) => !value)}
      >
        {lead ? <CrewFace member={lead} className="size-5" /> : <Users className="size-4" />}
        <span className="min-w-0 flex-1">
          <span className="block truncate text-sm font-semibold text-foreground">{task.goal}</span>
          <span className={cn("block", waiting || crew.crewGone ? "text-amber-600" : "text-muted-foreground")}>
            {crewTaskStatus(crew, idle)}
          </span>
        </span>
      </button>
      {open ? (
        <ul className="mt-2 space-y-1">
          {task.items.map((item) => {
            const worker = crewMember(crew, item.assignee);
            const dropped = item.status === "dropped";
            const helping = item.runId != null && item.status === "claimed";
            return (
              <li key={item.id} data-item-status={item.status} className="flex items-center gap-2">
                {item.status === "done" ? (
                  <CircleCheck aria-label="done" className="size-3.5 text-primary" />
                ) : item.status === "blocked" ? (
                  <AlertTriangle aria-label="blocked" className="size-3.5 text-amber-600" />
                ) : (
                  <Clock3 aria-label={item.status} className="size-3.5 text-muted-foreground" />
                )}
                <span className={cn("min-w-0 flex-1 truncate text-foreground", dropped && "text-muted-foreground line-through")}>
                  {item.title}
                </span>
                {helping ? <span className="text-[11px] text-muted-foreground">Crew helper working</span> : null}
                {worker ? <span className={cn("shrink-0 text-[11px]", memberInk(crew, worker.id))}>{memberName(worker)}</span> : null}
              </li>
            );
          })}
        </ul>
      ) : null}
      <div className="mt-2 flex items-center gap-1">
        <p className="flex-1 text-[11px] text-muted-foreground">Crew task</p>
        {actions && waiting ? (
          <button
            type="button"
            disabled={busy}
            className="rounded-full px-2 py-0.5 text-primary hover:bg-primary/10 disabled:opacity-50"
            onClick={() => void run(actions.carryOn, "Could not carry on.")}
          >
            Carry on
          </button>
        ) : null}
        {actions ? (
          <button
            type="button"
            disabled={busy}
            className="rounded-full px-2 py-0.5 text-muted-foreground hover:bg-muted disabled:opacity-50"
            onClick={() => void run(actions.endTask, "Could not end the crew task.")}
          >
            End task
          </button>
        ) : null}
      </div>
    </div>
  );
}

/** Today's crew budget is used up: only the lead answers until he lifts it on the phone. */
export function CrewBudgetNote({ crew }: { crew: CrewDto }) {
  if (!crew.overBudget || crew.capUsd == null) return null;
  return (
    <p data-crew-budget className="rounded-2xl bg-amber-500/10 px-3 py-2 text-xs text-foreground">
      {`Today's crew budget is used up (${formatUsd(crew.capUsd)}). Only the lead answers.`}
    </p>
  );
}

/** Above the composer: the budget note and the crew task's card, when there are any. */
export function CrewComposerHead({ crew, idle, actions = null }: { crew: CrewDto; idle: boolean; actions?: CrewActions | null }) {
  if (!crew.task && !crew.overBudget) return null;
  return (
    <div className="mx-auto flex w-full max-w-3xl flex-col gap-2 px-4">
      <CrewBudgetNote crew={crew} />
      <CrewTaskCard crew={crew} idle={idle} actions={actions} />
    </div>
  );
}

/** Who sent a message in a bridged Telegram chat that is not his. */
export function SenderLine({ message }: { message: MessageDto }) {
  const sender = (message.annotations ?? []).find((annotation) => annotation.type === "sender");
  if (!sender || sender.type !== "sender") return null;
  return <p data-sender className="text-right text-[11px] text-muted-foreground">{`From ${sender.name}`}</p>;
}
