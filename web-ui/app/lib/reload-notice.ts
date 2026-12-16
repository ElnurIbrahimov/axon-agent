import { toast } from "sonner";

// A sign-out reloads the page at once, which took its toast with it: the "could not end this
// sign-in" warning and "could not reach the phone" flashed for a moment at best. The notice is
// kept in this tab's sessionStorage and shown by the page that loads next.

const NOTICE_KEY = "rikkahub:notice-after-reload";

export interface ReloadNotice {
  kind: "success" | "warning" | "error";
  title: string;
  description?: string;
}

/** Keeps [notice] for the page this tab loads next (see showNoticeFromBeforeReload). */
export function noticeAfterReload(notice: ReloadNotice): void {
  if (typeof window === "undefined") return;
  try {
    window.sessionStorage.setItem(NOTICE_KEY, JSON.stringify(notice));
  } catch {
    // Storage refused: shown now instead, for as long as the page lasts.
    toast[notice.kind](notice.title, { description: notice.description });
  }
}

/** Shows (once) the notice the previous page of this tab left; call when the app starts. */
export function showNoticeFromBeforeReload(): void {
  if (typeof window === "undefined") return;
  let notice: ReloadNotice | null = null;
  try {
    const raw = window.sessionStorage.getItem(NOTICE_KEY);
    window.sessionStorage.removeItem(NOTICE_KEY);
    notice = raw ? (JSON.parse(raw) as ReloadNotice) : null;
  } catch {
    return;
  }
  if (!notice || !(notice.kind in toast)) return;
  // A warning or an error stays until it is read and closed.
  toast[notice.kind](notice.title, {
    description: notice.description,
    duration: notice.kind === "success" ? undefined : Number.POSITIVE_INFINITY,
    closeButton: notice.kind !== "success",
  });
}
