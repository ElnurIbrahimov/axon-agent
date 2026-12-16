import type { Settings, UIMessagePart } from "~/types";

export interface Draft {
  text: string;
  parts: UIMessagePart[];
  modeInjectionIds?: string[];
  lorebookIds?: string[];
  /** A new chat's model, picked before its first message (an open chat keeps its own on the phone). */
  chatModelId?: string;
  /**
   * A crew chat: the member the next message answers, and whether it is a whisper (only that member
   * sees the message and its answer), as the phone's reply bar sets them.
   */
  crewTo?: CrewTo;
}

export interface CrewTo {
  memberId: string;
  whisper: boolean;
}

export interface SettingsSlice {
  settings: Settings | null;
  setSettings: (settings: Settings) => void;
  /** The assistant this browser picked; null = the phone's current one. Kept per browser. */
  webAssistantId: string | null;
  setWebAssistantId: (assistantId: string | null) => void;
}

export interface ChatInputSlice {
  drafts: Record<string, Draft>;
  setText: (conversationId: string, text: string) => void;
  addParts: (conversationId: string, parts: UIMessagePart[]) => void;
  removePartAt: (conversationId: string, index: number) => void;
  setPromptInjectionIds: (
    conversationId: string,
    ids: { modeInjectionIds: string[]; lorebookIds: string[] },
  ) => void;
  setDraftChatModel: (conversationId: string, modelId: string | null) => void;
  setDraftCrewTo: (conversationId: string, to: CrewTo | null) => void;
  getPromptInjectionIds: (conversationId: string) => {
    modeInjectionIds: string[];
    lorebookIds: string[];
  };
  clearDraft: (conversationId: string) => void;
  isEmpty: (conversationId: string) => boolean;
  getSubmitParts: (conversationId: string) => UIMessagePart[];
}

export interface ClockSlice {
  clockOffset: number;
  setClockOffset: (serverTime: number) => void;
}

export type AppStoreState = SettingsSlice & ChatInputSlice & ClockSlice;
