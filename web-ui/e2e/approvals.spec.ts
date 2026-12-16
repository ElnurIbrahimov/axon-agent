import { expect, test } from "@playwright/test";

import { appDialog, approveOnPhone, openChat, recordedTo, resetMock, signedIn } from "./support";

test.beforeEach(async ({ request, page }) => {
  await resetMock(request);
  await signedIn(page);
  await page.goto("/");
});

test("approve once: the call runs and the reply goes on", async ({ page, request }) => {
  await openChat(page, "Server check");

  await page.getByLabel("Approve").click();

  await expect(page.getByText("The disk is fine: 20 of 64 GB used.")).toBeVisible();
  const [approval] = await recordedTo(request, "POST", "/api/conversations/c-server/tool-approval");
  expect(approval.body).toMatchObject({ toolCallId: "call-df", approved: true });
  expect(approval.body?.scope).toBeUndefined();
});

test("allow in this chat: the phone confirms the standing grant, then the call runs", async ({ page, request }) => {
  await openChat(page, "Server check");

  await page.getByRole("button", { name: "Allow in this chat" }).click();
  await expect(page.getByText("Approve on your phone…")).toBeVisible();
  await approveOnPhone(request);

  await expect(page.getByText("The disk is fine: 20 of 64 GB used.")).toBeVisible({ timeout: 10_000 });
  const approvals = await recordedTo(request, "POST", "/api/conversations/c-server/tool-approval");
  expect(approvals).toHaveLength(2);
  expect(approvals[0].body).toMatchObject({ approved: true, scope: "chat", toolName: "termux_run" });
  expect(approvals[0].headers.confirmation).toBeNull();
  // The same request again, with the phone's single-use confirmation.
  expect(approvals[1].body).toEqual(approvals[0].body);
  expect(approvals[1].headers.confirmation).toMatch(/^confirm-/);
});

test("428 phone confirm: deleting a chat waits for the phone, then it is gone", async ({ page, request }) => {
  const row = page.getByText("Trip ideas", { exact: true }).first();
  await row.hover();
  await page.getByLabel("Conversation actions").first().click();
  await page.getByRole("menuitem", { name: "Delete conversation" }).click();
  await expect(appDialog(page)).toContainText("Are you sure you want to delete this conversation?");
  await appDialog(page).getByRole("button", { name: "Delete conversation" }).click();

  await expect(page.getByText("Approve on your phone…")).toBeVisible();
  expect(await recordedTo(request, "DELETE", "/api/conversations/c-trip")).toHaveLength(1);
  await approveOnPhone(request);

  await expect(page.getByText("Trip ideas", { exact: true })).toHaveCount(0, { timeout: 10_000 });
  const deletes = await recordedTo(request, "DELETE", "/api/conversations/c-trip");
  expect(deletes).toHaveLength(2);
  expect(deletes[1].headers.confirmation).toMatch(/^confirm-/);
});
