import * as React from "react";

import type { useNavigate } from "react-router";
import { v4 as uuidv4 } from "uuid";

import { findUsableChatModel } from "~/hooks/use-current-model";
import api from "~/services/api";
import { useAppStore, useChatInputStore } from "~/stores";
import type { UIMessagePart } from "~/types";

const EMPTY_INPUT_ATTACHMENTS: UIMessagePart[] = [];

export function createHomeDraftId() {
  return `home-${uuidv4()}`;
}

/**
 * The composer's draft for the open chat (or for the new chat on the home page) and its send.
 * Moved out of routes/conversations.tsx unchanged, except that a first send now switches to a fresh
 * draft only after it succeeded.
 */
export function useDraftInputController({
  activeId,
  isHomeRoute,
  homeDraftId,
  setHomeDraftId,
  useConversationPromptInjection,
  navigate,
  refreshList,
  assistantId = null,
}: {
  activeId: string | null;
  isHomeRoute: boolean;
  homeDraftId: string;
  setHomeDraftId: React.Dispatch<React.SetStateAction<string>>;
  useConversationPromptInjection: boolean;
  navigate: ReturnType<typeof useNavigate>;
  refreshList: () => void;
  /** The assistant this browser picked: a new chat starts under it. */
  assistantId?: string | null;
}) {
  const draftKey = activeId ?? (isHomeRoute ? homeDraftId : null);
  const draft = useChatInputStore(
    React.useCallback((state) => (draftKey ? state.drafts[draftKey] : undefined), [draftKey]),
  );

  const setDraftText = useChatInputStore((state) => state.setText);
  const addDraftParts = useChatInputStore((state) => state.addParts);
  const removeDraftPart = useChatInputStore((state) => state.removePartAt);
  const getSubmitParts = useChatInputStore((state) => state.getSubmitParts);
  const getPromptInjectionIds = useChatInputStore((state) => state.getPromptInjectionIds);
  const clearDraft = useChatInputStore((state) => state.clearDraft);

  const inputText = draft?.text ?? "";
  const inputAttachments = draft?.parts ?? EMPTY_INPUT_ATTACHMENTS;

  const handleInputTextChange = React.useCallback(
    (text: string) => {
      if (!draftKey) return;
      setDraftText(draftKey, text);
    },
    [draftKey, setDraftText],
  );

  const handleAddInputParts = React.useCallback(
    (parts: UIMessagePart[]) => {
      if (!draftKey || parts.length === 0) return;
      addDraftParts(draftKey, parts);
    },
    [addDraftParts, draftKey],
  );

  const handleRemoveInputPart = React.useCallback(
    (index: number) => {
      if (!draftKey) return;
      removeDraftPart(draftKey, index);
    },
    [draftKey, removeDraftPart],
  );

  const handleSubmit = React.useCallback(async () => {
    if (!draftKey) return;

    const parts = getSubmitParts(draftKey);
    if (parts.length === 0) return;

    if (activeId) {
      // A crew chat: a reply to one member, or a whisper only that member sees.
      const crewTo = useChatInputStore.getState().drafts[draftKey]?.crewTo;
      await api.post<{ status: string }>(`conversations/${activeId}/messages`, {
        parts,
        ...(crewTo ? { replyTo: crewTo.memberId } : {}),
        ...(crewTo?.whisper ? { whisper: true } : {}),
      });
      clearDraft(draftKey);
      return;
    }

    const conversationId = uuidv4();
    const promptInjectionIds = getPromptInjectionIds(draftKey);
    // A pick that is gone meanwhile (deleted, provider turned off) is left out: the chat starts on
    // the default the composer shows, instead of every send being refused.
    const pickedModelId = useChatInputStore.getState().drafts[draftKey]?.chatModelId;
    const chatModelId = findUsableChatModel(useAppStore.getState().settings, pickedModelId)
      ? pickedModelId
      : undefined;

    await api.post<{ status: string }>(`conversations/${conversationId}/messages`, {
      parts,
      ...(assistantId ? { assistantId } : {}),
      ...(chatModelId ? { chatModelId } : {}),
      ...(useConversationPromptInjection
        ? {
            modeInjectionIds: promptInjectionIds.modeInjectionIds,
            lorebookIds: promptInjectionIds.lorebookIds,
          }
        : {}),
    });
    // Only once the phone took it: a failed first send (413 included) used to switch the composer
    // to a fresh empty draft first, so the typed text seemed lost.
    clearDraft(draftKey);
    setHomeDraftId(createHomeDraftId());

    navigate(`/c/${conversationId}`);
    refreshList();
  }, [
    activeId,
    assistantId,
    clearDraft,
    draftKey,
    getPromptInjectionIds,
    getSubmitParts,
    navigate,
    refreshList,
    setHomeDraftId,
    useConversationPromptInjection,
  ]);

  /**
   * While a reply runs: a text note goes into the running task, as the phone's arrow sends it (the
   * phone sends it as a message when nothing runs); with an attachment it waits for the reply.
   */
  const handleSteer = React.useCallback(async () => {
    if (!draftKey || !activeId) return;
    const parts = getSubmitParts(draftKey);
    if (parts.length === 0) return;
    // An attachment, or a crew chat's reply or whisper (it waits for its own round), goes as a message.
    if (!parts.every((part) => part.type === "text") || useChatInputStore.getState().drafts[draftKey]?.crewTo) {
      await handleSubmit();
      return;
    }
    const text = parts.map((part) => (part.type === "text" ? part.text : "")).join("\n");
    await api.post<{ status: string }>(`conversations/${activeId}/steer`, { text });
    clearDraft(draftKey);
  }, [activeId, clearDraft, draftKey, getSubmitParts, handleSubmit]);

  const replaceDraft = React.useCallback(
    (text: string, parts: UIMessagePart[]) => {
      if (!draftKey) return;
      clearDraft(draftKey);
      setDraftText(draftKey, text);
      addDraftParts(draftKey, parts);
    },
    [addDraftParts, clearDraft, draftKey, setDraftText],
  );

  const clearCurrentDraft = React.useCallback(() => {
    if (!draftKey) return;
    clearDraft(draftKey);
  }, [clearDraft, draftKey]);

  const getCurrentSubmitParts = React.useCallback(() => {
    if (!draftKey) return [];
    return getSubmitParts(draftKey);
  }, [draftKey, getSubmitParts]);

  return {
    draftKey,
    inputText,
    inputAttachments,
    handleInputTextChange,
    handleAddInputParts,
    handleRemoveInputPart,
    handleSubmit,
    handleSteer,
    replaceDraft,
    clearCurrentDraft,
    getCurrentSubmitParts,
  };
}
