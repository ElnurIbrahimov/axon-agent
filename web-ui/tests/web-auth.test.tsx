import { act, fireEvent, render, screen } from "@testing-library/react";
import { beforeAll, describe, expect, test, vi } from "vitest";

import i18n from "~/i18n";
import { WebAuthGate } from "~/components/web-auth-gate";
import api, { pairWebSession, requestWebAuthToken } from "~/services/api";

import { jsonResponse, mockFetch, storeToken } from "./helpers";

function watchAuthRequired() {
  const listener = vi.fn();
  window.addEventListener("rikkahub:web-auth-required", listener);
  return {
    listener,
    stop: () => window.removeEventListener("rikkahub:web-auth-required", listener),
  };
}

function askForSignIn() {
  act(() => {
    window.dispatchEvent(
      new CustomEvent("rikkahub:web-auth-required", {
        detail: { message: "Unauthorized", code: 401 },
      }),
    );
  });
}

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

describe("401 handling", () => {
  test("a wrong pairing code is an answer, not a signed-out session", async () => {
    storeToken("still-mine");
    mockFetch(() => jsonResponse(401, { error: "Invalid or expired pairing code", code: 401 }));
    const watch = watchAuthRequired();

    await expect(pairWebSession("123456")).rejects.toThrow("Invalid or expired pairing code");

    watch.stop();
    expect(watch.listener).not.toHaveBeenCalled();
    expect(window.localStorage.getItem("rikkahub:web-auth")).toContain("still-mine");
  });

  test("a wrong password is an answer too", async () => {
    mockFetch(() => jsonResponse(401, { error: "Invalid password", code: 401 }));
    const watch = watchAuthRequired();

    await expect(requestWebAuthToken("nope")).rejects.toThrow("Invalid password");

    watch.stop();
    expect(watch.listener).not.toHaveBeenCalled();
  });

  test("any other 401 signs this browser out and asks for sign-in", async () => {
    storeToken("expired-on-server");
    mockFetch(() => jsonResponse(401, { error: "Unauthorized", code: 401 }));
    const watch = watchAuthRequired();

    await expect(api.get("conversations")).rejects.toThrow("Unauthorized");

    watch.stop();
    expect(watch.listener).toHaveBeenCalledTimes(1);
    expect(window.localStorage.getItem("rikkahub:web-auth")).toBeNull();
  });
});

describe("sign-in form", () => {
  test("a repeated 401 does not wipe what is being typed", () => {
    render(<WebAuthGate />);
    askForSignIn();
    const input = screen.getByPlaceholderText("Access password") as HTMLInputElement;
    fireEvent.change(input, { target: { value: "half-typed" } });

    askForSignIn();

    expect((screen.getByPlaceholderText("Access password") as HTMLInputElement).value).toBe(
      "half-typed",
    );
  });

  test("a wrong pairing code shows the phone's answer and stays in pairing mode", async () => {
    mockFetch(() => jsonResponse(401, { error: "Invalid or expired pairing code", code: 401 }));
    render(<WebAuthGate />);
    askForSignIn();
    fireEvent.click(screen.getByText("Use the pairing code from your phone"));
    fireEvent.change(screen.getByPlaceholderText("6-digit pairing code"), {
      target: { value: "123456" },
    });

    fireEvent.click(screen.getByText("Pair"));

    expect(await screen.findByText("Invalid or expired pairing code")).toBeTruthy();
    expect((screen.getByPlaceholderText("6-digit pairing code") as HTMLInputElement).value).toBe(
      "123456",
    );
  });
});
