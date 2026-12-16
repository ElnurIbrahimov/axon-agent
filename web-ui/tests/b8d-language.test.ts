// @vitest-environment node
import { expect, test } from "vitest";

import i18n from "~/i18n";

test("W13: outside a browser the UI starts in en-US, the language it is written in", () => {
  expect(typeof window).toBe("undefined");
  expect(i18n.language).toBe("en-US");
});
