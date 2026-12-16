import * as React from "react";

import { Brain, ChevronDown, Languages, Lightbulb, ListTodo } from "lucide-react";

import Markdown from "~/components/markdown/markdown";
import { cn } from "~/lib/utils";
import type {
  ConversationDto,
  CostDto,
  PlanAnnotation,
  RecalledMemoryAnnotation,
  ReflectionAnnotation,
  SteerAnnotation,
  UIMessageAnnotation,
} from "~/types";

// What a message shows beyond its parts, worded and laid out as the phone's chat does
// (ChatMessage.kt): the plan and reflection cards, the memory chip, the notes sent while the reply
// was written, the translation, the stop marker and the cost.

/** The phone's stop marker wording (ChatMessage.kt stopReasonLabelRes). */
export function stopReasonLabel(reason: string): string {
  switch (reason) {
    case "turn_budget":
      return "Stopped early - time budget reached";
    case "token_budget":
      return "Stopped early - token budget reached";
    case "loop_guard":
      return "Stopped early - kept repeating the same step";
    case "max_steps":
      return "Stopped early - step limit reached";
    case "tool_errors":
      return "Stopped early - all tool calls failed";
    case "truncated":
      return "Stopped early - the reply was cut off (token limit)";
    case "context_full":
      return "Stopped early - the conversation filled the context window. Shrink the chat to continue";
    case "cancelled":
      return "Stopped - you cancelled this reply";
    case "failed":
      return "Stopped - the reply failed partway";
    case "interrupted":
      return "Stopped - the app closed before this reply finished";
    case "filtered":
      return "Stopped - the provider blocked the rest of this reply";
    default:
      return "Stopped early before finishing";
  }
}

/** "$0.03", "<$0.01", "$4", "$123": the phone's CostEngine.formatUsd. */
export function formatUsd(usd: number): string {
  if (usd <= 0) return "$0";
  if (usd < 0.01) return "<$0.01";
  if (usd < 100) {
    const rounded = Math.round(usd * 100) / 100;
    return `$${rounded % 1 === 0 ? rounded.toFixed(0) : String(rounded)}`;
  }
  return `$${Math.round(usd)}`;
}

/**
 * What a chat has cost so far, as the phone's header totals it: every version of every message,
 * each priced on the phone; one it could not price makes the total a floor ("~"). Null when nothing
 * could be priced.
 */
export function chatCost(conversation: ConversationDto | null): CostDto | null {
  if (!conversation) return null;
  let usd = 0;
  let priced = false;
  let estimated = false;
  for (const node of conversation.messages) {
    for (const message of node.messages) {
      if (!message.usage) continue;
      if (!message.cost) {
        estimated = true;
        continue;
      }
      usd += message.cost.usd;
      priced = true;
      estimated = estimated || message.cost.estimated;
    }
  }
  return priced ? { usd, estimated } : null;
}

/** A cost as the phone labels it: "~" when worked out from list prices rather than reported. */
export function formatCost(cost: { usd: number; estimated: boolean }): string {
  return `${cost.estimated ? "~" : ""}${formatUsd(cost.usd)}`;
}

function firstOf<T extends UIMessageAnnotation["type"]>(
  annotations: UIMessageAnnotation[] | undefined,
  type: T,
): Extract<UIMessageAnnotation, { type: T }> | undefined {
  return annotations?.find(
    (annotation): annotation is Extract<UIMessageAnnotation, { type: T }> => annotation.type === type,
  );
}

function allOf<T extends UIMessageAnnotation["type"]>(
  annotations: UIMessageAnnotation[] | undefined,
  type: T,
): Extract<UIMessageAnnotation, { type: T }>[] {
  return (annotations ?? []).filter(
    (annotation): annotation is Extract<UIMessageAnnotation, { type: T }> => annotation.type === type,
  );
}

function CollapsibleCard({
  icon,
  title,
  defaultOpen,
  children,
  kind,
}: {
  icon: React.ReactNode;
  title: string;
  defaultOpen: boolean;
  children: React.ReactNode;
  kind: string;
}) {
  const [open, setOpen] = React.useState(defaultOpen);
  return (
    <div data-card={kind} className="w-full rounded-lg bg-muted/40 px-3 py-2 text-xs">
      <button
        type="button"
        aria-expanded={open}
        className="flex w-full items-center gap-2 text-left text-muted-foreground"
        onClick={() => setOpen((value) => !value)}
      >
        {icon}
        <span className="min-w-0 flex-1 truncate">{title}</span>
        <ChevronDown className={cn("size-3.5 shrink-0 transition-transform", open && "rotate-180")} />
      </button>
      {open ? <div className="mt-2">{children}</div> : null}
    </div>
  );
}

