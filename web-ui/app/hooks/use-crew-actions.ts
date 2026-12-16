import * as React from "react";

import { CARRY_ON, CREW_TASK_STARTER, goWithText, hearOutText, settleText } from "~/lib/crew";
import api from "~/services/api";
import { useChatInputStore } from "~/stores";

/**
 * The crew actions the phone's crew rows and task card take, for the open chat (RoomChatState.kt,
 * RoomChatHost.kt, TeamTask.kt): End task and a split card's answer ask the phone's own functions;
 * the rest send what the phone sends. Each rejects with the server's error for the caller to show.
 */
export interface CrewActions {
  /** The task card's End (ChatService.endTeamTask). */
  endTask: () => Promise<void>;
  /** The task card's Carry on: the words "Carry on". */
  carryOn: () => Promise<void>;
  /** "Go with Rex": the card closes on both sides, then "Let's go with this: …" goes to Rex. */
  goWith: (messageId: string, memberId: string, gist: string) => Promise<void>;
  /** "Let them settle it": the card closes, then the members of the split are asked to agree. */
  settle: (messageId: string, names: string[]) => Promise<void>;
  /** "Hear Vera out": Vera makes her case first, then each other member answers it. */
  hearOut: (memberId: string, name: string) => Promise<void>;
  /** "Run as crew task": the composer holds "Crew task: <goal>", as the phone arms it. */
  runAsTask: (goal: string) => void;
}

export function useCrewActions(conversationId: string | null): CrewActions | null {
  const setText = useChatInputStore((state) => state.setText);
  return React.useMemo(() => {
    if (!conversationId) return null;
    const base = `conversations/${conversationId}`;
    const send = async (text: string, extra: Record<string, unknown> = {}) => {
      await api.post<{ status: string }>(`${base}/messages`, { parts: [{ type: "text", text }], ...extra });
    };
    return {
      endTask: async () => {
        await api.post<{ status: string }>(`${base}/crew-task/end`);
      },
      carryOn: () => send(CARRY_ON),
      goWith: async (messageId, memberId, gist) => {
        await api.post<{ status: string }>(`${base}/split`, { messageId, decided: memberId });
        await send(goWithText(gist), { replyTo: memberId });
      },
      settle: async (messageId, names) => {
        await api.post<{ status: string }>(`${base}/split`, { messageId, decided: "settle" });
        await send(settleText(names));
      },
      hearOut: (memberId, name) => send(hearOutText(name), { replyTo: memberId, hearOut: true }),
      runAsTask: (goal) => setText(conversationId, `${CREW_TASK_STARTER}${goal}`),
    };
  }, [conversationId, setText]);
}
