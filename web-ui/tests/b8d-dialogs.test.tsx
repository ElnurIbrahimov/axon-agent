import { readdirSync, readFileSync, statSync } from "node:fs";
import { join } from "node:path";

import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { beforeAll, describe, expect, test, vi } from "vitest";

vi.mock("sonner", () => ({
  toast: { error: vi.fn(), success: vi.fn(), loading: vi.fn(() => "t"), dismiss: vi.fn(), warning: vi.fn() },
  Toaster: () => null,
}));

import i18n from "~/i18n";
import { AppDialogs, confirmAction, promptText } from "~/components/app-dialogs";
import { ChatMessage } from "~/components/message/chat-message";

import { message, node } from "./helpers";

beforeAll(async () => {
  await i18n.changeLanguage("en-US");
});

function openDialog(): HTMLElement {
  const dialog = document.querySelector("[data-app-dialog]");
  if (!dialog) throw new Error("no dialog is open");
  return dialog as HTMLElement;
}

describe("W15: the page's own dialogs, not window.confirm / window.prompt", () => {
  test("a confirm answers true for its button and false for Cancel", async () => {
    render(<AppDialogs />);

    const yes = confirmAction({ title: "Delete this?", confirmLabel: "Delete", destructive: true });
    fireEvent.click(within(await waitFor(openDialog)).getByRole("button", { name: "Delete" }));
    await expect(yes).resolves.toBe(true);

    const no = confirmAction({ title: "Delete this?", confirmLabel: "Delete" });
    fireEvent.click(within(await waitFor(openDialog)).getByText("Cancel"));
    await expect(no).resolves.toBe(false);
    await waitFor(() => expect(document.querySelector("[data-app-dialog]")).toBeNull());
  });

  test("a prompt starts from its value, answers the trimmed text, or null when cancelled", async () => {
    render(<AppDialogs />);

    const named = promptText({ title: "Rename", label: "Folder name", defaultValue: "Work" });
    const field = await screen.findByLabelText("Folder name");
    expect((field as HTMLInputElement).value).toBe("Work");
    fireEvent.change(field, { target: { value: "  Trips  " } });
    fireEvent.click(within(openDialog()).getByRole("button", { name: "OK" }));
    await expect(named).resolves.toBe("Trips");

    const cancelled = promptText({ title: "New folder", label: "Folder name" });
    const empty = await screen.findByLabelText("Folder name");
    expect(within(openDialog()).getByRole("button", { name: "OK" }).hasAttribute("disabled")).toBe(true);
    fireEvent.change(empty, { target: { value: "x" } });
    fireEvent.click(within(openDialog()).getByText("Cancel"));
    await expect(cancelled).resolves.toBeNull();
  });

  test("two asks wait their turn", async () => {
    render(<AppDialogs />);

    const first = confirmAction({ title: "First?" });
    const second = confirmAction({ title: "Second?" });
    expect(await screen.findByText("First?")).toBeTruthy();
    fireEvent.click(within(openDialog()).getByRole("button", { name: "OK" }));
    await expect(first).resolves.toBe(true);
    expect(await screen.findByText("Second?")).toBeTruthy();
    fireEvent.click(within(openDialog()).getByText("Cancel"));
    await expect(second).resolves.toBe(false);
  });

  test("regenerating from his own message asks in the page first", async () => {
    const question = message("m1", "USER", "What is 2+2?");
    const onRegenerate = vi.fn(() => Promise.resolve());
    render(
      <>
        <ChatMessage node={node("n1", question)} message={question} onRegenerate={onRegenerate} />
        <AppDialogs />
      </>,
    );

    fireEvent.click(screen.getByLabelText("Regenerate"));
    fireEvent.click(within(await waitFor(openDialog)).getByText("Cancel"));
    await waitFor(() => expect(document.querySelector("[data-app-dialog]")).toBeNull());
    expect(onRegenerate).not.toHaveBeenCalled();

    fireEvent.click(screen.getByLabelText("Regenerate"));
    fireEvent.click(within(await waitFor(openDialog)).getByRole("button", { name: "Regenerate" }));
    await waitFor(() => expect(onRegenerate).toHaveBeenCalledWith("m1"));
  });

  test("deleting a message asks in the page first", async () => {
    const reply = message("m2", "ASSISTANT", "Four.");
    const onDelete = vi.fn(() => Promise.resolve());
    render(
      <>
        <ChatMessage node={node("n2", reply)} message={reply} onDelete={onDelete} />
        <AppDialogs />
      </>,
    );

    fireEvent.pointerDown(screen.getByLabelText("More actions"), { button: 0, ctrlKey: false });
    fireEvent.click(await screen.findByText("Delete"));
    const dialog = await waitFor(openDialog);
    expect(within(dialog).getByText("Delete this message?")).toBeTruthy();
    fireEvent.click(within(dialog).getByRole("button", { name: "Delete" }));

    await waitFor(() => expect(onDelete).toHaveBeenCalledWith("m2"));
  });

  test("nothing in the app calls window.confirm or window.prompt", () => {
    const offenders: string[] = [];
    const walk = (dir: string) => {
      for (const name of readdirSync(dir)) {
        const path = join(dir, name);
        if (statSync(path).isDirectory()) walk(path);
        else if (/\.(ts|tsx)$/.test(name)) {
          const text = readFileSync(path, "utf8").replace(/\/\/.*$/gm, "");
          if (/window\s*\.\s*(confirm|prompt)\s*\(|window\s*\n\s*\.(confirm|prompt)\(/.test(text)) {
            offenders.push(path);
          }
        }
      }
    };
    walk(join(process.cwd(), "app"));
    expect(offenders).toEqual([]);
  });
});
