import { expect, type APIRequestContext, type Page } from "@playwright/test";

/** The mock server (e2e/mock-server.mjs) that stands in for the phone. */
export const MOCK = `http://127.0.0.1:${process.env.E2E_API_PORT ?? 4517}`;
/** The sign-ins the mock takes. */
export const PASSWORD = "open sesame";
export const PAIRING_CODE = "246810";

export interface RecordedRequest {
  method: string;
  path: string;
  query: Record<string, string>;
  body?: Record<string, unknown>;
  headers: { confirmation: string | null };
}

export async function resetMock(request: APIRequestContext) {
  await request.post(`${MOCK}/__e2e/reset`);
}

export async function recorded(request: APIRequestContext): Promise<RecordedRequest[]> {
  return (await request.get(`${MOCK}/__e2e/requests`)).json();
}

export async function recordedTo(request: APIRequestContext, method: string, path: string) {
  return (await recorded(request)).filter((each) => each.method === method && each.path === path);
}

/** The page starts signed in, as a browser that paired earlier (the mock knows this token). */
export async function signedIn(page: Page, extra: Record<string, string> = {}) {
  await page.addInitScript((items) => {
    window.localStorage.setItem(
      "rikkahub:web-auth",
      JSON.stringify({ token: "e2e-token", expiresAt: Date.now() + 3_600_000 }),
    );
    window.localStorage.setItem("lang", "en-US");
    for (const [key, value] of Object.entries(items)) window.localStorage.setItem(key, value);
  }, extra);
}

/** Opens a chat from the sidebar's list and waits for its messages. */
export async function openChat(page: Page, title: string) {
  await page.getByText(title, { exact: true }).first().click();
  await expect(page.locator("[data-message-role]").first()).toBeVisible();
}

/** The page's own confirm/prompt dialog (window.confirm and window.prompt are not used). */
export function appDialog(page: Page) {
  return page.locator("[data-app-dialog]");
}

/** Answers the phone's confirmation the page is waiting on (its "Approve on your phone" toast). */
export async function approveOnPhone(request: APIRequestContext) {
  await expect
    .poll(async () => ((await (await request.get(`${MOCK}/__e2e/confirmations`)).json()) as unknown[]).length)
    .toBeGreaterThan(0);
  const [pending] = (await (await request.get(`${MOCK}/__e2e/confirmations`)).json()) as { id: string }[];
  await request.post(`${MOCK}/__e2e/confirm/${pending.id}`, { data: { approved: true } });
}
