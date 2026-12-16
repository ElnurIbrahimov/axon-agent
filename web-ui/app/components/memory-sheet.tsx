import * as React from "react";

import { Pin } from "lucide-react";

import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { describeError } from "~/lib/error";
import api from "~/services/api";

/** One memory a reply's prompt carried (ConversationExtras.kt RecalledMemoryDto). */
export interface RecalledMemoryDto {
  id: number;
  content: string;
  pinned: boolean;
}

/** Opens the memories sheet for a message of the open chat; null where there is no open chat. */
export const MemorySheetContext = React.createContext<((messageId: string) => void) | null>(null);

export function useOpenMemories() {
  return React.useContext(MemorySheetContext);
}

/**
 * The memories a reply used, as the phone's memory chip opens them (MemoryRecallSheet.kt): what
 * its prompt carried from memory. Read here; edited, pinned and forgotten in the app.
 */
export function MemorySheet({
  conversationId,
  messageId,
  onClose,
}: {
  conversationId: string;
  messageId: string;
  onClose: () => void;
}) {
  const [memories, setMemories] = React.useState<RecalledMemoryDto[] | null>(null);
  const [error, setError] = React.useState<string | null>(null);

  React.useEffect(() => {
    let active = true;
    setMemories(null);
    setError(null);
    api
      .get<RecalledMemoryDto[]>(`conversations/${conversationId}/messages/${messageId}/memories`)
      .then((loaded) => {
        if (active) setMemories(loaded);
      })
      .catch((loadError: unknown) => {
        if (active) setError(describeError(loadError, "Could not load the memories."));
      });
    return () => {
      active = false;
    };
  }, [conversationId, messageId]);

  return (
    <Dialog open onOpenChange={(open) => !open && onClose()}>
      <DialogContent className="max-w-md" data-memory-sheet>
        <DialogHeader>
          <DialogTitle>Memories used</DialogTitle>
          <DialogDescription>
            What this reply's prompt carried from memory. Edit or forget them in the app.
          </DialogDescription>
        </DialogHeader>
        <div className="max-h-80 space-y-2 overflow-y-auto">
          {error ? <p className="text-sm text-destructive">{error}</p> : null}
          {!error && memories === null ? (
            <p className="text-sm text-muted-foreground">Loading…</p>
          ) : null}
          {memories?.length === 0 ? (
            <p className="text-sm text-muted-foreground">
              These memories are no longer on the phone.
            </p>
          ) : null}
          {memories?.map((memory) => (
            <div
              key={memory.id}
              data-memory-row
              className="flex items-start gap-2 rounded-md border px-3 py-2 text-sm"
            >
              <span className="min-w-0 flex-1 whitespace-pre-wrap">{memory.content}</span>
              {memory.pinned ? (
                <Pin className="mt-0.5 size-3.5 shrink-0 text-muted-foreground" aria-label="Pinned" />
              ) : null}
            </div>
          ))}
        </div>
      </DialogContent>
    </Dialog>
  );
}
