import * as React from "react";

import api from "~/services/api";
import type { ToolApprovalHandler } from "~/types";

/**
 * The open chat's actions that only ask the phone: answer a tool waiting for approval (with the
 * standing grant its card offers, which the phone confirms), star a message, and take back or
 * resume what waits in the queue. Each rejects with the server's error for the caller to show.
 */
export function useConversationActions(activeId: string | null) {
  const handleToolApproval = React.useCallback<ToolApprovalHandler>(
    async (toolCallId, approved, reason, answer, scope, toolName) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/tool-approval`, {
        toolCallId,
        approved,
        reason,
        ...(answer != null ? { answer } : {}),
        // "Allow in this chat": the phone confirms the standing grant.
        ...(scope ? { scope, toolName } : {}),
      });
    },
    [activeId],
  );

  const handleToggleFavorite = React.useCallback(
    async (nodeId: string, favorite: boolean) => {
      if (!activeId) return;
      await api.post<{ status: string }>(`conversations/${activeId}/nodes/${nodeId}/favorite`, {
        favorite,
      });
    },
    [activeId],
  );

  const handleRemoveQueued = React.useCallback(
    async (queuedId: string) => {
      if (!activeId) return;
      await api.delete<{ status: string }>(`conversations/${activeId}/queue/${queuedId}`);
    },
    [activeId],
  );

  const handleResumeQueue = React.useCallback(async () => {
    if (!activeId) return;
    await api.post<{ status: string }>(`conversations/${activeId}/queue/resume`);
  }, [activeId]);

  return { handleToolApproval, handleToggleFavorite, handleRemoveQueued, handleResumeQueue };
}
