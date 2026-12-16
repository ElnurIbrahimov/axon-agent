import { expect, test } from "@playwright/test";

import { PAIRING_CODE, PASSWORD, recordedTo, resetMock, signedIn } from "./support";

test.beforeEach(async ({ request, page }) => {
  await resetMock(request);
  await page.addInitScript(() => window.localStorage.setItem("lang", "en-US"));
});

test("login: a wrong password is said on the form, the right one opens the chats", async ({ page, request }) => {
  await page.goto("/");

  const password = page.getByPlaceholder("Access password");
  await expect(password).toBeVisible();
  await password.fill("not it");
  await page.getByRole("button", { name: "Unlock" }).click();
  await expect(page.getByText("Wrong password")).toBeVisible();
  // The form stays as typed: a later 401 does not reset it.
  await expect(password).toHaveValue("not it");

  await password.fill(PASSWORD);
  await page.getByRole("button", { name: "Unlock" }).click();

  await expect(page.getByText("Trip ideas")).toBeVisible();
  await expect(page.getByPlaceholder("Access password")).toHaveCount(0);
  expect(await recordedTo(request, "POST", "/api/auth/token")).toHaveLength(2);
});

test("pairing: the code from the phone signs this browser in", async ({ page, request }) => {
  await page.goto("/");

  await page.getByRole("button", { name: "Use the pairing code from your phone" }).click();
  await page.getByPlaceholder("6-digit pairing code").fill(PAIRING_CODE);
  await page.getByRole("button", { name: "Pair", exact: true }).click();

  await expect(page.getByText("Trip ideas")).toBeVisible();
  const [pair] = await recordedTo(request, "POST", "/api/auth/pair");
  expect(pair.body).toEqual({ code: PAIRING_CODE });
});

test("sign out: the page that loads afterwards says how it went", async ({ page, request }) => {
  await signedIn(page);
  await page.goto("/");
  await expect(page.getByText("Trip ideas")).toBeVisible();

  await page.getByLabel("Sign out and devices").click();
  await page.getByRole("button", { name: "Sign out of this browser" }).click();

  // The sign-out reloads the page; its notice is shown by the page that loads.
  await expect(page.getByText("Signed out of this browser")).toBeVisible();
  expect(await recordedTo(request, "POST", "/api/auth/logout")).toHaveLength(1);
});
