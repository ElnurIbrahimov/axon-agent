import * as React from "react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";

import {
  ArrowDown,
  ArrowUp,
  ChevronLeft,
  ChevronRight,
  Clock3,
  Copy,
  Ellipsis,
  FileDown,
  GitFork,
  Pencil,
  RefreshCw,
  Star,
  Trash2,
  Wallet,
  Zap,
} from "lucide-react";

import { useSettingsStore } from "~/stores";
import type {
  AssistantProfile,
  MessageDto,
  MessageNodeDto,
  ProviderModel,
  CostDto,
  TokenUsage,
  ToolApprovalHandler,
  UIMessagePart,
} from "~/types";

import { confirmAction } from "~/components/app-dialogs";
import { copyTextToClipboard } from "~/lib/clipboard";
import { memberName, passOf, speakerOf } from "~/lib/crew";
import { toastError } from "~/lib/error";
import { convertMessageToMarkdown, downloadMarkdown } from "~/lib/export-markdown";
import { cn } from "~/lib/utils";
import { Button } from "~/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "~/components/ui/dropdown-menu";
import { ChatMessageAnnotationsRow } from "./chat-message-annotations";
import { ChatMessageAvatarRow } from "./chat-message-avatar-row";
import {
  CrewMindChange,
  CrewPassChip,
  CrewProposal,
  CrewReactionRow,
  CrewSpeakerHeader,
  CrewSplitCard,
  CrewTurnStubs,
  SenderLine,
  TeamProofRow,
  useCrew,
} from "./crew";
import { MessageParts } from "./message-part";
import {
  formatCost,
  messageExtras,
  PlanCard,
  ReflectionCard,
  SteerNotes,
  StopMarker,
  TranslationBlock,
} from "./message-extras";

interface ChatMessageProps {
  node: MessageNodeDto;
  message: MessageDto;
  loading?: boolean;
  isLastMessage?: boolean;
  assistant?: AssistantProfile | null;
  model?: ProviderModel | null;
  onEdit?: (message: MessageDto) => void | Promise<void>;
  onRegenerate?: (messageId: string) => void | Promise<void>;
  onSelectBranch?: (nodeId: string, selectIndex: number) => void | Promise<void>;
  onDelete?: (messageId: string) => void | Promise<void>;
  onFork?: (messageId: string) => void | Promise<void>;
  onToolApproval?: ToolApprovalHandler;
  /** Stars or unstars the message's node, as the app's "Add favorite" / "Remove favorite". */
  onToggleFavorite?: (nodeId: string, favorite: boolean) => void | Promise<void>;
}

function hasRenderablePart(part: UIMessagePart): boolean {
  switch (part.type) {
    case "text":
      return part.text.trim().length > 0;
    case "image":
    case "video":
    case "audio":
      return part.url.trim().length > 0;
    case "document":
      return part.url.trim().length > 0 || part.fileName.trim().length > 0;
    case "reasoning":
      return part.reasoning.trim().length > 0;
    case "tool":
    case "server_tool":
    case "subagent_result":
      return true;
    default:
      // An unknown type still draws an "unsupported content" line.
      return true;
  }
}

function formatPartForCopy(part: UIMessagePart, t: TFunction): string | null {
  switch (part.type) {
    case "text":
      return part.text;
    case "image":
      return `[${t("chat_message.copy_image")}] ${part.url}`;
    case "video":
      return `[${t("chat_message.copy_video")}] ${part.url}`;
    case "audio":
      return `[${t("chat_message.copy_audio")}] ${part.url}`;
    case "document":
      return `[${t("chat_message.copy_document")}] ${part.fileName}`;
    case "reasoning":
      return part.reasoning;
    case "tool":
    case "server_tool":
      return `[${t("chat_message.copy_tool")}] ${part.toolName}`;
    case "subagent_result":
      return `[${part.label}] ${part.result ?? part.error ?? part.status}`;
    default:
      return null;
  }
}

function buildCopyText(parts: UIMessagePart[], t: TFunction): string {
  return parts
    .map((part) => formatPartForCopy(part, t))
    .filter((value): value is string => Boolean(value && value.trim().length > 0))
    .join("\n\n")
    .trim();
}

