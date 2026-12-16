import * as React from "react";

import { Button } from "~/components/ui/button";
import { toastError } from "~/lib/error";
import type { MessageQueueDto, QueuedMessageDto, UIMessagePart } from "~/types";

// The messages waiting to be sent after the running reply, as the phone's queue panel shows them
// (MessageQueuePanel.kt): a count, Resume when only Resume sends them, and Remove per message.

function partPreview(part: UIMessagePart): string {
  switch (part.type) {
    case "text":
      return part.text;
    case "image":
      return "[Image]";
    case "document":
      return "[File]";
    case "audio":
      return "[Audio]";
    case "video":
      return "[Video]";
    case "subagent_result":
      return `Helper's result: ${part.label.trim() || "Sub-agent"}`;
    default:
      return "";
  }
}

export function queuedPreview(message: QueuedMessageDto): string {
  return message.parts.map(partPreview).join(" ").trim();
}

export function queueHeading(queue: MessageQueueDto): string {
  const count = queue.messages.length;
  const kept = queue.messages.filter((message) => message.restored).length;
  if (queue.paused) return `Queue paused · ${count}`;
  if (kept > 0) {
    return kept === 1
      ? "1 message you queued before Axon closed is waiting — Resume sends it"
      : `${kept} messages you queued before Axon closed are waiting — Resume sends them`;
  }
  return `Queued · ${count}`;
}

export function QueuePanel({
  queue,
  onRemove,
  onResume,
}: {
  queue: MessageQueueDto;
  onRemove: (queuedId: string) => Promise<void> | void;
  onResume: () => Promise<void> | void;
}) {
  const [busy, setBusy] = React.useState(false);

  const run = React.useCallback(async (action: () => Promise<void> | void, failure: string) => {
    setBusy(true);
    try {
      await action();
    } catch (error) {
      toastError(error, failure);
    } finally {
      setBusy(false);
    }
  }, []);

  if (queue.messages.length === 0) return null;

  return (
    <div data-queue-panel className="rounded-xl border border-border/60 bg-background/70 px-3 py-1.5 text-xs">
      <div className="flex items-center gap-2">
        <span className="min-w-0 flex-1 py-1 text-muted-foreground">{queueHeading(queue)}</span>
        {queue.waitsForResume ? (
          <Button
            type="button"
            size="sm"
            variant="ghost"
            className="h-6 px-2 text-xs text-primary"
            disabled={busy}
            onClick={() => void run(onResume, "Could not resume the queue.")}
          >
            Resume sending
          </Button>
        ) : null}
      </div>
      <ol className="max-h-40 space-y-1 overflow-y-auto">
        {queue.messages.map((message, index) => (
          <li key={message.id} className="flex items-center gap-1">
            <span className="line-clamp-2 min-w-0 flex-1 break-words">
              {`${index + 1}. ${queuedPreview(message)}`}
            </span>
            <Button
              type="button"
              size="sm"
              variant="ghost"
              className="h-6 px-2 text-xs"
              disabled={busy || message.isEditing === true}
              aria-label={`Remove queued message ${index + 1}`}
              onClick={() => void run(() => onRemove(message.id), "Could not remove the queued message.")}
            >
              {message.isEditing ? "Editing" : "Remove"}
            </Button>
          </li>
        ))}
      </ol>
    </div>
  );
}
