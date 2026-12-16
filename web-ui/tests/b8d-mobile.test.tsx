import { readFileSync } from "node:fs";
import { join } from "node:path";

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, waitFor } from "@testing-library/react";
import { afterEach, beforeAll, beforeEach, describe, expect, test, vi } from "vitest";

const toastMock = vi.hoisted(() => ({
  error: vi.fn(),
  success: vi.fn(),
  loading: vi.fn(() => "t"),
  dismiss: vi.fn(),
  info: vi.fn(),
  warning: vi.fn(),
}));
vi.mock("sonner", () => ({ toast: toastMock }));

import i18n from "~/i18n";
import { ChatInput } from "~/components/input/chat-input";
import api, { MAX_UPLOAD_FILE_BYTES, MAX_UPLOAD_TOTAL_BYTES, uploadTimeoutMs } from "~/services/api";
import { useAppStore } from "~/stores";
import type { Settings } from "~/types";

import { jsonResponse, mockFetch, storeToken } from "./helpers";

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

beforeEach(() => {
  storeToken();
  toastMock.warning.mockClear();
  useAppStore.setState({
    settings: {
      assistantId: "a1",
      assistants: [{ id: "a1", name: "A", tags: [] }],
      providers: [],
      favoriteModels: [],
      displaySetting: { sendOnEnter: true },
      searchServices: [],
      mcpServers: [],
      assistantTags: [],
    } as unknown as Settings,
  });
});

afterEach(() => {
  vi.useRealTimers();
});

/** A file that says it is [size] bytes without holding them. */
function fileOfSize(name: string, size: number, type = "application/pdf"): File {
  const file = new File(["%PDF-1.7 tiny"], name, { type });
  Object.defineProperty(file, "size", { value: size });
  return file;
}

describe("W15: uploads from a phone's browser", () => {
  test("a file over 20 MB is refused before it is sent, the others still go", async () => {
    const { requests, bodies } = mockFetch(() =>
      jsonResponse(200, { files: [{ id: 1, url: "/api/files/1", fileName: "small.pdf", mime: "application/pdf", size: 10 }] }),
    );
    const onAddParts = vi.fn();
    const { container } = render(
      <QueryClientProvider client={new QueryClient()}>
        <ChatInput
          value=""
          attachments={[]}
          draftKey="c1"
          ready
          onSend={vi.fn()}
          onValueChange={vi.fn()}
          onAddParts={onAddParts}
          onRemovePart={vi.fn()}
        />
      </QueryClientProvider>,
    );
    const input = container.querySelector('input[type="file"]') as HTMLInputElement;

    fireEvent.change(input, {
      target: { files: [fileOfSize("huge.pdf", MAX_UPLOAD_FILE_BYTES + 1), fileOfSize("small.pdf", 10)] },
    });

    await waitFor(() => expect(onAddParts).toHaveBeenCalledTimes(1));
    expect(toastMock.warning).toHaveBeenCalledTimes(1);
    expect(toastMock.warning.mock.calls[0][0]).toMatch(/huge\.pdf is over 20 MB/);
    expect(requests).toHaveLength(1);
    expect(bodies[0]).toContain('filename="small.pdf"');
    expect(bodies[0]).not.toContain("huge.pdf");
    // The input is emptied, so the same file can be picked again.
    expect(input.value).toBe("");
  });

  test("only files over 20 MB: nothing is sent", async () => {
    const { requests } = mockFetch(() => jsonResponse(200, { files: [] }));
    const { container } = render(
      <QueryClientProvider client={new QueryClient()}>
        <ChatInput
          value=""
          attachments={[]}
          draftKey="c1"
          ready
          onSend={vi.fn()}
          onValueChange={vi.fn()}
          onAddParts={vi.fn()}
          onRemovePart={vi.fn()}
        />
      </QueryClientProvider>,
    );

    fireEvent.change(container.querySelector('input[type="file"]') as HTMLInputElement, {
      target: { files: [fileOfSize("video.mp4", 25 * 1024 * 1024, "video/mp4")] },
    });

    await waitFor(() => expect(toastMock.warning).toHaveBeenCalledTimes(1));
    expect(requests).toHaveLength(0);
  });

  test("M7: files over 64 MB in all are refused before they are sent", async () => {
    const { requests } = mockFetch(() => jsonResponse(200, { files: [] }));
    const { container } = render(
      <QueryClientProvider client={new QueryClient()}>
        <ChatInput
          value=""
          attachments={[]}
          draftKey="c1"
          ready
          onSend={vi.fn()}
          onValueChange={vi.fn()}
          onAddParts={vi.fn()}
          onRemovePart={vi.fn()}
        />
      </QueryClientProvider>,
    );
    const each = 19 * 1024 * 1024;
    expect(4 * each).toBeGreaterThan(MAX_UPLOAD_TOTAL_BYTES);

    fireEvent.change(container.querySelector('input[type="file"]') as HTMLInputElement, {
      target: { files: [1, 2, 3, 4].map((n) => fileOfSize(`scan-${n}.pdf`, each)) },
    });

    await waitFor(() => expect(toastMock.warning).toHaveBeenCalledTimes(1));
    expect(toastMock.warning.mock.calls[0][0]).toMatch(/over 64 MB/);
    expect(requests).toHaveLength(0);
  });

  test("an upload gets a timeout sized for its bytes, not the 30 s of other requests", async () => {
    expect(uploadTimeoutMs(0)).toBe(60_000);
    expect(uploadTimeoutMs(20 * 1024 * 1024)).toBe(260_000);

    vi.useFakeTimers();
    mockFetch(() => new Promise<Response>(() => {}));
    const form = new FormData();
    form.append("files", fileOfSize("scan.pdf", 5 * 1024 * 1024));
    let outcome = "pending";
    void api.postMultipart("files/upload", form).then(
      () => (outcome = "sent"),
      (error: Error) => (outcome = error.message),
    );

    await vi.advanceTimersByTimeAsync(45_000);
    expect(outcome).toBe("pending");
    await vi.advanceTimersByTimeAsync(uploadTimeoutMs(5 * 1024 * 1024) - 45_000);
    expect(outcome).toMatch(/timed out/i);
  });
});

describe("W15: iOS safe areas", () => {
  const read = (path: string) => readFileSync(join(process.cwd(), path), "utf8");

  test("the page runs under the status bar and keeps its content clear of it", () => {
    expect(read("app/root.tsx")).toMatch(/name="viewport" content="[^"]*viewport-fit=cover/);
    const css = read("app/app.css");
    for (const side of ["top", "bottom", "left", "right"]) {
      expect(css).toContain(`env(safe-area-inset-${side})`);
    }
    const page = read("app/routes/conversations.tsx");
    expect(page).toMatch(/className="h-svh overflow-hidden safe-area-x"/);
    expect(page).toMatch(/SidebarInset className="safe-area-top safe-area-bottom/);
    const sidebar = read("app/components/ui/sidebar.tsx");
    // The phone-width sheet and (M6) the side column of wider screens (iPad, iPhone in landscape).
    expect(sidebar).toMatch(/safe-area-top safe-area-bottom safe-area-left w-\(--sidebar-width\)/);
    expect(sidebar).toMatch(/"safe-area-top safe-area-bottom",\s*side === "left" && "safe-area-left"/);
  });
});