function hasEditableContent(parts: UIMessagePart[]): boolean {
  return parts.some(
    (part) =>
      part.type === "text" ||
      part.type === "image" ||
      part.type === "video" ||
      part.type === "audio" ||
      part.type === "document",
  );
}

function formatNumber(value: number): string {
  return new Intl.NumberFormat().format(value);
}

function getDurationMs(createdAt: string, finishedAt?: string | null): number | null {
  const start = Date.parse(createdAt);
  if (Number.isNaN(start)) return null;

  const end = finishedAt ? Date.parse(finishedAt) : Date.now();
  if (Number.isNaN(end) || end <= start) return null;

  return end - start;
}

function getNerdStats(
  usage: TokenUsage,
  createdAt: string,
  finishedAt: string | null | undefined,
  t: TFunction,
  cost?: CostDto | null,
) {
  const stats: Array<{ key: string; icon: React.ReactNode; label: string }> = [];

  stats.push({
    key: "prompt",
    icon: <ArrowUp className="size-3" />,
    label:
      usage.cachedTokens > 0
        ? t("chat_message.prompt_tokens_with_cache", {
            promptTokens: formatNumber(usage.promptTokens),
            cachedTokens: formatNumber(usage.cachedTokens),
          })
        : t("chat_message.prompt_tokens", {
            promptTokens: formatNumber(usage.promptTokens),
          }),
  });

  stats.push({
    key: "completion",
    icon: <ArrowDown className="size-3" />,
    label: t("chat_message.completion_tokens", {
      completionTokens: formatNumber(usage.completionTokens),
    }),
  });

  const durationMs = getDurationMs(createdAt, finishedAt);
  if (durationMs && usage.completionTokens > 0) {
    const durationSeconds = durationMs / 1000;
    const tps = usage.completionTokens / durationSeconds;

    stats.push({
      key: "speed",
      icon: <Zap className="size-3" />,
      label: t("chat_message.tokens_per_second", {
        value: tps.toFixed(1),
      }),
    });

    stats.push({
      key: "duration",
      icon: <Clock3 className="size-3" />,
      label: t("chat_message.duration_seconds", {
        value: durationSeconds.toFixed(1),
      }),
    });
  }

  if (cost) {
    stats.push({
      key: "cost",
      icon: <Wallet className="size-3" />,
      label: formatCost(cost),
    });
  }

  return stats;
}

function parseToolOutputJson(text: string): unknown {
  const trimmed = text.trim();
  if (!trimmed) return null;

  try {
    return JSON.parse(trimmed);
  } catch {
    // Some models wrap JSON in fenced blocks.
    const fenced = trimmed.match(/^```(?:json)?\s*([\s\S]*?)\s*```$/i);
    if (!fenced) return null;
    try {
      return JSON.parse(fenced[1]);
    } catch {
      return null;
    }
  }
}

function buildCitationUrlMap(parts: UIMessagePart[]): Map<string, string> {
  const map = new Map<string, string>();

  parts.forEach((part) => {
    if (part.type !== "tool" || part.toolName !== "search_web") return;
    const outputText = part.output
      .filter((outputPart): outputPart is { type: "text"; text: string } => outputPart.type === "text")
      .map((outputPart) => outputPart.text)
      .join("\n");
    const parsed = parseToolOutputJson(outputText);
    if (!parsed || typeof parsed !== "object") return;
    const items = (parsed as { items?: unknown }).items;
    if (!Array.isArray(items)) return;

    items.forEach((item) => {
      if (!item || typeof item !== "object") return;
      const id = String((item as { id?: unknown }).id ?? "").trim();
      const url = String((item as { url?: unknown }).url ?? "").trim();
      if (!id || !url) return;
      if (!map.has(id)) {
        map.set(id, url);
      }
    });
  });

  return map;
}

