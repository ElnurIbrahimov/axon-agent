import { expect, test } from "@playwright/test";

import { openChat, recordedTo, resetMock, signedIn } from "./support";

test.beforeEach(async ({ request, page }) => {
  await resetMock(request);
  await signedIn(page);
});

test("a Daily brief opens with its divider, and the chat's cost counts its sub-agents", async ({ page }) => {
  await page.goto("/");
  await openChat(page, "Daily brief");

  await expect(page.locator("[data-daily-brief]")).toHaveText("Daily brief · Wednesday, November 25");
  // The hidden request turn is not shown.
  await expect(page.getByText("[System] Compose today's brief")).toHaveCount(0);
  // $0.30 of its own and $0.20 its sub-agents spent.
  await expect(page.locator("[data-chat-cost]")).toHaveText(" · $0.5");
});

test("the memory chip lists the memories the reply used", async ({ page, request }) => {
  await page.goto("/");
  await openChat(page, "Trip ideas");

  await page.getByRole("button", { name: "2 memories used" }).click();

  const sheet = page.locator("[data-memory-sheet]");
  await expect(sheet.getByText("Likes quiet places by the sea")).toBeVisible();
  await expect(sheet.getByText("Free on weekends")).toBeVisible();
  expect(await recordedTo(request, "GET", "/api/conversations/c-trip/messages/m-trip-a/memories")).toHaveLength(1);
});

test("tabs share one events connection, opened with the browser's own pick", async ({ context, request }) => {
  const first = await context.newPage();
  await signedIn(first, { "rikkahub:web-assistant": "assistant-2" });
  await first.goto("/");
  await expect(first.getByText("Helper").or(first.getByText("Researcher")).first()).toBeVisible();
  const second = await context.newPage();
  await second.goto("/");
  // The second tab has the settings (its assistant list) without a connection of its own.
  await expect(second.getByText("Researcher").first()).toBeVisible();
  await second.waitForTimeout(1_500);

  const connections = await recordedTo(request, "GET", "/api/events");
  expect(connections).toHaveLength(1);
  // The kept pick went with the first connection: no second one once the settings arrived.
  expect(connections[0].query.assistantId).toBe("assistant-2");

  await first.close();
  await expect.poll(async () => (await recordedTo(request, "GET", "/api/events")).length).toBe(2);
});
