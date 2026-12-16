import * as React from "react";

import { isCrewMember, pickableAssistants } from "~/lib/crew";
import { useSettingsStore } from "~/stores";
import type { AssistantProfile, Settings } from "~/types";

export interface UseCurrentAssistantResult {
  settings: Settings | null;
  assistants: AssistantProfile[];
  currentAssistantId: string | null;
  currentAssistant: AssistantProfile | null;
  /** Picks the assistant for this browser only; the phone keeps its own. */
  selectAssistant: (assistantId: string) => void;
}

/**
 * The assistant this browser works with: its own pick (kept in this browser), else the phone's
 * current one. A pick that no longer names an assistant, or names a crew member (a hidden
 * assistant), falls back to the phone's; when the phone's own is a crew member (he opened a crew
 * helper's chat there), the first assistant that is not one stands in, as the pickers offer.
 */
export function resolveCurrentAssistantId(
  settings: Settings | null,
  webAssistantId: string | null,
): string | null {
  if (!settings) return null;
  const usable = (id: string | null | undefined) =>
    Boolean(id) && settings.assistants.some((assistant) => assistant.id === id && !isCrewMember(assistant));
  if (webAssistantId && usable(webAssistantId)) return webAssistantId;
  if (usable(settings.assistantId)) return settings.assistantId;
  return settings.assistants.find((assistant) => !isCrewMember(assistant))?.id ?? settings.assistantId ?? null;
}

/**
 * The assistant the events stream follows: this browser's pick as kept, from the first connection
 * on (before the settings arrive), until the settings show the page does not use it (deleted on the
 * phone, or a crew member); then none, so the stream follows the phone's assistant, as the page does.
 */
export function eventsAssistantFor(
  settings: Settings | null,
  webAssistantId: string | null,
): string | null {
  if (!webAssistantId) return null;
  if (settings && resolveCurrentAssistantId(settings, webAssistantId) !== webAssistantId) return null;
  return webAssistantId;
}

export function useCurrentAssistant(): UseCurrentAssistantResult {
  const settings = useSettingsStore((state) => state.settings);
  const webAssistantId = useSettingsStore((state) => state.webAssistantId);
  const setWebAssistantId = useSettingsStore((state) => state.setWebAssistantId);

  // Crew members are hidden assistants: the pickers leave them out, as the phone's do.
  const assistants = React.useMemo(() => pickableAssistants(settings), [settings]);
  const currentAssistantId = resolveCurrentAssistantId(settings, webAssistantId);

  const currentAssistant = React.useMemo(() => {
    if (assistants.length === 0) {
      return null;
    }

    return (
      assistants.find((assistant) => assistant.id === currentAssistantId) ?? assistants[0] ?? null
    );
  }, [assistants, currentAssistantId]);

  return {
    settings,
    assistants,
    currentAssistantId,
    currentAssistant,
    selectAssistant: setWebAssistantId,
  };
}
