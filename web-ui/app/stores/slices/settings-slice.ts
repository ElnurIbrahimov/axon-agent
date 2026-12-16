import type { StateCreator } from "zustand";

import type { AppStoreState, SettingsSlice } from "~/stores/slices/types";

/** Where this browser keeps its own pick of assistant (the phone's pick is not changed). */
export const WEB_ASSISTANT_STORAGE_KEY = "rikkahub:web-assistant";

function readWebAssistantId(): string | null {
  if (typeof window === "undefined") return null;
  try {
    return window.localStorage.getItem(WEB_ASSISTANT_STORAGE_KEY);
  } catch {
    return null;
  }
}

export const createSettingsSlice: StateCreator<AppStoreState, [], [], SettingsSlice> = (set) => ({
  settings: null,
  setSettings: (settings) => set({ settings }),
  webAssistantId: readWebAssistantId(),
  setWebAssistantId: (assistantId) => {
    if (typeof window !== "undefined") {
      try {
        if (assistantId) window.localStorage.setItem(WEB_ASSISTANT_STORAGE_KEY, assistantId);
        else window.localStorage.removeItem(WEB_ASSISTANT_STORAGE_KEY);
      } catch {
        // Storage refused (private mode): the pick lasts for this page only.
      }
    }
    set({ webAssistantId: assistantId });
  },
});
