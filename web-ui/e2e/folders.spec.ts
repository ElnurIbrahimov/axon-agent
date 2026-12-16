import { expect, test } from "@playwright/test";

import { appDialog, recorded, recordedTo, resetMock, signedIn } from "./support";

test.beforeEach(async ({ request, page }) => {
  await resetMock(request);
  await signedIn(page);
  await page.goto("/");
  await expect(page.getByText("Trip ideas")).toBeVisible();
});

test("folders: made, renamed and deleted through the page's own dialogs", async ({ page, request }) => {
  await page.getByLabel("New folder").click();
  await expect(appDialog(page)).toContainText("New folder");
  await appDialog(page).getByLabel("Folder name").fill("Trips");
  await appDialog(page).getByRole("button", { name: "Create" }).click();

  // The phone's folder list comes back on the events stream.
  const chip = page.getByRole("button", { name: /Trips/ });
  await expect(chip).toBeVisible();
  const [created] = await recordedTo(request, "POST", "/api/folders");
  expect(created.body).toMatchObject({ name: "Trips", assistantId: "assistant-1" });

  await chip.getByLabel("Folder actions").click();
  await page.getByRole("menuitem", { name: "Rename" }).click();
  const name = appDialog(page).getByLabel("New folder name");
  await expect(name).toHaveValue("Trips");
  await name.fill("Weekend trips");
  await appDialog(page).getByRole("button", { name: "Save" }).click();
  await expect(page.getByRole("button", { name: /Weekend trips/ })).toBeVisible();

  await page.getByRole("button", { name: /Weekend trips/ }).getByLabel("Folder actions").click();
  await page.getByRole("menuitem", { name: "Delete" }).click();
  await expect(appDialog(page)).toContainText('Delete folder "Weekend trips"?');
  await appDialog(page).getByRole("button", { name: "Delete" }).click();

  await expect(page.getByRole("button", { name: /Weekend trips/ })).toHaveCount(0);
  const deletes = (await recorded(request)).filter(
    (each) => each.method === "DELETE" && each.path.startsWith("/api/folders/"),
  );
  expect(deletes).toHaveLength(1);
});

test("a chat's title is edited in the page's own dialog", async ({ page, request }) => {
  await page.getByText("Trip ideas", { exact: true }).first().hover();
  await page.getByLabel("Conversation actions").first().click();
  await page.getByRole("menuitem", { name: "Edit title manually" }).click();

  const title = appDialog(page).getByLabel("Enter a new title");
  await expect(title).toHaveValue("Trip ideas");
  await title.fill("Coast weekend");
  await appDialog(page).getByRole("button", { name: "Save" }).click();

  await expect.poll(async () => (await recordedTo(request, "POST", "/api/conversations/c-trip/title")).length).toBe(1);
  const [renamed] = await recordedTo(request, "POST", "/api/conversations/c-trip/title");
  expect(renamed.body).toEqual({ title: "Coast weekend" });
});
