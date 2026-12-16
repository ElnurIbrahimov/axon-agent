import * as React from "react";

import { fileTypeFromBuffer } from "file-type";
import {
  ArrowUp,
  ClockArrowUp,
  File,
  FileDown,
  Image,
  LoaderCircle,
  Mic,
  Plus,
  Square,
  Video,
  X,
  Zap,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { toast } from "sonner";

import { useCurrentAssistant } from "~/hooks/use-current-assistant";
import { ModelList } from "~/components/input/model-list";
import { ReasoningPickerButton } from "~/components/input/reasoning-picker";
import { SearchPickerButton } from "~/components/input/search-picker";
import { McpPickerButton } from "~/components/input/mcp-picker";
import { ExtensionPickerButton } from "~/components/input/extension-picker";
import { QueuePanel } from "~/components/input/queue-panel";
import { CrewToRow, useCrewMention } from "~/components/input/crew-mention";
import { useChatInputStore, useSettingsStore } from "~/stores";
import { Button } from "~/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { Textarea } from "~/components/ui/textarea";
import { removeDraftAttachment } from "~/lib/draft-attachments";
import { describeError } from "~/lib/error";
import { resolveFileUrl } from "~/lib/files";
import { cn } from "~/lib/utils";
import api, { MAX_UPLOAD_FILE_BYTES, MAX_UPLOAD_TOTAL_BYTES } from "~/services/api";
import type {
  ConversationDto,
  MessageQueueDto,
  UIMessagePart,
  UploadFilesResponseDto,
} from "~/types";

export interface ChatInputProps {
  value: string;
  attachments: UIMessagePart[];
  suggestions?: string[];
  conversation?: ConversationDto | null;
  draftKey?: string | null;
  ready?: boolean;
  disabled?: boolean;
  isGenerating?: boolean;
  isEditing?: boolean;
  onValueChange: (value: string) => void;
  onAddParts: (parts: UIMessagePart[]) => void;
  shouldDeleteFileOnRemove?: (part: UIMessagePart) => boolean;
  onRemovePart: (index: number, part: UIMessagePart) => Promise<void> | void;
  onSend: () => Promise<void> | void;
  onStop?: () => Promise<void> | void;
  onCancelEdit?: () => void;
  onSuggestionClick?: (suggestion: string) => void;
  onExportConversation?: (includeReasoning: boolean) => void;
  /**
   * While a reply runs: sends the typed note into the running task, as the phone's arrow does.
   * Without it the arrow only queues ([onSend] while generating: the phone sends it after the reply).
   */
  onSteer?: () => Promise<void> | void;
  /** The chat's queue: messages waiting to be sent after the running reply. */
  queue?: MessageQueueDto | null;
  onRemoveQueued?: (queuedId: string) => Promise<void> | void;
  onResumeQueue?: () => Promise<void> | void;
  className?: string;
}

/** What the composer's send controls do: send, stop, or (while a reply runs) steer, queue or send an edit. */
export type ComposerAction = "send" | "stop" | "steer" | "queue" | "send_edit";

const IMAGE_UPLOAD_ACCEPT = "image/*";

async function detectUploadFile(
  file: globalThis.File,
): Promise<{ allowed: boolean; mimeType: string }> {
  const buffer = await file.slice(0, 4100).arrayBuffer();
  const detected = await fileTypeFromBuffer(buffer);

  // No known magic bytes: a text file. Allowed, as text/plain, so the OS's MIME guess (.ts as
  // video/mp2t) does not stick to it.
  if (!detected) return { allowed: true, mimeType: "text/plain" };

  // An image, video or audio file: allowed, with the MIME its magic bytes show.
  if (
    detected.mime.startsWith("image/") ||
    detected.mime.startsWith("video/") ||
    detected.mime.startsWith("audio/")
  ) {
    return { allowed: true, mimeType: detected.mime };
  }

  // The common document formats are allowed.
  const ALLOWED_DOCUMENT_MIMES = new Set([
    "application/pdf",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  ]);
  if (ALLOWED_DOCUMENT_MIMES.has(detected.mime)) {
    return { allowed: true, mimeType: detected.mime };
  }

  // Any other known binary format (exe, zip...) is refused.
  return { allowed: false, mimeType: detected.mime };
}

function toMessagePart(
  file: UploadFilesResponseDto["files"][number],
): UIMessagePart {
  if (file.mime.startsWith("image/")) {
    return {
      type: "image",
      url: file.url,
      metadata: { fileId: file.id },
    };
  }

  if (file.mime.startsWith("video/")) {
    return {
      type: "video",
      url: file.url,
      metadata: { fileId: file.id },
    };
  }

  if (file.mime.startsWith("audio/")) {
    return {
      type: "audio",
      url: file.url,
      metadata: { fileId: file.id },
    };
  }

  return {
    type: "document",
    url: file.url,
    fileName: file.fileName,
    mime: file.mime,
    metadata: { fileId: file.id },
  };
}

function partLabel(part: UIMessagePart, t: (key: string) => string): string {
  switch (part.type) {
    case "document":
      return part.fileName;
    case "image":
      return t("chat.attachment_image");
    case "video":
      return t("chat.attachment_video");
    case "audio":
      return t("chat.attachment_audio");
    default:
      return t("chat.attachment_file");
  }
}

function partIcon(part: UIMessagePart) {
  switch (part.type) {
    case "image":
      return <Image className="size-3.5" />;
    case "video":
      return <Video className="size-3.5" />;
    case "audio":
      return <Mic className="size-3.5" />;
    case "document":
      return <File className="size-3.5" />;
    default:
      return <File className="size-3.5" />;
  }
}

function hasFilesInDataTransfer(dataTransfer: DataTransfer | null): boolean {
  if (!dataTransfer) return false;
  if (dataTransfer.files.length > 0) return true;
  return Array.from(dataTransfer.items).some((item) => item.kind === "file");
}

function ChatInputInner({
  value,
  attachments,
  suggestions = [],
  conversation = null,
  draftKey = null,
  ready = true,
  disabled = false,
  isGenerating = false,
  isEditing = false,
  onValueChange,
  onAddParts,
  shouldDeleteFileOnRemove,
  onRemovePart,
  onSend,
  onStop,
  onCancelEdit,
  onSuggestionClick,
  onExportConversation,
  onSteer,
  queue = null,
  onRemoveQueued,
  onResumeQueue,
  className,
}: ChatInputProps) {
  const { t } = useTranslation("input");
  const sendOnEnter = useSettingsStore(
    (state) => state.settings?.displaySetting.sendOnEnter ?? true,
  );
  const pasteLongTextAsFile = useSettingsStore(
    (state) => state.settings?.displaySetting.pasteLongTextAsFile ?? false,
  );
  const pasteLongTextThreshold = useSettingsStore(
    (state) => state.settings?.displaySetting.pasteLongTextThreshold ?? 1000,
  );
  const { currentAssistant, settings } = useCurrentAssistant();
  const draftModelId = useChatInputStore((state) =>
    draftKey ? state.drafts[draftKey]?.chatModelId : undefined,
  );
  const chatModelId = conversation ? (conversation.chatModelId ?? null) : (draftModelId ?? null);

  const quickMessages = React.useMemo(() => {
    const ids = currentAssistant?.quickMessageIds;
    const allQuickMessages = settings?.quickMessages ?? [];
    if (!Array.isArray(ids) || ids.length === 0 || allQuickMessages.length === 0) {
      return [] as QuickMessageOption[];
    }
    const idSet = new Set(ids);
    return allQuickMessages
      .filter((qm) => idSet.has(qm.id))
      .map((qm) => ({
        title: qm.title.trim() || t("chat.quick_message_default_title"),
        content: qm.content.trim(),
      }))
      .filter((item): item is QuickMessageOption => item.content.length > 0);
  }, [currentAssistant?.quickMessageIds, settings?.quickMessages, t]);

  const imageInputRef = React.useRef<HTMLInputElement | null>(null);
  const fileInputRef = React.useRef<HTMLInputElement | null>(null);
  const textareaRef = React.useRef<HTMLTextAreaElement | null>(null);
  // Crew: the `@` palette over the chat's members (or a 1:1 chat's crew).
  const {
    palette: mentionPalette,
    onKeyDown: mentionKeyDown,
    track: trackCaret,
  } = useCrewMention({ crew: conversation?.crew, value, onValueChange, textareaRef });
  const [submitting, setSubmitting] = React.useState(false);
  const [uploading, setUploading] = React.useState(false);
  const [uploadMenuOpen, setUploadMenuOpen] = React.useState(false);
  const [error, setError] = React.useState<string | null>(null);
  const [dragActive, setDragActive] = React.useState(false);
  const dragDepthRef = React.useRef(0);

  const isEmpty = value.trim().length === 0 && attachments.length === 0;

  const canStop = ready && Boolean(onStop) && isGenerating && !disabled;
  const canSend = ready && !isGenerating && !disabled && !isEmpty;
  // While a reply runs, typed text goes into the task (steer), after the reply (queue), or, for an
  // open edit, is sent at once: the round button stays Stop, as on the phone.
  const canFollowUp = ready && isGenerating && !disabled && !isEmpty;
  const textOnly = attachments.length === 0;
  const canUpload =
    ready && !disabled && !isGenerating && !uploading && !submitting;
  const canSwitchModel =
    ready && !disabled && !isGenerating && !uploading && !submitting;
  const canUseQuickMessage = ready && !disabled && !uploading && !submitting;
  const actionDisabled = submitting || uploading || (!canStop && !canSend);

  React.useEffect(() => {
    if (!canUpload) {
      setUploadMenuOpen(false);
      setDragActive(false);
      dragDepthRef.current = 0;
    }
  }, [canUpload]);

  const uploadFiles = React.useCallback(
    async (fileList: FileList | globalThis.File[] | null) => {
      if (!ready || !fileList || fileList.length === 0) {
        return;
      }

      // The phone refuses a file over 20 MB: say so now, not after sending it.
      const allFiles = Array.from(fileList).filter((file) => {
        if (file.size <= MAX_UPLOAD_FILE_BYTES) return true;
        toast.warning(`${file.name} is over 20 MB, the most the phone takes. It was not added.`);
        return false;
      });
      if (allFiles.length === 0) return;
      // ...and refuses an upload over 64 MB in all, after sending it all.
      const totalBytes = allFiles.reduce((sum, file) => sum + file.size, 0);
      if (totalBytes > MAX_UPLOAD_TOTAL_BYTES) {
        toast.warning(
          "These files come to over 64 MB, the most the phone takes in one upload. Add fewer at a time.",
        );
        return;
      }
      const results = await Promise.all(
        allFiles.map(async (f) => ({ file: f, ...(await detectUploadFile(f)) })),
      );
      const uploadableFiles = results.filter((r) => r.allowed);
      const skippedFiles = results.filter((r) => !r.allowed);

      if (skippedFiles.length > 0) {
        toast.warning(
          t("chat.unsupported_file_skipped", { count: skippedFiles.length }),
        );
      }

      if (uploadableFiles.length === 0) {
        return;
      }

      const formData = new FormData();
      uploadableFiles.forEach(({ file, mimeType }) => {
        // The MIME from the magic bytes replaces the browser's file.type, which differs by platform.
        const safeFile =
          file.type !== mimeType
            ? new globalThis.File([file], file.name, { type: mimeType })
            : file;
        formData.append("files", safeFile, safeFile.name);
      });

      setUploading(true);
      setError(null);
      try {
        const response = await api.postMultipart<UploadFilesResponseDto>(
          "files/upload",
          formData,
        );
        const parts = response.files.map(toMessagePart);
        onAddParts(parts);
      } catch (uploadError) {
        setError(describeError(uploadError, t("chat.upload_failed")));
      } finally {
        setUploading(false);
      }
    },
    [onAddParts, ready, t],
  );

  const runAction = React.useCallback(
    async (action: ComposerAction) => {
      if (submitting || uploading) return;
      setSubmitting(true);
      setError(null);
      try {
        if (action === "stop") await onStop?.();
        else if (action === "steer") await onSteer?.();
        else await onSend();
      } catch (submitError) {
        const message = describeError(submitError, t("chat.send_failed"));
        if (message) setError(message);
      } finally {
        setSubmitting(false);
      }
    },
    [onSend, onSteer, onStop, submitting, t, uploading],
  );

  const handlePrimaryAction = React.useCallback(async () => {
    if (actionDisabled) {
      return;
    }
    if (canStop) {
      await runAction("stop");
      return;
    }
    if (canSend) {
      await runAction("send");
    }
  }, [actionDisabled, canSend, canStop, runAction]);

  const handleTextChange = React.useCallback(
    (event: React.ChangeEvent<HTMLTextAreaElement>) => {
      onValueChange(event.target.value);
      trackCaret(event.target);
      if (error) {
        setError(null);
      }
    },
    [error, onValueChange, trackCaret],
  );

  const handleQuickMessageSelect = React.useCallback(
    (content: string) => {
      if (!canUseQuickMessage || !content) {
        return;
      }

      const needLineBreak = value.length > 0 && !value.endsWith("\n");
      onValueChange(`${value}${needLineBreak ? "\n" : ""}${content}`);
      if (error) {
        setError(null);
      }
      textareaRef.current?.focus();
    },
    [canUseQuickMessage, error, onValueChange, value],
  );

  const handleSuggestionSelect = React.useCallback(
    (suggestion: string) => {
      if (!canUseQuickMessage || !suggestion) {
        return;
      }

      onSuggestionClick?.(suggestion);
      if (error) {
        setError(null);
      }
      textareaRef.current?.focus();
    },
    [canUseQuickMessage, error, onSuggestionClick],
  );

  const handleKeyDown = React.useCallback(
    (event: React.KeyboardEvent<HTMLTextAreaElement>) => {
      if (mentionKeyDown(event)) return;
      if (event.key !== "Enter") return;
      if (event.nativeEvent.isComposing) return;

      // sendOnEnter = true: Enter sends, Shift+Enter is a new line; false: the other way round.
      const shouldSend = sendOnEnter ? !event.shiftKey : event.shiftKey;
      if (!shouldSend) return;

      event.preventDefault();
      // During a reply the key never stops it: it queues the text for after the reply (or sends an
      // open edit), as the phone's keyboard does.
      if (isGenerating) {
        if (canFollowUp) void runAction(isEditing ? "send_edit" : "queue");
        return;
      }
      void handlePrimaryAction();
    },
    [canFollowUp, handlePrimaryAction, isEditing, isGenerating, mentionKeyDown, runAction, sendOnEnter],
  );

  const handleUploadInputChange = React.useCallback(
    async (event: React.ChangeEvent<HTMLInputElement>) => {
      // Read before the await: React clears currentTarget once the handler has returned, and the
      // reset threw, so picking the same file again did nothing.
      const input = event.currentTarget;
      await uploadFiles(input.files);
      input.value = "";
    },
    [uploadFiles],
  );

  const handlePaste = React.useCallback(
    async (event: React.ClipboardEvent<HTMLTextAreaElement>) => {
      if (!canUpload) return;

      // A long pasted text becomes a file.
      if (pasteLongTextAsFile) {
        const text = event.clipboardData.getData("text/plain");
        if (text.length > pasteLongTextThreshold) {
          event.preventDefault();
          const file = new globalThis.File([text], "pasted_text.txt", {
            type: "text/plain",
          });
          toast.info(t("chat.long_text_as_file"));
          void uploadFiles([file]);
          return;
        }
      }

      const files = Array.from(event.clipboardData.items)
        .filter((item) => item.kind === "file")
        .map((item) => item.getAsFile())
        .filter((file): file is globalThis.File => file !== null);

      if (files.length === 0) {
        return;
      }

      event.preventDefault();
      void uploadFiles(files);
    },
    [canUpload, pasteLongTextAsFile, pasteLongTextThreshold, t, uploadFiles],
  );

  const handleDragEnter = React.useCallback(
    (event: React.DragEvent<HTMLDivElement>) => {
      if (!canUpload || !hasFilesInDataTransfer(event.dataTransfer)) return;
      event.preventDefault();
      event.stopPropagation();
      dragDepthRef.current += 1;
      setDragActive(true);
    },
    [canUpload],
  );

  const handleDragOver = React.useCallback(
    (event: React.DragEvent<HTMLDivElement>) => {
      if (!canUpload || !hasFilesInDataTransfer(event.dataTransfer)) return;
      event.preventDefault();
      event.stopPropagation();
      event.dataTransfer.dropEffect = "copy";
      if (!dragActive) {
        setDragActive(true);
      }
    },
    [canUpload, dragActive],
  );

  const handleDragLeave = React.useCallback(
    (event: React.DragEvent<HTMLDivElement>) => {
      event.preventDefault();
      event.stopPropagation();
      dragDepthRef.current = Math.max(0, dragDepthRef.current - 1);
      if (dragDepthRef.current === 0) {
        setDragActive(false);
      }
    },
    [],
  );

  const handleDrop = React.useCallback(
    async (event: React.DragEvent<HTMLDivElement>) => {
      if (!hasFilesInDataTransfer(event.dataTransfer)) return;
      event.preventDefault();
      event.stopPropagation();
      dragDepthRef.current = 0;
      setDragActive(false);
      if (!canUpload) return;
      await uploadFiles(event.dataTransfer.files);
    },
    [canUpload, uploadFiles],
  );

  const sendHint = sendOnEnter
    ? t("chat.send_hint_enter")
    : t("chat.send_hint_newline");
  const placeholder = ready
    ? t("chat.placeholder_ready")
    : t("chat.placeholder_not_ready");

  return (
    <div
      className={cn(
        "bg-background/95 backdrop-blur supports-backdrop-filter:bg-background/60",
        className,
      )}
    >
      <div className="mx-auto w-full max-w-3xl px-4 py-4">
        <div
          className={cn(
            "relative flex flex-col gap-2 rounded-3xl border border-border/60 bg-muted/50 p-2.5 transition-colors focus-within:border-border",
            dragActive &&
              "border-primary/40 bg-primary/5 ring-2 ring-primary/30",
          )}
          onDragEnter={handleDragEnter}
          onDragOver={handleDragOver}
          onDragLeave={handleDragLeave}
          onDrop={(event) => {
            void handleDrop(event);
          }}
        >
          {dragActive ? (
            <div className="pointer-events-none absolute inset-0 z-20 flex items-center justify-center rounded-3xl border-2 border-dashed border-primary/50 bg-background/80 px-4 text-center text-sm font-medium text-primary">
              {t("chat.drop_to_upload")}
            </div>
          ) : null}
          {isEditing ? (
            <div className="flex items-center justify-between rounded-xl border border-primary/30 bg-primary/5 px-3 py-2 text-xs">
              <span className="text-primary">{t("chat.editing_tip")}</span>
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-6 px-2 text-xs"
                onClick={onCancelEdit}
                disabled={submitting || uploading}
              >
                {t("chat.cancel_edit")}
              </Button>
            </div>
          ) : null}

          {queue && queue.messages.length > 0 && onRemoveQueued && onResumeQueue ? (
            <QueuePanel queue={queue} onRemove={onRemoveQueued} onResume={onResumeQueue} />
          ) : null}

          {suggestions.length > 0 ? (
            <div className="flex gap-2 overflow-x-auto rounded-lg px-1 py-1">
              {suggestions.map((suggestion, index) => (
                <button
                  key={`${suggestion}-${index}`}
                  type="button"
                  disabled={!canUseQuickMessage}
                  className={cn(
                    "shrink-0 rounded-lg border bg-background px-3 py-1 text-xs text-foreground transition-colors hover:bg-muted disabled:cursor-not-allowed disabled:opacity-50",
                  )}
                  onClick={() => {
                    handleSuggestionSelect(suggestion);
                  }}
                >
                  {suggestion}
                </button>
              ))}
            </div>
          ) : null}

          {attachments.length > 0 ? (
            <div className="flex flex-wrap gap-2 px-2 pt-1">
              {attachments.map((part, index) => {
                const key = `${part.type}-${index}`;
                return (
                  <div
                    key={key}
                    className="group inline-flex max-w-[220px] items-center gap-1 rounded-full border bg-background/80 px-2 py-1 text-xs"
                  >
                    {part.type === "image" ? (
                      <img
                        alt="upload"
                        className="size-5 rounded object-cover"
                        src={resolveFileUrl(part.url)}
                      />
                    ) : (
                      partIcon(part)
                    )}
                    <span className="truncate">{partLabel(part, t)}</span>
                    <button
                      className="rounded p-0.5 text-muted-foreground hover:bg-muted hover:text-foreground"
                      onClick={async () => {
                        if (!ready || disabled || isGenerating || submitting)
                          return;

                        await removeDraftAttachment({
                          part,
                          index,
                          deleteUpload: shouldDeleteFileOnRemove?.(part) ?? true,
                          removePart: onRemovePart,
                          onError: setError,
                          fallbackError: t("chat.delete_attachment_failed"),
                        });
                      }}
                      type="button"
                    >
                      <X className="size-3" />
                    </button>
                  </div>
                );
              })}
            </div>
          ) : null}

          {/* Only this draft's own chat says who is in its crew: right after a switch the page still
              holds the chat it left, and judging the new draft's target against that crew wiped it. */}
          {draftKey ? (
            <CrewToRow
              crew={conversation?.id === draftKey ? conversation?.crew : undefined}
              draftKey={draftKey}
              disabled={!ready || disabled}
            />
          ) : null}
          {mentionPalette}
          <Textarea
            ref={textareaRef}
            value={value}
            onChange={handleTextChange}
            onKeyDown={handleKeyDown}
            onSelect={(event) => trackCaret(event.currentTarget)}
            onPaste={(event) => {
                void handlePaste(event);
              }}
            placeholder={placeholder}
            disabled={!ready || disabled}
            className="min-h-[64px] max-h-[200px] resize-none border-0 bg-transparent dark:bg-transparent p-2 text-sm shadow-none focus-visible:ring-0"
            rows={2}
          />
          <div className="flex items-center justify-between gap-2">
            <div className="flex min-w-0 flex-wrap items-center gap-0.5">
              <DropdownMenu
                open={uploadMenuOpen}
                onOpenChange={setUploadMenuOpen}
              >
                <input
                  ref={fileInputRef}
                  className="hidden"
                  multiple
                  onChange={handleUploadInputChange}
                  type="file"
                />
                <input
                  ref={imageInputRef}
                  accept={IMAGE_UPLOAD_ACCEPT}
                  className="hidden"
                  multiple
                  onChange={handleUploadInputChange}
                  type="file"
                />
                <DropdownMenuTrigger asChild>
                  <Button
                    variant="ghost"
                    size="icon"
                    disabled={!canUpload}
                    className="size-8 rounded-full text-muted-foreground hover:text-foreground"
                  >
                    <Plus
                      className={cn(
                        "size-4 transition-transform",
                        uploadMenuOpen && "rotate-45",
                      )}
                    />
                  </Button>
                </DropdownMenuTrigger>
                <DropdownMenuContent
                  className="min-w-36"
                  side="top"
                  align="start"
                >
                  <DropdownMenuItem
                    onClick={() => {
                      imageInputRef.current?.click();
                    }}
                  >
                    <Image className="size-4" />
                    {t("chat.upload_image")}
                  </DropdownMenuItem>
                  <DropdownMenuItem
                    onClick={() => {
                      fileInputRef.current?.click();
                    }}
                  >
                    <File className="size-4" />
                    {t("chat.upload_document")}
                  </DropdownMenuItem>
                  {onExportConversation && (
                    <DropdownMenuItem
                      onClick={() => {
                        onExportConversation(false);
                      }}
                    >
                      <FileDown className="size-4" />
                      {t("chat.export_conversation")}
                    </DropdownMenuItem>
                  )}
                  {onExportConversation && (
                    <DropdownMenuItem
                      onClick={() => {
                        onExportConversation(true);
                      }}
                    >
                      <FileDown className="size-4" />
                      {t("chat.export_conversation_with_reasoning")}
                    </DropdownMenuItem>
                  )}
                </DropdownMenuContent>
              </DropdownMenu>
              <SearchPickerButton disabled={!canSwitchModel} chatModelId={chatModelId} />
              <McpPickerButton disabled={!canSwitchModel} />
              <ExtensionPickerButton
                conversation={conversation}
                draftKey={draftKey}
                disabled={!canSwitchModel}
              />
              <QuickMessageButton
                quickMessages={quickMessages}
                disabled={!canUseQuickMessage}
                onSelect={handleQuickMessageSelect}
              />
            </div>
            <div className="flex min-w-0 shrink-0 items-center gap-0.5 sm:gap-1">
              <ModelList
                disabled={!canSwitchModel}
                className="max-w-[120px] sm:max-w-56"
                conversation={conversation}
                draftKey={draftKey}
              />
              <ReasoningPickerButton disabled={!canSwitchModel} chatModelId={chatModelId} />
              {canFollowUp && isEditing ? (
                <Button
                  aria-label="Send the edit"
                  title="Send the edit"
                  onClick={() => void runAction("send_edit")}
                  disabled={submitting || uploading}
                  size="icon"
                  className="size-9 shrink-0 rounded-full bg-primary text-primary-foreground hover:bg-primary/90"
                >
                  <ArrowUp className="size-4" />
                </Button>
              ) : null}
              {canFollowUp && !isEditing ? (
                <Button
                  aria-label="Send after this reply"
                  title="Send after this reply"
                  onClick={() => void runAction("queue")}
                  disabled={submitting || uploading}
                  size="icon"
                  variant="ghost"
                  className="size-9 shrink-0 rounded-full"
                >
                  <ClockArrowUp className="size-4" />
                </Button>
              ) : null}
              {canFollowUp && !isEditing && onSteer && textOnly ? (
                <Button
                  aria-label="Send into the running task"
                  title="Send into the running task"
                  onClick={() => void runAction("steer")}
                  disabled={submitting || uploading}
                  size="icon"
                  className="size-9 shrink-0 rounded-full bg-primary text-primary-foreground hover:bg-primary/90"
                >
                  <ArrowUp className="size-4" />
                </Button>
              ) : null}
              <Button
                aria-label={canStop ? "Stop the reply" : "Send"}
                title={sendHint}
                onClick={() => {
                  void handlePrimaryAction();
                }}
                disabled={actionDisabled}
                size="icon"
                className={cn(
                  "size-9 shrink-0 rounded-full",
                  isGenerating && !submitting
                    ? "bg-destructive text-destructive-foreground hover:bg-destructive/90"
                    : "bg-primary text-primary-foreground hover:bg-primary/90",
                )}
              >
                {submitting || uploading ? (
                  <LoaderCircle className="size-4 animate-spin" />
                ) : isGenerating ? (
                  <Square className="size-4" />
                ) : (
                  <ArrowUp className="size-4" />
                )}
              </Button>
            </div>
          </div>
        </div>
        <p className="sr-only">
          {sendHint}
        </p>
        {error ? (
          <p className="mt-1 text-center text-xs text-destructive">{error}</p>
        ) : null}
      </div>
    </div>
  );
}

export const ChatInput = React.memo(ChatInputInner);
ChatInput.displayName = "ChatInput";

type QuickMessageOption = {
  title: string;
  content: string;
};

interface QuickMessageButtonProps {
  quickMessages: QuickMessageOption[];
  disabled?: boolean;
  onSelect: (content: string) => void;
}

function QuickMessageButton({
  quickMessages,
  disabled = false,
  onSelect,
}: QuickMessageButtonProps) {
  if (quickMessages.length === 0) {
    return null;
  }

  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          size="icon"
          disabled={disabled}
          className="size-8 rounded-full text-muted-foreground hover:text-foreground"
        >
          <Zap className="size-4" />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent className="w-[min(92vw,20rem)] max-h-64 overflow-y-auto" side="top" align="start">
        {quickMessages.map((quickMessage, index) => {
          const key = `${quickMessage.title}-${index}`;
          return (
            <DropdownMenuItem
              key={key}
              className="items-start"
              onClick={() => {
                onSelect(quickMessage.content);
              }}
            >
              <div className="min-w-0">
                <div className="truncate text-sm font-medium">
                  {quickMessage.title}
                </div>
                <div className="text-muted-foreground mt-0.5 line-clamp-2 text-xs">
                  {quickMessage.content}
                </div>
              </div>
            </DropdownMenuItem>
          );
        })}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
