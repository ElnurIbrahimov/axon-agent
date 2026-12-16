import * as React from "react";

import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "~/components/ui/dialog";
import { Input } from "~/components/ui/input";

// The page's own confirm and prompt dialogs. window.confirm / window.prompt block the page, look
// like a browser warning, and are ignored or broken in an installed iOS web app; these are drawn by
// the page and answer through a promise. <AppDialogs /> (mounted once, in root) shows them in turn.

interface ConfirmOptions {
  title: string;
  description?: string;
  confirmLabel?: string;
  cancelLabel?: string;
  /** Draws the confirm button in red (a delete). */
  destructive?: boolean;
}

interface PromptOptions {
  title: string;
  description?: string;
  /** The text field's label (also its accessible name). */
  label?: string;
  defaultValue?: string;
  confirmLabel?: string;
  cancelLabel?: string;
}

type DialogRequest =
  | ({ kind: "confirm"; resolve: (confirmed: boolean) => void } & ConfirmOptions)
  | ({ kind: "prompt"; resolve: (value: string | null) => void } & PromptOptions);

const queue: DialogRequest[] = [];
const listeners = new Set<() => void>();
let hosts = 0;

function notify() {
  for (const listener of listeners) listener();
}

function enqueue(request: DialogRequest) {
  if (hosts === 0) {
    // Nothing can show it: answer "no" rather than leave the caller waiting forever.
    console.warn("No <AppDialogs /> is mounted; the dialog was dismissed:", request.title);
    if (request.kind === "confirm") request.resolve(false);
    else request.resolve(null);
    return;
  }
  queue.push(request);
  notify();
}

/** Asks [options.title]; true when the confirm button was pressed. */
export function confirmAction(options: ConfirmOptions): Promise<boolean> {
  return new Promise((resolve) => enqueue({ kind: "confirm", resolve, ...options }));
}

/** Asks for a line of text; the trimmed text when confirmed, null when cancelled. */
export function promptText(options: PromptOptions): Promise<string | null> {
  return new Promise((resolve) => enqueue({ kind: "prompt", resolve, ...options }));
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function currentRequest(): DialogRequest | null {
  return queue[0] ?? null;
}

function answer(value: boolean | string | null) {
  const request = queue.shift();
  if (!request) return;
  if (request.kind === "confirm") request.resolve(value === true);
  else request.resolve(typeof value === "string" ? value : null);
  notify();
}

export function AppDialogs() {
  const request = React.useSyncExternalStore(subscribe, currentRequest, () => null);
  const [text, setText] = React.useState("");

  React.useEffect(() => {
    hosts += 1;
    // Requests made before this host mounted would otherwise wait unseen.
    notify();
    return () => {
      hosts -= 1;
    };
  }, []);

  React.useEffect(() => {
    if (request?.kind === "prompt") setText(request.defaultValue ?? "");
  }, [request]);

  if (!request) return null;

  const cancelLabel = request.cancelLabel ?? "Cancel";
  const submit = () => {
    if (request.kind === "confirm") {
      answer(true);
      return;
    }
    answer(text.trim());
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) answer(request.kind === "confirm" ? false : null);
      }}
    >
      <DialogContent
        className="max-w-sm"
        showCloseButton={false}
        data-app-dialog={request.kind}
        // Most asks are one line, their title: no separate description to read out.
        {...(request.description ? {} : { "aria-describedby": undefined })}
      >
        <form
          className="grid gap-4"
          onSubmit={(event) => {
            event.preventDefault();
            submit();
          }}
        >
          <DialogHeader>
            <DialogTitle>{request.title}</DialogTitle>
            {request.description ? (
              <DialogDescription>{request.description}</DialogDescription>
            ) : null}
          </DialogHeader>
          {request.kind === "prompt" ? (
            <Input
              autoFocus
              aria-label={request.label ?? request.title}
              placeholder={request.label}
              value={text}
              onChange={(event) => setText(event.target.value)}
            />
          ) : null}
          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              onClick={() => answer(request.kind === "confirm" ? false : null)}
            >
              {cancelLabel}
            </Button>
            <Button
              type="submit"
              autoFocus={request.kind === "confirm"}
              variant={request.kind === "confirm" && request.destructive ? "destructive" : "default"}
              disabled={request.kind === "prompt" && text.trim().length === 0}
            >
              {request.confirmLabel ?? "OK"}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