const PLAN_GLYPH: Record<string, string> = { done: "✓", running: "●", failed: "✕" };

/** The plan drafted before a task-shaped turn: collapsed, with how far it got once it reports. */
export function PlanCard({ plan }: { plan: PlanAnnotation }) {
  if (plan.steps.length === 0) return null;
  const statuses = plan.statuses ?? [];
  const done = statuses.filter((status) => status === "done").length;
  const progress = statuses.some((status) => status !== "pending")
    ? ` · ${done}/${plan.steps.length}`
    : "";
  const title = `Plan · ${plan.steps.length} ${plan.steps.length === 1 ? "step" : "steps"}${progress}`;
  return (
    <CollapsibleCard kind="plan" icon={<ListTodo className="size-3.5" />} title={title} defaultOpen={false}>
      <ol className="space-y-1">
        {plan.steps.map((step, index) => {
          const status = statuses[index] ?? "";
          return (
            <li key={`${index}-${step}`} data-status={status || undefined} className="flex gap-1.5">
              <span
                className={cn(
                  "shrink-0",
                  status === "running" && "text-primary",
                  status === "failed" && "text-destructive",
                )}
              >
                {PLAN_GLYPH[status] ?? "○"}
              </span>
              <span className={status === "pending" ? "text-muted-foreground" : "text-foreground"}>
                {index + 1}. {step}
              </span>
            </li>
          );
        })}
      </ol>
    </CollapsibleCard>
  );
}

/** The reflection on a force-ended turn; a give-up opens at once so the reason shows. */
export function ReflectionCard({ reflection }: { reflection: ReflectionAnnotation }) {
  return (
    <CollapsibleCard
      kind="reflection"
      icon={<Lightbulb className="size-3.5" />}
      title={reflection.gaveUp ? "Reflection · stopped" : "Reflection · new approach"}
      defaultOpen={reflection.gaveUp}
    >
      <p className="whitespace-pre-wrap text-foreground">{reflection.note}</p>
    </CollapsibleCard>
  );
}

/** "N memories used": the memories this turn's prompt carried; with [onOpen] a tap lists them. */
export function MemoryChip({
  memories,
  onOpen,
}: {
  memories: RecalledMemoryAnnotation[];
  onOpen?: () => void;
}) {
  const count = memories.reduce((sum, memory) => sum + memory.count, 0);
  if (count <= 0) return null;
  const className =
    "inline-flex items-center gap-1 rounded-full border border-border bg-background px-2 py-1 text-xs text-muted-foreground";
  const label = (
    <>
      <Brain className="size-3" />
      {count === 1 ? "1 memory used" : `${count} memories used`}
    </>
  );
  if (onOpen) {
    return (
      <button
        type="button"
        data-chip="memories"
        className={cn(className, "transition-colors hover:border-primary/40 hover:text-foreground")}
        onClick={onOpen}
      >
        {label}
      </button>
    );
  }
  return (
    <span data-chip="memories" className={className}>
      {label}
    </span>
  );
}

/** The notes he sent while this reply was written, as he wrote them. */
export function SteerNotes({ notes }: { notes: SteerAnnotation[] }) {
  if (notes.length === 0) return null;
  return (
    <div className="flex w-full flex-col items-end gap-2">
      {notes.map((note, index) => (
        <div key={`${note.atMs ?? 0}-${index}`} data-steer-note className="flex max-w-[85%] flex-col items-end">
          <span className="text-[11px] text-muted-foreground">You, while it worked</span>
          <span className="mt-0.5 whitespace-pre-wrap rounded-2xl bg-muted px-3 py-2 text-sm">{note.text}</span>
        </div>
      ))}
    </div>
  );
}

/** The message's translation, under it and folded away like the phone's. */
export function TranslationBlock({ translation }: { translation: string }) {
  if (!translation.trim()) return null;
  return (
    <CollapsibleCard kind="translation" icon={<Languages className="size-3.5" />} title="Translation" defaultOpen>
      <div className="text-sm text-foreground">
        <Markdown content={translation} />
      </div>
    </CollapsibleCard>
  );
}

/** The marker under a reply the app ended early. */
export function StopMarker({ reason }: { reason: string }) {
  return (
    <p data-stop-reason={reason} className="text-[11px] text-muted-foreground">
      {stopReasonLabel(reason)}
    </p>
  );
}

/** The annotations a reply shows as cards and chips, picked out once. */
export function messageExtras(annotations: UIMessageAnnotation[] | undefined) {
  return {
    plan: firstOf(annotations, "plan"),
    reflection: firstOf(annotations, "reflection"),
    memories: allOf(annotations, "recalled_memory"),
    steers: allOf(annotations, "steer"),
  };
}
