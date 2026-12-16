import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";

const toastMock = vi.hoisted(() => ({
  loading: vi.fn((..._args: unknown[]) => "confirm-toast"),
  dismiss: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
}));
vi.mock("sonner", () => ({ toast: toastMock }));

import api, { ApiError, DEVICE_CONFIRMATION_POLL_MS } from "~/services/api";

import { jsonResponse, mockFetch, storeToken } from "./helpers";

const needsPhone = () =>
  jsonResponse(428, { error: "Confirm on the phone", code: 428, confirmationId: "c-42" });
const state = (value: string) => () => jsonResponse(200, { id: "c-42", state: value });

interface ToastOptions {
  action: { label: string; onClick: () => void };
}

describe("428: approve on the phone", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    storeToken();
    toastMock.loading.mockClear();
    toastMock.dismiss.mockClear();
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  test("says to approve on the phone, polls, then replays once with the confirmation", async () => {
    const { requests } = mockFetch(needsPhone, state("pending"), state("approved"), () =>
      jsonResponse(200, { status: "deleted" }),
    );

    const result = api.delete<{ status: string }>("conversations/c1");
    await vi.advanceTimersByTimeAsync(0);

    expect(toastMock.loading).toHaveBeenCalledTimes(1);
    expect(toastMock.loading.mock.calls[0][0]).toBe("Approve on your phone…");
    const options = toastMock.loading.mock.calls[0][1] as ToastOptions;
    expect(options.action.label).toBe("Cancel");

    await vi.advanceTimersByTimeAsync(DEVICE_CONFIRMATION_POLL_MS * 2);
    await expect(result).resolves.toEqual({ status: "deleted" });

    expect(requests.map((request) => `${request.method} ${new URL(request.url).pathname}`)).toEqual(
      [
        "DELETE /api/conversations/c1",
        "GET /api/device-confirmations/c-42",
        "GET /api/device-confirmations/c-42",
        "DELETE /api/conversations/c1",
      ],
    );
    expect(requests[0].headers.get("X-Device-Confirmation")).toBeNull();
    expect(requests[3].headers.get("X-Device-Confirmation")).toBe("c-42");
    expect(toastMock.dismiss).toHaveBeenCalledWith("confirm-toast");
  });

  test("Cancel stops waiting and rejects as cancelled", async () => {
    const { requests } = mockFetch(needsPhone, state("pending"));

    const result = api.delete("conversations/c1");
    const outcome = result.catch((error: unknown) => error);
    await vi.advanceTimersByTimeAsync(DEVICE_CONFIRMATION_POLL_MS);
    const options = toastMock.loading.mock.calls[0][1] as ToastOptions;
    options.action.onClick();
    await vi.advanceTimersByTimeAsync(0);

    const error = await outcome;
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).cancelled).toBe(true);
    const made = requests.length;
    await vi.advanceTimersByTimeAsync(60_000);
    expect(requests).toHaveLength(made);
    expect(toastMock.dismiss).toHaveBeenCalledWith("confirm-toast");
  });

  test("a denial is an ordinary error", async () => {
    mockFetch(needsPhone, state("denied"));

    const result = api.post("assistant/mcp", {});
    const outcome = result.catch((error: unknown) => error);
    await vi.advanceTimersByTimeAsync(DEVICE_CONFIRMATION_POLL_MS);

    const error = (await outcome) as ApiError;
    expect(error.code).toBe(403);
    expect(error.cancelled).toBe(false);
    expect(error.message).toBe("The action was not approved on the phone");
  });
});
