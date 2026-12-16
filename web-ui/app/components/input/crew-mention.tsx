import * as React from "react";

import { AtSign, EyeOff, Reply, X } from "lucide-react";

import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import {
  crewMember,
  insertMention,
  isCrewChat,
  isCurrentMember,
  memberName,
  mentionAt,
  mentionItems,
  type MentionItem,
} from "~/lib/crew";
import { toastError } from "~/lib/error";
import { cn } from "~/lib/utils";
import { useCrewActions } from "~/hooks/use-crew-actions";
import { useChatInputStore } from "~/stores";
import type { CrewDto } from "~/types";

// B8c W8: the composer's crew parts, as the phone's one `@` palette (a crew chat's members and
// @everyone; a 1:1 chat's crew, each with what it is good at) and its reply bar (reply, whisper,
// Hear X out).

/**
 * The `@` palette over the draft: [palette] to draw above the text box, [onKeyDown] (true when it
 * took the key: arrows move, Enter or Tab picks, Escape closes) and [track] for the caret.
 */
export function useCrewMention({
  crew,
  value,
  onValueChange,
  textareaRef,
}: {
  crew: CrewDto | null | undefined;
  value: string;
  onValueChange: (value: string) => void;
  textareaRef: React.RefObject<HTMLTextAreaElement | null>;
}) {
  const [caret, setCaret] = React.useState<number | null>(null);
  const [active, setActive] = React.useState(0);
  const [closedAt, setClosedAt] = React.useState<number | null>(null);

  const at = React.useMemo(
    () => (crew && caret !== null ? mentionAt(value, caret, crew.mentions.map((member) => member.name)) : null),
    [caret, crew, value],
  );
  const items = React.useMemo(
    () => (at && at.start !== closedAt ? mentionItems(crew, at.query) : []),
    [at, closedAt, crew],
  );

  React.useEffect(() => {
    setActive(0);
  }, [items.length, at?.query]);

  const track = React.useCallback((target: HTMLTextAreaElement) => {
    setCaret(target.selectionStart ?? target.value.length);
  }, []);

  const pick = React.useCallback(
    (item: MentionItem) => {
      if (!at || caret === null) return;
      const next = insertMention(value, at.start, caret, item);
      onValueChange(next.text);
      setCaret(next.caret);
      const textarea = textareaRef.current;
      if (textarea) {
        requestAnimationFrame(() => {
          textarea.focus();
          textarea.setSelectionRange(next.caret, next.caret);
        });
      }
    },
    [at, caret, onValueChange, textareaRef, value],
  );

  const onKeyDown = React.useCallback(
    (event: React.KeyboardEvent<HTMLTextAreaElement>): boolean => {
      if (items.length === 0 || event.nativeEvent.isComposing) return false;
      if (event.key === "ArrowDown" || event.key === "ArrowUp") {
        event.preventDefault();
        const step = event.key === "ArrowDown" ? 1 : -1;
        setActive((index) => (index + step + items.length) % items.length);
        return true;
      }
      if (event.key === "Enter" || event.key === "Tab") {
        event.preventDefault();
        pick(items[Math.min(active, items.length - 1)]);
        return true;
      }
      if (event.key === "Escape") {
        event.preventDefault();
        setClosedAt(at?.start ?? null);
        return true;
      }
      return false;
    },
    [active, at, items, pick],
  );

  const palette =
    items.length > 0 ? (
      <div role="listbox" aria-label="Mention a crew member" data-crew-mentions className="flex flex-col rounded-xl border bg-popover p-1 text-sm shadow-sm">
        {items.map((item, index) => (
          <button
            key={item.insertText}
            type="button"
            role="option"
            aria-selected={index === active}
            className={cn(
              "flex items-center gap-2 rounded-lg px-2 py-1.5 text-left",
              index === active ? "bg-muted" : "hover:bg-muted/60",
            )}
            onMouseDown={(event) => {
              // Keep the caret in the text box.
              event.preventDefault();
            }}
            onClick={() => pick(item)}
          >
            <AtSign className="size-3.5 shrink-0 text-muted-foreground" />
            <span className="font-medium">{item.memberId ? item.label : item.label.replace(/^@/, "")}</span>
            {item.detail ? <span className="truncate text-xs text-muted-foreground">{item.detail}</span> : null}
          </button>
        ))}
      </div>
    ) : null;

  return { palette, onKeyDown, track };
}

/**
 * A crew chat: "To…" one member, as the phone's reply bar does. "Reply to Rex" and "Whisper to Rex"
 * hold until the message is sent (the chip says which; x takes it back); "Hear Rex out" is sent at
 * once, as the phone's action is.
 */
export function CrewToRow({ crew, draftKey, disabled }: { crew: CrewDto | null | undefined; draftKey: string; disabled?: boolean }) {
  const crewTo = useChatInputStore((state) => state.drafts[draftKey]?.crewTo);
  const setCrewTo = useChatInputStore((state) => state.setDraftCrewTo);
  const actions = useCrewActions(isCrewChat(crew) ? draftKey : null);
  // A member who has left the chat since is no target any more: the send would be refused.
  const stale = Boolean(crewTo) && isCrewChat(crew) && !isCurrentMember(crew, crewTo?.memberId);
  React.useEffect(() => {
    if (stale) setCrewTo(draftKey, null);
  }, [draftKey, setCrewTo, stale]);
  if (!isCrewChat(crew)) return null;
  const target = stale ? null : crewMember(crew, crewTo?.memberId);
  const members = crew.members.filter((member) => !member.gone && member.name.trim());
  if (target && crewTo) {
    return (
      <div className="flex px-2">
        <span data-crew-to className="inline-flex items-center gap-1 rounded-full border border-primary/30 bg-primary/5 px-2 py-0.5 text-xs text-primary">
          {crewTo.whisper ? <EyeOff className="size-3" /> : <Reply className="size-3" />}
          {crewTo.whisper ? `Whisper to ${memberName(target)}` : `Replying to ${memberName(target)}`}
          <button
            type="button"
            aria-label="To everyone"
            className="rounded p-0.5 hover:bg-primary/10"
            onClick={() => setCrewTo(draftKey, null)}
          >
            <X className="size-3" />
          </button>
        </span>
      </div>
    );
  }
  return (
    <div className="flex px-2">
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <button
            type="button"
            disabled={disabled}
            className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-xs text-muted-foreground hover:bg-muted disabled:opacity-50"
          >
            <AtSign className="size-3" />
            To…
          </button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="start">
          {members.map((member) => (
            <React.Fragment key={member.id}>
              <DropdownMenuItem onSelect={() => setCrewTo(draftKey, { memberId: member.id, whisper: false })}>
                {`Reply to ${memberName(member)}`}
              </DropdownMenuItem>
              <DropdownMenuItem onSelect={() => setCrewTo(draftKey, { memberId: member.id, whisper: true })}>
                {`Whisper to ${memberName(member)}`}
              </DropdownMenuItem>
              <DropdownMenuItem
                onSelect={() => {
                  if (!actions) return;
                  actions.hearOut(member.id, memberName(member)).catch((error: unknown) => toastError(error, "Could not send it."));
                }}
              >
                {`Hear ${memberName(member)} out`}
              </DropdownMenuItem>
            </React.Fragment>
          ))}
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}
