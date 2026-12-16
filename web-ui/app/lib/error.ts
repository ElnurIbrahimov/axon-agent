import { toast } from "sonner";

import { ApiError } from "~/services/api";

export function extractErrorMessage(error: unknown, fallback: string): string {
  if (error instanceof Error) return error.message;
  if (typeof error === "string") return error;
  return fallback;
}

/**
 * The phone answers some refusals with a bare code (409 `{"error":"approve_in_app"}`); these are
 * the words a person reads instead.
 */
const PLAIN_CONFLICTS: Record<string, string> = {
  approve_in_app: "Approve this one in the app on your phone: it has to be read in full there.",
  not_pending: "This tool call is no longer waiting for an answer.",
  generation_in_progress: "A reply is still being written. Stop it first, then try again.",
  no_chat_grant: "This call can only be allowed once: the app offers no standing grant for it.",
};

/**
 * What to tell the user about a failed action, or null when there is nothing to say (they
 * cancelled the phone approval themselves).
 */
export function describeError(error: unknown, fallback: string): string | null {
  if (error instanceof ApiError) {
    if (error.cancelled) return null;
    if (error.code === 409 && PLAIN_CONFLICTS[error.message]) return PLAIN_CONFLICTS[error.message];
  }
  const message = extractErrorMessage(error, fallback).trim();
  return message.length > 0 ? message : fallback;
}

/** Shows a failed action as a toast (nothing for a cancel). */
export function toastError(error: unknown, fallback: string): void {
  const message = describeError(error, fallback);
  if (message !== null) toast.error(message);
}
