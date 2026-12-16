import * as React from "react";

import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { toConversationSummaryUpdate } from "~/hooks/use-conversation-list";
import api, { sse } from "~/services/api";
import { useAppStore } from "~/stores";
import type {
  ConversationDto,
  ConversationErrorEventDto,
  ConversationNodeUpdateEventDto,
  ConversationSnapshotEventDto,
  MessageNodeDto,
} from "~/types";

type ConversationStreamEvent =
  | ConversationSnapshotEventDto
  | ConversationNodeUpdateEventDto
  | ConversationErrorEventDto;

export interface SelectedNodeMessage {
  node: MessageNodeDto;
  message: MessageNodeDto["messages"][number];
}

export type ConversationSummaryUpdater = (
  update: ReturnType<typeof toConversationSummaryUpdate>,
) => void;

/**
 * How the live stream of the open conversation is doing: `live`, `reconnecting` (a drop, retried
 * with backoff), `lost` (it gave up or the phone closed it; the view no longer updates until
 * Retry) or `signed_out` (the phone no longer accepts this browser's sign-in).
 */
export type StreamStatus = "live" | "reconnecting" | "lost" | "signed_out";

/**
 * The conversation view's stream retry: 6 attempts, 500 ms doubling to 8 s. The phone sends a
 * heartbeat every second, so 5 s without a byte means the connection is dead.
 */
export const CONVERSATION_STREAM_RETRY = {
  maxAttempts: 6,
  baseDelayMs: 500,
  maxDelayMs: 8_000,
  idleTimeoutMs: 5_000,
};

/**
 * Applies one `node_update` event: the node is replaced by id (or by index), or appended when it
 * is the next one. An event for another conversation, or one that would leave a gap, changes
 * nothing (the same object comes back).
 */
export function applyNodeUpdate(
  conversation: ConversationDto,
  event: ConversationNodeUpdateEventDto,
): ConversationDto {
  if (conversation.id !== event.conversationId) {
    return conversation;
  }

  const nextNodes = [...conversation.messages];
  const indexById = nextNodes.findIndex((node) => node.id === event.nodeId);
  const targetIndex = indexById >= 0 ? indexById : event.nodeIndex;

  if (targetIndex < 0) {
    return conversation;
  }

  if (targetIndex < nextNodes.length) {
    nextNodes[targetIndex] = event.node;
  } else if (targetIndex === nextNodes.length) {
    nextNodes.push(event.node);
  } else {
    return conversation;
  }

  return {
    ...conversation,
    messages: nextNodes,
    updateAt: event.updateAt,
    isGenerating: event.isGenerating,
  };
}

/**
 * The messages the chat shows, one per node (its selected version). What the phone hides (a
 * message the app wrote to drive a run) stays out: the server marks it with the phone's own rule.
 */
export function visibleNodeMessages(nodes: MessageNodeDto[]): SelectedNodeMessage[] {
  return nodes
    .map((node) => ({ node, message: node.messages[node.selectIndex] ?? node.messages[0] }))
    .filter(({ message }) => message !== undefined && !message.hiddenInChat);
}

export function useConversationDetail(
  activeId: string | null,
  updateSummary: ConversationSummaryUpdater,
) {
  const { t } = useTranslation("page");
  const [detail, setDetail] = React.useState<ConversationDto | null>(null);
  const [detailLoading, setDetailLoading] = React.useState(false);
  const [detailError, setDetailError] = React.useState<string | null>(null);
  const [streamStatus, setStreamStatus] = React.useState<StreamStatus>("live");
  const [streamKey, setStreamKey] = React.useState(0);
  // The chat a stream snapshot has already arrived for. The detail GET can answer later than the
  // snapshot, with older content: it must not overwrite the stream's newer state.
  const snapshotFor = React.useRef<string | null>(null);

  const resetDetail = React.useCallback(() => {
    setDetail(null);
    setDetailError(null);
    setDetailLoading(false);
  }, []);

  const retryStream = React.useCallback(() => {
    setStreamKey((key) => key + 1);
  }, []);

  React.useEffect(() => {
    if (!activeId) {
      resetDetail();
      return;
    }

    let mounted = true;
    setDetailLoading(true);
    setDetailError(null);

    api
      .get<ConversationDto>(`conversations/${activeId}`)
      .then((data) => {
        if (!mounted || snapshotFor.current === activeId) return;
        setDetail(data);
        updateSummary(toConversationSummaryUpdate(data));
      })
      .catch((err: Error) => {
        if (!mounted || snapshotFor.current === activeId) return;
        setDetailError(err.message || t("conversations.errors.load_detail_failed"));
        setDetail(null);
      })
      .finally(() => {
        if (!mounted) return;
        setDetailLoading(false);
      });

    return () => {
      mounted = false;
    };
  }, [activeId, resetDetail, t, updateSummary]);

  React.useEffect(() => {
    if (!activeId) return;

    let mounted = true;
    const abortController = new AbortController();
    let signedOut = false;
    setStreamStatus("live");
    snapshotFor.current = null;

    void sse<ConversationStreamEvent>(
      `conversations/${activeId}/stream`,
      {
        onOpen: () => {
          if (!mounted) return;
          setStreamStatus("live");
        },
        onMessage: ({ event, data }) => {
          if (!mounted) return;

          if (event === "error" && data.type === "error") {
            toast.error(data.message);
            return;
          }

          if (event === "snapshot" && data.type === "snapshot") {
            snapshotFor.current = activeId;
            useAppStore.getState().setClockOffset(data.serverTime);
            setDetail(data.conversation);
            updateSummary(toConversationSummaryUpdate(data.conversation));
            setDetailError(null);
            setDetailLoading(false);
            return;
          }

          if (event !== "node_update" || data.type !== "node_update") return;

          useAppStore.getState().setClockOffset(data.serverTime);
          setDetail((prev) => {
            if (!prev) return prev;
            const next = applyNodeUpdate(prev, data);
            if (next === prev) return prev;
            if (prev.isGenerating !== next.isGenerating) {
              updateSummary(toConversationSummaryUpdate(next));
            }
            return next;
          });
          setDetailError(null);
          setDetailLoading(false);
        },
        onError: (streamError) => {
          if (!mounted) return;
          if (streamError.code === 401) {
            signedOut = true;
            return;
          }
          console.error("Conversation detail SSE error:", streamError);
        },
        onReconnect: () => {
          if (!mounted) return;
          setStreamStatus("reconnecting");
        },
        onClose: () => {
          // Ours (leaving the chat) or the stream ended: retries ran out, a 401, or the phone
          // closed it. Either way this view stops updating, and says so.
          if (!mounted || abortController.signal.aborted) return;
          setStreamStatus(signedOut ? "signed_out" : "lost");
        },
      },
      { signal: abortController.signal },
      CONVERSATION_STREAM_RETRY,
    );

    return () => {
      mounted = false;
      abortController.abort();
    };
  }, [activeId, streamKey, updateSummary]);

  const selectedNodeMessages = React.useMemo<SelectedNodeMessage[]>(
    () => (detail ? visibleNodeMessages(detail.messages) : []),
    [detail],
  );

  return {
    detail,
    detailLoading,
    detailError,
    selectedNodeMessages,
    resetDetail,
    streamStatus,
    retryStream,
  };
}
