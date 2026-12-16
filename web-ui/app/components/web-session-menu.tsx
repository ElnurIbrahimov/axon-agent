import * as React from "react";

import dayjs from "dayjs";
import { LogOut } from "lucide-react";
import { toast } from "sonner";

import { confirmAction } from "~/components/app-dialogs";
import { Badge } from "~/components/ui/badge";
import { Button } from "~/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "~/components/ui/dialog";
import { describeError, toastError } from "~/lib/error";
import { noticeAfterReload } from "~/lib/reload-notice";
import api, { revokeWebSession, signOutWebSession, type WebSessionInfo } from "~/services/api";

function reloadPage() {
  window.location.reload();
}

function formatTime(millis: number): string {
  return dayjs(millis).format("MMM D, HH:mm");
}

/**
 * Sign-out and devices. "Sign out" ends only this browser's session; "Sign out everywhere" ends
 * every browser's (and is asked twice); the list shows the browsers signed in to the phone and
 * signs one of them out.
 */
export function WebSessionMenu({ onSignedOut = reloadPage }: { onSignedOut?: () => void }) {
  const [open, setOpen] = React.useState(false);
  const [sessions, setSessions] = React.useState<WebSessionInfo[] | null>(null);
  const [loadError, setLoadError] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState<string | null>(null);

  const loadSessions = React.useCallback(async () => {
    setLoadError(null);
    try {
      setSessions(await api.get<WebSessionInfo[]>("auth/sessions"));
    } catch (error) {
      setLoadError(describeError(error, "Could not load the signed-in browsers."));
    }
  }, []);

  React.useEffect(() => {
    if (open) void loadSessions();
  }, [loadSessions, open]);

  const handleSignOut = React.useCallback(async () => {
    setBusy("sign-out");
    const outcome = await signOutWebSession();
    // Said on the page that loads next: the reload took a toast shown now with it.
    if (outcome === "ended") {
      noticeAfterReload({ kind: "success", title: "Signed out of this browser" });
    } else if (outcome === "not_ended") {
      // A sign-in from before per-browser sessions: the phone cannot end it on its own.
      noticeAfterReload({
        kind: "warning",
        title: "Signed out here, but the phone could not end this sign-in",
        description:
          "It is older than per-browser sign-out and stays valid until it expires (within a day). Sign in and use Sign out everywhere to end it now.",
      });
    } else {
      noticeAfterReload({
        kind: "error",
        title: "Could not reach the phone; this browser is signed out locally",
      });
    }
    onSignedOut();
  }, [onSignedOut]);

  const handleSignOutEverywhere = React.useCallback(async () => {
    const confirmed = await confirmAction({
      title: "Sign out every browser, this one included?",
      description: "Every browser signed in to the phone has to sign in again.",
      confirmLabel: "Sign out everywhere",
      destructive: true,
    });
    if (!confirmed) return;
    setBusy("everywhere");
    // Rotates the phone's token salt and expires the cookie: every browser has to sign in again.
    const revoked = await revokeWebSession();
    noticeAfterReload(
      revoked
        ? { kind: "success", title: "Signed out everywhere" }
        : {
            kind: "error",
            title: "Could not revoke the server sessions; this browser is signed out locally",
          },
    );
    onSignedOut();
  }, [onSignedOut]);

  const handleRevoke = React.useCallback(
    async (session: WebSessionInfo) => {
      setBusy(session.id);
      try {
        await api.post<{ status: string }>(
          `auth/sessions/${encodeURIComponent(session.id)}/revoke`,
        );
        toast.success(`Signed out ${session.name}`);
        await loadSessions();
      } catch (error) {
        toastError(error, "Could not sign that browser out.");
      } finally {
        setBusy(null);
      }
    },
    [loadSessions],
  );

  return (
    <Dialog open={open} onOpenChange={setOpen}>
      <DialogTrigger asChild>
        <Button
          variant="outline"
          size="icon-sm"
          className="text-foreground"
          type="button"
          aria-label="Sign out and devices"
          title="Sign out and devices"
        >
          <LogOut className="size-4" />
        </Button>
      </DialogTrigger>
      <DialogContent className="max-w-md">
        <DialogHeader>
          <DialogTitle>Devices</DialogTitle>
          <DialogDescription>
            Browsers signed in to this phone. Signing one out ends its session at once.
          </DialogDescription>
        </DialogHeader>

        <div className="max-h-72 space-y-2 overflow-y-auto">
          {loadError ? <p className="text-sm text-destructive">{loadError}</p> : null}
          {!loadError && sessions === null ? (
            <p className="text-sm text-muted-foreground">Loading…</p>
          ) : null}
          {sessions?.length === 0 ? (
            <p className="text-sm text-muted-foreground">No signed-in browsers.</p>
          ) : null}
          {sessions?.map((session) => (
            <div
              key={session.id}
              data-testid="web-session-row"
              className="flex items-center gap-3 rounded-md border px-3 py-2"
            >
              <div className="min-w-0 flex-1">
                <div className="flex items-center gap-2">
                  <span className="truncate text-sm font-medium">{session.name}</span>
                  {session.current ? <Badge variant="secondary">This browser</Badge> : null}
                </div>
                <div className="text-xs text-muted-foreground">
                  Signed in {formatTime(session.createdAt)} · last seen{" "}
                  {formatTime(session.lastSeenAt)}
                </div>
              </div>
              {session.current ? null : (
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={busy !== null}
                  onClick={() => void handleRevoke(session)}
                >
                  Sign out
                </Button>
              )}
            </div>
          ))}
        </div>

        <DialogFooter className="gap-2 sm:justify-between">
          <Button
            type="button"
            variant="outline"
            disabled={busy !== null}
            onClick={() => void handleSignOutEverywhere()}
          >
            Sign out everywhere
          </Button>
          <Button type="button" disabled={busy !== null} onClick={() => void handleSignOut()}>
            Sign out of this browser
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
