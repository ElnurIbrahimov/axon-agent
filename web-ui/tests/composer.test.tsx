import * as React from "react";

import { act, renderHook } from "@testing-library/react";
import type { useNavigate } from "react-router";
import { beforeEach, describe, expect, test, vi } from "vitest";

vi.mock("sonner", () => ({
  toast: { error: vi.fn(), success: vi.fn(), loading: vi.fn(() => "t"), dismiss: vi.fn() },
}));

import { useDraftInputController } from "~/hooks/use-draft-input-controller";
import { removeDraftAttachment } from "~/lib/draft-attachments";
import { ApiError } from "~/services/api";
import type { UIMessagePart } from "~/types";

import { jsonResponse, mockFetch, storeToken } from "./helpers";

function useHomeComposer(navigate: ReturnType<typeof useNavigate>) {
  const [homeDraftId, setHomeDraftId] = React.useState("home-test");
  return useDraftInputController({
    activeId: null,
    isHomeRoute: true,
    homeDraftId,
    setHomeDraftId,
    useConversationPromptInjection: false,
    navigate,
    refreshList: () => {},
  });
}

describe("the first send of a new chat", () => {
  beforeEach(() => {
    storeToken();
  });

  test("a refused send (413) keeps the typed text in the composer", async () => {
    mockFetch(() => jsonResponse(413, { error: "Request body too large", code: 413 }));
    const navigate = vi.fn() as unknown as ReturnType<typeof useNavigate>;
    const { result } = renderHook(() => useHomeComposer(navigate));
    act(() => result.current.handleInputTextChange("a long question"));

    await act(async () => {
      await expect(result.current.handleSubmit()).rejects.toThrow("Request body too large");
    });

    expect(result.current.inputText).toBe("a long question");
    expect(navigate).not.toHaveBeenCalled();
  });

  test("a send the phone took opens the chat with a fresh composer", async () => {
    const { requests } = mockFetch(() => jsonResponse(202, { status: "accepted" }));
    const navigate = vi.fn() as unknown as ReturnType<typeof useNavigate>;
    const { result } = renderHook(() => useHomeComposer(navigate));
    act(() => result.current.handleInputTextChange("hello"));

    await act(async () => {
      await result.current.handleSubmit();
    });

    expect(result.current.inputText).toBe("");
    expect(result.current.draftKey).not.toBe("home-test");
    const path = new URL(requests[0].url).pathname;
    expect(navigate).toHaveBeenCalledWith(path.replace("/api/conversations/", "/c/").replace("/messages", ""));
  });
});

describe("removing a draft attachment", () => {
  const upload: UIMessagePart = {
    type: "image",
    url: "file:///data/user/0/app/files/upload/a.png",
    metadata: { fileId: 7 },
  };

  beforeEach(() => {
    storeToken();
  });

  test("leaves the composer at once, before the phone answers the delete", async () => {
    let answer: (response: Response) => void = () => {};
    const { requests } = mockFetch(
      () =>
        new Promise<Response>((resolve) => {
          answer = resolve;
        }),
    );
    const removePart = vi.fn();
    const onError = vi.fn();

    const removing = removeDraftAttachment({
      part: upload,
      index: 2,
      deleteUpload: true,
      removePart,
      onError,
      fallbackError: "Could not delete",
    });
    await vi.waitFor(() => expect(requests).toHaveLength(1));

    expect(removePart).toHaveBeenCalledWith(2, upload);
    answer(jsonResponse(200, { status: "deleted" }));
    await removing;
    expect(`${requests[0].method} ${new URL(requests[0].url).pathname}`).toBe("DELETE /api/files/7");
    expect(onError).not.toHaveBeenCalled();
  });

  test("a failed delete is reported, the part stays out of the composer", async () => {
    mockFetch(() => jsonResponse(500, { error: "Internal server error", code: 500 }));
    const removePart = vi.fn();
    const onError = vi.fn();

    await removeDraftAttachment({
      part: upload,
      index: 0,
      deleteUpload: true,
      removePart,
      onError,
      fallbackError: "Could not delete",
    });

    expect(removePart).toHaveBeenCalledTimes(1);
    expect(onError).toHaveBeenCalledWith("Internal server error");
  });

  test("a cancelled phone approval says nothing", async () => {
    const cancelled = new ApiError("Cancelled", 0, undefined, true);
    mockFetch(() => Promise.reject(cancelled));
    const onError = vi.fn();

    await removeDraftAttachment({
      part: upload,
      index: 0,
      deleteUpload: true,
      removePart: () => {},
      onError,
      fallbackError: "Could not delete",
    });

    expect(onError).not.toHaveBeenCalled();
  });

  test("an attachment the edited message already had keeps its file", async () => {
    const { requests } = mockFetch(() => jsonResponse(200, { status: "deleted" }));
    const removePart = vi.fn();

    await removeDraftAttachment({
      part: upload,
      index: 0,
      deleteUpload: false,
      removePart,
      onError: () => {},
      fallbackError: "Could not delete",
    });

    expect(removePart).toHaveBeenCalledTimes(1);
    expect(requests).toHaveLength(0);
  });
});
