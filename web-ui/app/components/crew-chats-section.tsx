import * as React from "react";

import { Users } from "lucide-react";

import {
  SidebarGroup,
  SidebarGroupLabel,
  SidebarMenu,
  SidebarMenuButton,
  SidebarMenuItem,
} from "~/components/ui/sidebar";
import api from "~/services/api";
import { EVENT_CREW_LIST_INVALIDATE, subscribeToEvent } from "~/services/events";
import type { ConversationListDto } from "~/types";

/** The phone's side panel folds its crew chats after this many. */
export const CREW_CHATS_FOLDED = 5;

/**
 * The crew chats, across assistants, as the phone's Crew section lists them (the same query on the
 * server: unfiled, no asides, no incognito or locked chats). Read again whenever one changes.
 */
export function useCrewChats(): ConversationListDto[] {
  const [chats, setChats] = React.useState<ConversationListDto[]>([]);
  const [token, setToken] = React.useState(0);

  React.useEffect(() => subscribeToEvent(EVENT_CREW_LIST_INVALIDATE, () => setToken((value) => value + 1)), []);

  React.useEffect(() => {
    let active = true;
    api
      .get<ConversationListDto[]>("conversations/crew")
      .then((items) => {
        if (active) setChats(items);
      })
      .catch((error: unknown) => {
        // The section stays as it was; the next change reads it again.
        console.warn("crew chats could not be read", error);
      });
    return () => {
      active = false;
    };
  }, [token]);

  return chats;
}

/** "Crew": the crew chats, folded after five ("Show all crew chats (n)"). Nothing when there are none. */
export function CrewChatsSection({
  activeId,
  onSelect,
}: {
  activeId: string | null;
  onSelect: (conversationId: string) => void;
}) {
  const chats = useCrewChats();
  const [showAll, setShowAll] = React.useState(false);
  if (chats.length === 0) return null;
  const shown = showAll ? chats : chats.slice(0, CREW_CHATS_FOLDED);
  return (
    <SidebarGroup data-crew-chats>
      <SidebarGroupLabel>Crew</SidebarGroupLabel>
      <SidebarMenu>
        {shown.map((chat) => (
          <SidebarMenuItem key={chat.id}>
            <SidebarMenuButton isActive={chat.id === activeId} onClick={() => onSelect(chat.id)}>
              <Users className="size-3.5 shrink-0 text-muted-foreground" aria-hidden />
              <span className="flex-1 truncate">{chat.title || "Crew chat"}</span>
              {chat.isGenerating ? (
                <span className="inline-block size-2 rounded-full bg-emerald-500" aria-label="Answering" title="Answering" />
              ) : null}
            </SidebarMenuButton>
          </SidebarMenuItem>
        ))}
        {chats.length > CREW_CHATS_FOLDED ? (
          <SidebarMenuItem>
            <SidebarMenuButton onClick={() => setShowAll((value) => !value)} className="text-xs text-muted-foreground">
              {showAll ? "Show fewer" : `Show all crew chats (${chats.length})`}
            </SidebarMenuButton>
          </SidebarMenuItem>
        ) : null}
      </SidebarMenu>
    </SidebarGroup>
  );
}
