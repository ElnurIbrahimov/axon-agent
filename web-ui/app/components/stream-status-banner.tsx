import * as React from "react";

import { Loader2, LogIn, WifiOff } from "lucide-react";

import { Button } from "~/components/ui/button";
import type { StreamStatus } from "~/hooks/use-conversation-detail";
import { getEventsStatus, onEventsStatus, type EventsStatus } from "~/services/events";

/**
 * Says when the page is not live: a dropped stream used to leave it looking current while nothing
 * updated.
 */
export function StreamStatusBanner({
  status,
  onRetry,
}: {
  status: StreamStatus;
  onRetry?: () => void;
}) {
  if (status === "live") return null;

  if (status === "reconnecting") {
    return (
      <div
        role="status"
        className="flex items-center justify-center gap-2 border-b bg-muted/60 px-4 py-1.5 text-xs text-muted-foreground"
      >
        <Loader2 className="size-3.5 animate-spin" />
        <span>Reconnecting…</span>
      </div>
    );
  }

  if (status === "signed_out") {
    return (
      <div
        role="alert"
        className="flex items-center justify-center gap-2 border-b bg-destructive/10 px-4 py-1.5 text-xs text-destructive"
      >
        <LogIn className="size-3.5" />
        <span>Signed out. Sign in again to keep this page updating.</span>
      </div>
    );
  }

  return (
    <div
      role="alert"
      className="flex items-center justify-center gap-2 border-b bg-destructive/10 px-4 py-1.5 text-xs text-destructive"
    >
      <WifiOff className="size-3.5" />
      <span>Lost the connection to the phone. This chat is not updating.</span>
      {onRetry ? (
        <Button type="button" size="xs" variant="outline" onClick={onRetry}>
          Retry
        </Button>
      ) : null}
    </div>
  );
}

export function useEventsStatus(): EventsStatus {
  return React.useSyncExternalStore(onEventsStatus, getEventsStatus, () => "live");
}

/** The worst of the open chat's stream and the shared events stream. */
export function combineStreamStatus(chat: StreamStatus, events: EventsStatus): StreamStatus {
  if (chat === "signed_out" || events === "signed_out") return "signed_out";
  if (chat === "lost") return "lost";
  if (chat === "reconnecting" || events === "reconnecting") return "reconnecting";
  return "live";
}

/**
 * One bar for both streams: the open chat's (when a chat is open) and `/api/events`, which keeps
 * the sidebar, folders and settings current on every page.
 */
export function ConnectionStatusBar({
  chatStatus,
  onRetry,
}: {
  chatStatus: StreamStatus;
  onRetry: () => void;
}) {
  const eventsStatus = useEventsStatus();
  return <StreamStatusBanner status={combineStreamStatus(chatStatus, eventsStatus)} onRetry={onRetry} />;
}
