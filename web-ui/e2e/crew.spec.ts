import { expect, test } from "@playwright/test";

import { recordedTo, resetMock, signedIn } from "./support";

// The crew chat is B8c's contract fixture (web-ui/test/fixtures/contract/crew-chat.json), the body
// the server writes: lead "Lead", members Rex and Vera.
const CHAT = "c0000000-0000-4000-8000-000000000002";
const REX = "a0000000-0000-4000-8000-000000000002";
const VERA = "a0000000-0000-4000-8000-000000000003";

test.beforeEach(async ({ request, page }) => {
  await resetMock(request);
  await signedIn(page);
});

test("crew chat: each reply shows its speaker, @ offers the members, a split and a whisper reach the phone", async ({
  page,
  request,
}) => {
  await page.goto("/");
  // Listed in the Crew section, across assistants.
  await page.getByText("Weekend plans", { exact: true }).click();
  await expect(page.locator("[data-message-role]").first()).toBeVisible();

  const replies = page.locator('[data-message-role="assistant"]');
  await expect(replies.filter({ hasText: "Gabala, by train." })).toContainText("Rex");
  await expect(replies.filter({ hasText: "Or fly: it is faster." })).toContainText("Vera");

  const composer = page.getByPlaceholder("Type a message...");
  await composer.fill("@");
  const palette = page.getByRole("listbox", { name: "Mention a crew member" });
  await expect(palette.getByRole("option", { name: /Rex/ })).toBeVisible();
  await expect(palette.getByRole("option", { name: /Vera/ })).toBeVisible();
  await expect(palette.getByRole("option", { name: /everyone/ })).toBeVisible();
  await palette.getByRole("option", { name: /Rex/ }).click();
  await expect(composer).toHaveValue(/@Rex /);
  await composer.fill("");

  // The split card: going with Rex closes the card on the phone and answers him.
  await page.getByRole("button", { name: "Go with Rex" }).click();
  await expect.poll(async () => (await recordedTo(request, "POST", `/api/conversations/${CHAT}/split`)).length).toBe(1);
  const [split] = await recordedTo(request, "POST", `/api/conversations/${CHAT}/split`);
  expect(split.body).toMatchObject({ decided: REX });
  await expect(page.getByText("You went with Rex")).toBeVisible();

  // A whisper: only Vera sees it.
  await page.getByRole("button", { name: "To…" }).click();
  await page.getByRole("menuitem", { name: "Whisper to Vera" }).click();
  await composer.fill("Keep it short, please");
  await composer.press("Enter");
  await expect
    .poll(async () => (await recordedTo(request, "POST", `/api/conversations/${CHAT}/messages`)).map((each) => each.body))
    .toContainEqual(expect.objectContaining({ replyTo: VERA, whisper: true }));
});