const ChatMessageActionsRow = React.memo(({
  node,
  message,
  loading,
  alignRight,
  onEdit,
  onRegenerate,
  onSelectBranch,
  onDelete,
  onFork,
  onToggleFavorite,
}: {
  node: MessageNodeDto;
  message: MessageDto;
  loading: boolean;
  alignRight: boolean;
  onEdit?: (message: MessageDto) => void | Promise<void>;
  onRegenerate?: (messageId: string) => void | Promise<void>;
  onSelectBranch?: (nodeId: string, selectIndex: number) => void | Promise<void>;
  onDelete?: (messageId: string) => void | Promise<void>;
  onFork?: (messageId: string) => void | Promise<void>;
  onToggleFavorite?: (nodeId: string, favorite: boolean) => void | Promise<void>;
}) => {
  const { t } = useTranslation("message");
  const [regenerating, setRegenerating] = React.useState(false);
  const [switchingBranch, setSwitchingBranch] = React.useState(false);
  const [deleting, setDeleting] = React.useState(false);
  const [forking, setForking] = React.useState(false);

  const handleCopy = React.useCallback(async () => {
    const text = buildCopyText(message.parts, t);
    if (!text) return;

    try {
      await copyTextToClipboard(text);
    } catch {
      // Ignore copy failures to keep action row interaction uninterrupted.
    }
  }, [message.parts, t]);

  const handleRegenerate = React.useCallback(async () => {
    if (!onRegenerate) return;

    if (message.role === "USER") {
      const confirmed = await confirmAction({
        title: t("chat_message.regenerate_from_user_confirm"),
        confirmLabel: t("chat_message.regenerate"),
      });
      if (!confirmed) return;
    }

    setRegenerating(true);
    try {
      await onRegenerate(message.id);
    } catch (error) {
      toastError(error, "Could not regenerate the reply.");
    } finally {
      setRegenerating(false);
    }
  }, [message.id, message.role, onRegenerate, t]);

  const handleSwitchBranch = React.useCallback(
    async (selectIndex: number) => {
      if (!onSelectBranch) return;
      if (selectIndex < 0 || selectIndex > node.messages.length - 1) return;
      if (selectIndex === node.selectIndex) return;

      setSwitchingBranch(true);
      try {
        await onSelectBranch(node.id, selectIndex);
      } catch (error) {
        toastError(error, "Could not switch to that version.");
      } finally {
        setSwitchingBranch(false);
      }
    },
    [node.id, node.messages.length, node.selectIndex, onSelectBranch],
  );

  const handleDelete = React.useCallback(async () => {
    if (!onDelete) return;

    const confirmed = await confirmAction({
      title: t("chat_message.delete_confirm"),
      confirmLabel: t("chat_message.delete"),
      destructive: true,
    });
    if (!confirmed) return;

    setDeleting(true);
    try {
      await onDelete(message.id);
    } catch (error) {
      toastError(error, "Could not delete the message.");
    } finally {
      setDeleting(false);
    }
  }, [message.id, onDelete, t]);

  const handleFork = React.useCallback(async () => {
    if (!onFork) return;

    setForking(true);
    try {
      await onFork(message.id);
    } catch (error) {
      toastError(error, "Could not create the fork.");
    } finally {
      setForking(false);
    }
  }, [message.id, onFork]);

  const handleToggleFavorite = React.useCallback(async () => {
    if (!onToggleFavorite) return;
    try {
      await onToggleFavorite(node.id, !node.isFavorite);
    } catch (error) {
      toastError(error, "Could not change the favorite.");
    }
  }, [node.id, node.isFavorite, onToggleFavorite]);

  const canSwitchBranch = Boolean(onSelectBranch) && node.messages.length > 1;
  const canEdit =
    Boolean(onEdit) &&
    (message.role === "USER" || message.role === "ASSISTANT") &&
    hasEditableContent(message.parts);
  const actionDisabled = loading || switchingBranch || regenerating || deleting || forking;

  return (
    <div
      className={cn(
        "flex w-full items-center gap-1",
        alignRight ? "justify-end" : "justify-start",
      )}
    >
      <Button
        aria-label={t("chat_message.copy_message")}
        disabled={actionDisabled}
        onClick={() => {
          void handleCopy();
        }}
        size="icon-xs"
        title={t("chat_message.copy")}
        type="button"
        variant="ghost"
      >
        <Copy className="size-3.5" />
      </Button>

      {canEdit && (
        <Button
          aria-label={t("chat_message.edit_message")}
          disabled={actionDisabled}
          onClick={() => {
            void onEdit?.(message);
          }}
          size="icon-xs"
          title={t("chat_message.edit")}
          type="button"
          variant="ghost"
        >
          <Pencil className="size-3.5" />
        </Button>
      )}

      {onRegenerate && (
        <Button
          aria-label={t("chat_message.regenerate")}
          disabled={actionDisabled}
          onClick={() => {
            void handleRegenerate();
          }}
          size="icon-xs"
          title={t("chat_message.regenerate")}
          type="button"
          variant="ghost"
        >
          <RefreshCw className={cn("size-3.5", regenerating && "animate-spin")} />
        </Button>
      )}

      {canSwitchBranch && (
        <>
          <Button
            aria-label={t("chat_message.previous_branch")}
            disabled={actionDisabled || node.selectIndex <= 0}
            onClick={() => {
              void handleSwitchBranch(node.selectIndex - 1);
            }}
            size="icon-xs"
            title={t("chat_message.previous_branch")}
            type="button"
            variant="ghost"
          >
            <ChevronLeft className="size-3.5" />
          </Button>
          <span className="text-[11px] text-muted-foreground">
            {node.selectIndex + 1}/{node.messages.length}
          </span>
          <Button
            aria-label={t("chat_message.next_branch")}
            disabled={actionDisabled || node.selectIndex >= node.messages.length - 1}
            onClick={() => {
              void handleSwitchBranch(node.selectIndex + 1);
            }}
            size="icon-xs"
            title={t("chat_message.next_branch")}
            type="button"
            variant="ghost"
          >
            <ChevronRight className="size-3.5" />
          </Button>
        </>
      )}

      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button
            aria-label={t("chat_message.more_actions")}
            disabled={actionDisabled}
            size="icon-xs"
            title={t("chat_message.more_actions")}
            type="button"
            variant="ghost"
          >
            <Ellipsis className="size-3.5" />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align={alignRight ? "end" : "start"}>
          <DropdownMenuItem
            onSelect={() => {
              const content = convertMessageToMarkdown(message, false);
              downloadMarkdown(content, `message-${message.id}.md`);
            }}
          >
            <FileDown className="size-3.5" />
            {t("chat_message.export_markdown")}
          </DropdownMenuItem>
          <DropdownMenuItem
            onSelect={() => {
              const content = convertMessageToMarkdown(message, true);
              downloadMarkdown(content, `message-${message.id}.md`);
            }}
          >
            <FileDown className="size-3.5" />
            {t("chat_message.export_markdown_with_reasoning")}
          </DropdownMenuItem>
          {onToggleFavorite && (
            <DropdownMenuItem
              onSelect={() => {
                void handleToggleFavorite();
              }}
            >
              <Star className={cn("size-3.5", node.isFavorite && "fill-current")} />
              {node.isFavorite ? "Remove favorite" : "Add favorite"}
            </DropdownMenuItem>
          )}
          {onFork && (
            <DropdownMenuItem
              disabled={actionDisabled}
              onSelect={() => {
                void handleFork();
              }}
            >
              <GitFork className="size-3.5" />
              {t("chat_message.create_fork")}
            </DropdownMenuItem>
          )}
          {onDelete && (
            <DropdownMenuItem
              variant="destructive"
              disabled={actionDisabled}
              onSelect={() => {
                void handleDelete();
              }}
            >
              <Trash2 className="size-3.5" />
              {t("chat_message.delete")}
            </DropdownMenuItem>
          )}
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
});

const ChatMessageNerdLineRow = React.memo(({
  message,
  alignRight,
}: {
  message: MessageDto;
  alignRight: boolean;
}) => {
  const { t } = useTranslation("message");
  const displaySetting = useSettingsStore((state) => state.settings?.displaySetting);

  if (!displaySetting?.showTokenUsage || !message.usage) {
    return null;
  }

  const stats = getNerdStats(message.usage, message.createdAt, message.finishedAt, t, message.cost);
  if (stats.length === 0) return null;

  return (
    <div
      className={cn(
        "flex w-full flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-muted-foreground/50",
        alignRight ? "justify-end" : "justify-start",
      )}
    >
      {stats.map((item) => (
        <div key={item.key} className="inline-flex items-center gap-1">
          {item.icon}
          <span>{item.label}</span>
        </div>
      ))}
    </div>
  );
});

export const ChatMessage = React.memo(({
  node,
  message,
  loading = false,
  isLastMessage = false,
  assistant,
  model,
  onEdit,
  onRegenerate,
  onSelectBranch,
  onDelete,
  onFork,
  onToolApproval,
  onToggleFavorite,
}: ChatMessageProps) => {
  const isUser = message.role === "USER";
  const extras = React.useMemo(() => messageExtras(message.annotations), [message.annotations]);
  const hasMessageContent = message.parts.some(hasRenderablePart);
  const showActions = isLastMessage ? !loading : hasMessageContent;
  const citationUrlMap = React.useMemo(() => buildCitationUrlMap(message.parts), [message.parts]);
  const handleClickCitation = React.useCallback(
    (citationId: string) => {
      const url = citationUrlMap.get(citationId.trim());
      if (!url || typeof window === "undefined") return;
      window.open(url, "_blank", "noopener,noreferrer");
    },
    [citationUrlMap],
  );
  // Crew (B8c): in a crew chat a member's message shows its speaker; a turn that said nothing is one chip.
  const { crew } = useCrew();
  const speaker = speakerOf(crew, message);
  const pass = passOf(message);

  if (pass && !hasMessageContent) {
    return (
      <div className="flex" data-message-role={message.role.toLowerCase()}>
        <CrewPassChip name={memberName(speaker)} failed={pass === "failed"} />
      </div>
    );
  }

  return (
    <div
      className={cn("flex flex-col gap-4", isUser ? "items-end" : "items-start")}
      data-message-role={message.role.toLowerCase()}
      data-message-loading={loading || undefined}
    >
      <div className="flex w-full flex-col gap-2">
        <CrewTurnStubs message={message} />
        {isUser ? <SenderLine message={message} /> : null}
        {speaker ? (
          <CrewSpeakerHeader member={speaker} />
        ) : (
          <ChatMessageAvatarRow
            message={message}
            hasMessageContent={hasMessageContent}
            loading={loading}
            assistant={assistant}
            model={model}
          />
        )}

        <div className={cn("flex w-full", isUser ? "justify-end" : "justify-start")}>
          <div
            data-message-bubble
            className={cn(
              "flex flex-col gap-2 text-sm",
              isUser ? "max-w-[85%] rounded-lg bg-muted px-4 py-3" : "w-full",
            )}
          >
            <MessageParts
              parts={message.parts}
              loading={loading}
              onToolApproval={onToolApproval}
              onClickCitation={handleClickCitation}
              grantOffers={message.grantOffers}
            />
          </div>
        </div>
        <SteerNotes notes={extras.steers} />
        {message.translation ? <TranslationBlock translation={message.translation} /> : null}
        {extras.plan ? <PlanCard plan={extras.plan} /> : null}
        {extras.reflection ? <ReflectionCard reflection={extras.reflection} /> : null}
        {message.stopReason ? <StopMarker reason={message.stopReason} /> : null}
        <CrewMindChange message={message} />
        <CrewReactionRow message={message} />
        <CrewSplitCard message={message} />
        <TeamProofRow message={message} />
        <CrewProposal message={message} />
      </div>

      {showActions && (
        // Offset half the difference between the 24px button and its 14px icon.
        <div data-message-actions className={isUser ? "-mr-1.25" : "-ml-1.25"}>
          <ChatMessageActionsRow
            node={node}
            message={message}
            loading={loading}
            alignRight={isUser}
            onEdit={onEdit}
            onRegenerate={onRegenerate}
            onSelectBranch={onSelectBranch}
            onDelete={onDelete}
            onFork={onFork}
            onToggleFavorite={onToggleFavorite}
          />
        </div>
      )}

      <ChatMessageAnnotationsRow
        annotations={message.annotations}
        alignRight={isUser}
        messageId={message.id}
      />

      <ChatMessageNerdLineRow message={message} alignRight={isUser} />
    </div>
  );
});
