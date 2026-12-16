import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { beforeAll, beforeEach, describe, expect, test, vi } from "vitest";

const toastMock = vi.hoisted(() => ({
  loading: vi.fn(() => "t"),
  dismiss: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
  info: vi.fn(),
  warning: vi.fn(),
}));
vi.mock("sonner", () => ({ toast: toastMock, Toaster: () => null }));

import i18n from "~/i18n";
import { ChatMessage } from "~/components/message/chat-message";
import { ToolPart } from "~/components/message/parts/tool-part";
import { describeError } from "~/lib/error";
import { ApiError } from "~/services/api";
import type { ToolPart as UIToolPart } from "~/types";

import { message, node } from "./helpers";

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

beforeEach(() => {
  toastMock.error.mockClear();
});

describe("plain wording", () => {
  test("409 codes read as sentences", () => {
    expect(describeError(new ApiError("approve_in_app", 409), "x")).toMatch(
      /in the app on your phone/,
    );
    expect(describeError(new ApiError("not_pending", 409), "x")).toMatch(/no longer waiting/);
    expect(describeError(new ApiError("generation_in_progress", 409), "x")).toMatch(
      /still being written/,
    );
  });

  test("other errors keep their message, a blank one falls back", () => {
    expect(describeError(new ApiError("Message not found", 404), "x")).toBe("Message not found");
    expect(describeError(new Error(""), "Could not do it.")).toBe("Could not do it.");
  });

  test("a cancelled phone approval says nothing", () => {
    expect(describeError(new ApiError("Cancelled", 0, undefined, true), "x")).toBeNull();
  });
});

describe("message actions show their failures", () => {
  const reply = message("m1", "ASSISTANT", "Hello");

  test("a failed regenerate is a toast, not a silent rejection", async () => {
    const onRegenerate = vi.fn(() => Promise.reject(new ApiError("generation_in_progress", 409)));
    render(<ChatMessage node={node("n1", reply)} message={reply} onRegenerate={onRegenerate} />);

    fireEvent.click(screen.getByLabelText("Regenerate"));

    await waitFor(() => expect(toastMock.error).toHaveBeenCalledTimes(1));
    expect(toastMock.error.mock.calls[0][0]).toMatch(/still being written/);
  });

  test("a cancelled regenerate shows nothing", async () => {
    const onRegenerate = vi.fn(() => Promise.reject(new ApiError("Cancelled", 0, undefined, true)));
    render(<ChatMessage node={node("n1", reply)} message={reply} onRegenerate={onRegenerate} />);

    fireEvent.click(screen.getByLabelText("Regenerate"));

    await waitFor(() => expect(onRegenerate).toHaveBeenCalled());
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(toastMock.error).not.toHaveBeenCalled();
  });
});

describe("tool approvals show their failures", () => {
  const pendingShell: UIToolPart = {
    type: "tool",
    toolCallId: "call-1",
    toolName: "termux_run",
    input: JSON.stringify({ command: "ls" }),
    output: [],
    approvalState: { type: "pending" },
  };

  test("approve answered 409 approve_in_app says to use the phone", async () => {
    const onToolApproval = vi.fn(() => Promise.reject(new ApiError("approve_in_app", 409)));
    render(<ToolPart tool={pendingShell} onToolApproval={onToolApproval} />);

    fireEvent.click(screen.getByLabelText("Approve"));

    await waitFor(() => expect(toastMock.error).toHaveBeenCalledTimes(1));
    expect(onToolApproval).toHaveBeenCalledWith("call-1", true, "");
    expect(toastMock.error.mock.calls[0][0]).toMatch(/in the app on your phone/);
  });

  test("deny answered 409 not_pending says the call moved on", async () => {
    const onToolApproval = vi.fn(() => Promise.reject(new ApiError("not_pending", 409)));
    render(<ToolPart tool={pendingShell} onToolApproval={onToolApproval} />);

    fireEvent.click(screen.getByLabelText("Deny"));
    fireEvent.click(screen.getByText("Confirm deny"));

    await waitFor(() => expect(toastMock.error).toHaveBeenCalledTimes(1));
    expect(toastMock.error.mock.calls[0][0]).toMatch(/no longer waiting/);
  });
});
