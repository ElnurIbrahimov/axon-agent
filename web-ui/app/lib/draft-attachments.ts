import { describeError } from "~/lib/error";
import api from "~/services/api";
import type { UIMessagePart } from "~/types";

/** The phone's file id an uploaded attachment carries, or null. */
export function getPartFileId(part: UIMessagePart): number | null {
  const value = part.metadata?.fileId;
  return typeof value === "number" ? value : null;
}

/**
 * Removes an attachment from the composer at once, then deletes its upload on the phone. The part
 * goes first: the delete can wait (for a tap on the phone, say), and a Send made meanwhile must not
 * carry a file that is about to go. A delete that fails only leaves an unused upload behind, which
 * Files → Clean removes later; [onError] gets the reason (a cancel reports nothing).
 */
export async function removeDraftAttachment({
  part,
  index,
  deleteUpload,
  removePart,
  onError,
  fallbackError,
}: {
  part: UIMessagePart;
  index: number;
  /** False for an attachment the message being edited already had: its file stays. */
  deleteUpload: boolean;
  removePart: (index: number, part: UIMessagePart) => Promise<void> | void;
  onError: (message: string) => void;
  fallbackError: string;
}): Promise<void> {
  await removePart(index, part);
  const fileId = getPartFileId(part);
  if (fileId == null || !deleteUpload) return;
  try {
    await api.delete<{ status: string }>(`files/${fileId}`);
  } catch (error) {
    const message = describeError(error, fallbackError);
    if (message !== null) onError(message);
  }
}
