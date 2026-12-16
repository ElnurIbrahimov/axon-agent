import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { beforeEach, describe, expect, test, vi } from "vitest";

const toastMock = vi.hoisted(() => ({
  loading: vi.fn(() => "t"),
  dismiss: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
}));
vi.mock("sonner", () => ({ toast: toastMock }));

import { AppDialogs } from "~/components/app-dialogs";
import { WebSessionMenu } from "~/components/web-session-menu";

import { jsonResponse, mockFetch, storeToken } from "./helpers";

const SESSIONS = [
  { id: "s-me", name: "Chrome on Windows", createdAt: 1, lastSeenAt: 2, current: true },
  { id: "s-tab", name: "Safari on iOS (paired)", createdAt: 3, lastSeenAt: 4, current: false },
];

function routes(handlers: Record<string, () => Response>) {
  return mockFetch((request) => {
    const key = `${request.method} ${new URL(request.url).pathname}`;
    const handler = handlers[key];
    if (!handler) throw new Error(`unexpected request ${key}`);
    return handler();
  });
}

function paths(requests: Request[]) {
  return requests.map((request) => `${request.method} ${new URL(request.url).pathname}`);
}

describe("sign-out and devices", () => {
  beforeEach(() => {
    storeToken();
    toastMock.success.mockClear();
  });

  test("lists the signed-in browsers and marks this one", async () => {
    routes({ "GET /api/auth/sessions": () => jsonResponse(200, SESSIONS) });
    render(<WebSessionMenu onSignedOut={() => {}} />);

    fireEvent.click(screen.getByLabelText("Sign out and devices"));

    const rows = await screen.findAllByTestId("web-session-row");
    expect(rows).toHaveLength(2);
    expect(within(rows[0]).getByText("Chrome on Windows")).toBeTruthy();
    expect(within(rows[0]).getByText("This browser")).toBeTruthy();
    // This browser leaves through "Sign out of this browser", not a row button.
    expect(within(rows[0]).queryByText("Sign out")).toBeNull();
    expect(within(rows[1]).getByText("Sign out")).toBeTruthy();
  });

  test("signs one other browser out and reloads the list", async () => {
    let listed = SESSIONS;
    const { requests } = routes({
      "GET /api/auth/sessions": () => jsonResponse(200, listed),
      "POST /api/auth/sessions/s-tab/revoke": () => {
        listed = SESSIONS.filter((session) => session.id !== "s-tab");
        return jsonResponse(200, { status: "revoked" });
      },
    });
    render(<WebSessionMenu onSignedOut={() => {}} />);
    fireEvent.click(screen.getByLabelText("Sign out and devices"));
    const rows = await screen.findAllByTestId("web-session-row");

    fireEvent.click(within(rows[1]).getByText("Sign out"));

    await waitFor(() => expect(screen.getAllByTestId("web-session-row")).toHaveLength(1));
    expect(paths(requests)).toEqual([
      "GET /api/auth/sessions",
      "POST /api/auth/sessions/s-tab/revoke",
      "GET /api/auth/sessions",
    ]);
    expect(window.localStorage.getItem("rikkahub:web-auth")).not.toBeNull();
  });

  test("Sign out ends only this browser's session", async () => {
    const { requests } = routes({
      "GET /api/auth/sessions": () => jsonResponse(200, SESSIONS),
      "POST /api/auth/logout": () => jsonResponse(200, { status: "signed_out" }),
    });
    const onSignedOut = vi.fn();
    render(<WebSessionMenu onSignedOut={onSignedOut} />);
    fireEvent.click(screen.getByLabelText("Sign out and devices"));
    await screen.findAllByTestId("web-session-row");

    fireEvent.click(screen.getByText("Sign out of this browser"));

    await waitFor(() => expect(onSignedOut).toHaveBeenCalledTimes(1));
    expect(paths(requests)).toContain("POST /api/auth/logout");
    expect(paths(requests)).not.toContain("POST /api/auth/revoke");
    expect(window.localStorage.getItem("rikkahub:web-auth")).toBeNull();
  });

  test("Sign out everywhere asks first, then revokes every session", async () => {
    const { requests } = routes({
      "GET /api/auth/sessions": () => jsonResponse(200, SESSIONS),
      "POST /api/auth/revoke": () => jsonResponse(200, { status: "revoked" }),
    });
    const onSignedOut = vi.fn();
    render(
      <>
        <WebSessionMenu onSignedOut={onSignedOut} />
        <AppDialogs />
      </>,
    );
    fireEvent.click(screen.getByLabelText("Sign out and devices"));
    await screen.findAllByTestId("web-session-row");

    // Asked in the page's own dialog (window.confirm is not used); Cancel sends nothing.
    fireEvent.click(screen.getByText("Sign out everywhere"));
    const asked = await screen.findByText("Sign out every browser, this one included?");
    const dialog = asked.closest("[data-app-dialog]") as HTMLElement;
    fireEvent.click(within(dialog).getByText("Cancel"));
    await waitFor(() => expect(document.querySelector("[data-app-dialog]")).toBeNull());
    expect(paths(requests)).not.toContain("POST /api/auth/revoke");

    fireEvent.click(screen.getByText("Sign out everywhere"));
    const again = (await screen.findByText("Sign out every browser, this one included?")).closest(
      "[data-app-dialog]",
    ) as HTMLElement;
    fireEvent.click(within(again).getByRole("button", { name: "Sign out everywhere" }));

    await waitFor(() => expect(onSignedOut).toHaveBeenCalledTimes(1));
    expect(paths(requests)).toContain("POST /api/auth/revoke");
    expect(paths(requests)).not.toContain("POST /api/auth/logout");
  });
});
