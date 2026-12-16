import { afterEach, describe, expect, test, vi } from "vitest";

import i18n from "~/i18n";
import { revokeWebSession, SIGN_OUT_TIMEOUT_MS, signOutWebSession } from "~/services/api";

import { mockFetch, storeToken } from "./helpers";

describe("signing out with a phone that does not answer", () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  for (const [name, signOut, unconfirmed] of [
    ["Sign out", signOutWebSession, "unconfirmed"],
    ["Sign out everywhere", revokeWebSession, false],
  ] as const) {
    test(`${name} gives up after a short wait and signs out locally`, async () => {
      vi.useFakeTimers();
      storeToken();
      mockFetch(() => new Promise<Response>(() => {}));
      let outcome: boolean | string = "pending";
      void signOut().then((confirmed) => {
        outcome = confirmed;
      });

      await vi.advanceTimersByTimeAsync(SIGN_OUT_TIMEOUT_MS);

      expect(outcome).toBe(unconfirmed);
      expect(window.localStorage.getItem("rikkahub:web-auth")).toBeNull();
    });
  }
});

describe("language fallback", () => {
  test("a text the Chinese files lack shows in English, not as its key", async () => {
    i18n.addResource("en-US", "common", "fallback_probe", "English words");
    await i18n.changeLanguage("zh-CN");
    try {
      expect(i18n.t("fallback_probe")).toBe("English words");
    } finally {
      await i18n.changeLanguage("en-US");
    }
  });
});
