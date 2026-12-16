import * as React from "react";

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
 * current one. A pick that no longer names an assistant falls back to the phone's.
 */
export function resolveCurrentAssistantId(
  settings: Settings | null,
  webAssistantId: string | null,
): string | null {
  if (!settings) return null;
  if (webAssistantId && settings.assistants.some((assistant) => assistant.id === webAssistantId)) {
    return webAssistantId;
  }
  return settings.assistantId ?? null;
}

export function useCurrentAssistant(): UseCurrentAssistantResult {
  const settings = useSettingsStore((state) => state.settings);
  const webAssistantId = useSettingsStore((state) => state.webAssistantId);
  const setWebAssistantId = useSettingsStore((state) => state.setWebAssistantId);

  const assistants = settings?.assistants ?? [];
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
