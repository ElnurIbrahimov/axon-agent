import * as React from "react";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import type { ProviderModel, ProviderProfile, Settings } from "~/types";

export interface UseCurrentModelResult {
  currentModelId: string | null;
  currentModel: ProviderModel | null;
  currentProvider: ProviderProfile | null;
  /** The chat's own pick is gone (deleted, or its provider turned off): the default stands in. */
  pickedModelGone: boolean;
}

function findModel(settings: Settings, modelId: string | null | undefined) {
  if (!modelId) return null;
  for (const provider of settings.providers) {
    const model = provider.models.find((item) => item.id === modelId);
    if (model) return { model, provider };
  }
  return null;
}

/**
 * A chat model the phone would still send with: it exists, on a provider that is turned on (the
 * server refuses any other as a chat's model).
 */
export function findUsableChatModel(settings: Settings | null, modelId: string | null | undefined) {
  if (!settings || !modelId) return null;
  const found = findModel(settings, modelId);
  if (!found || !found.provider.enabled || found.model.type !== "CHAT") return null;
  return found;
}

/**
 * The model a chat sends with, as the phone works it out: the model picked for this chat
 * ([chatModelId]) when it still exists, else the assistant's default, else the app's.
 */
export function useCurrentModel(chatModelId?: string | null): UseCurrentModelResult {
  const { settings, currentAssistant } = useCurrentAssistant();

  return React.useMemo(() => {
    if (!settings) {
      return { currentModelId: null, currentModel: null, currentProvider: null, pickedModelGone: false };
    }
    const chosen = findUsableChatModel(settings, chatModelId);
    const fallbackId = currentAssistant?.chatModelId ?? settings.chatModelId ?? null;
    const found = chosen ?? findModel(settings, fallbackId);
    return {
      currentModelId: chosen ? (chatModelId ?? null) : fallbackId,
      currentModel: found?.model ?? null,
      currentProvider: found?.provider ?? null,
      pickedModelGone: Boolean(chatModelId) && !chosen,
    };
  }, [chatModelId, currentAssistant?.chatModelId, settings]);
}
