import { expect, test } from "@playwright/test";

import { appDialog, MOCK, openChat, recordedTo, resetMock, signedIn } from "./support";

test.beforeEach(async ({ request, page }) => {
  await resetMock(request);
  await signedIn(page);
});

test("send and stream: the question shows, the reply streams in and the chat opens", async ({ page, request }) => {
  await page.goto("/");
  const composer = page.getByPlaceholder("Type a message...");
  await composer.fill("Plan a weekend");
  await composer.press("Enter");

  await expect(page).toHaveURL(/\/c\/[0-9a-f-]{36}$/);
  await expect(page.getByText("Plan a weekend").first()).toBeVisible();
  await expect(page.getByText("Hello from the phone. The weekend looks sunny.")).toBeVisible();
  await expect(page.getByLabel("Send", { exact: true })).toBeVisible();
  const [sent] = await recordedTo(request, "POST", new URL(page.url()).pathname.replace("/c/", "/api/conversations/") + "/messages");
  expect(sent.body?.assistantId).toBe("assistant-1");
});

test("stop: Stop ends a reply midway", async ({ page, request }) => {
  await request.post(`${MOCK}/__e2e/scenario`, {
    data: { reply: Array.from({ length: 80 }, (_, index) => `word${index}`).join(" "), intervalMs: 150 },
  });
  await page.goto("/");
  await openChat(page, "Trip ideas");
  const composer = page.getByPlaceholder("Type a message...");
  await composer.fill("Tell me everything");
  await composer.press("Enter");

  await expect(page.getByText(/word3\b/)).toBeVisible();
  await page.getByLabel("Stop the reply").click();

  await expect(page.getByLabel("Send", { exact: true })).toBeVisible();
  await expect(page.getByText("Stopped - you cancelled this reply")).toBeVisible();
  expect(await recordedTo(request, "POST", "/api/conversations/c-trip/stop")).toHaveLength(1);
  await expect(page.getByText(/word79/)).toHaveCount(0);
});

test("delete: a message goes after the page's own confirm", async ({ page, request }) => {
  await page.goto("/");
  await openChat(page, "Trip ideas");
  const reply = page.locator('[data-message-role="assistant"]').first();

  await reply.getByLabel("More actions").click();
  await page.getByRole("menuitem", { name: "Delete" }).click();
  await expect(appDialog(page)).toContainText("Delete this message?");
  await appDialog(page).getByRole("button", { name: "Delete" }).click();

  await expect(page.getByText("Try the coast: it is quiet this time of year.")).toHaveCount(0);
  expect(await recordedTo(request, "DELETE", "/api/conversations/c-trip/messages/m-trip-a")).toHaveLength(1);
});

test("edit an assistant reply: the correction replaces it and nothing is regenerated", async ({ page, request }) => {
  await page.goto("/");
  await openChat(page, "Trip ideas");
  const reply = page.locator('[data-message-role="assistant"]').first();

  await reply.getByLabel("Edit message").click();
  const composer = page.getByPlaceholder("Type a message...");
  await expect(composer).toHaveValue("Try the coast: it is quiet this time of year.");
  await composer.fill("Try the mountains instead.");
  await composer.press("Enter");

  await expect(reply.getByText("Try the mountains instead.")).toBeVisible();
  await expect(composer).toHaveValue("");
  const [edit] = await recordedTo(request, "POST", "/api/conversations/c-trip/messages/m-trip-a/edit");
  expect(edit.body?.parts).toEqual([{ type: "text", text: "Try the mountains instead." }]);
  expect(await recordedTo(request, "POST", "/api/conversations/c-trip/regenerate")).toHaveLength(0);
});

test("fork: a fork opens as its own chat", async ({ page, request }) => {
  await page.goto("/");
  await openChat(page, "Trip ideas");
  const question = page.locator('[data-message-role="user"]').first();

  await question.getByLabel("More actions").click();
  await page.getByRole("menuitem", { name: "Create fork" }).click();

  await expect(page).toHaveURL(/\/c\/c-fork-\d+$/);
  await expect(page.getByText("Trip ideas (fork)").first()).toBeVisible();
  const [fork] = await recordedTo(request, "POST", "/api/conversations/c-trip/fork");
  expect(fork.body).toEqual({ messageId: "m-trip-q" });
});

test("reconnect after a drop: the page says so, then shows what happened meanwhile", async ({ page, request }) => {
  await page.goto("/");
  await openChat(page, "Trip ideas");

  await request.post(`${MOCK}/__e2e/drop-streams`, {
    data: { holdMs: 2_000, append: { conversationId: "c-trip", text: "Written while you were away." } },
  });

  await expect(page.getByText("Reconnecting…")).toBeVisible();
  await expect(page.getByText("Written while you were away.")).toBeVisible({ timeout: 15_000 });
  await expect(page.getByText("Reconnecting…")).toHaveCount(0, { timeout: 15_000 });
});
