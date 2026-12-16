import * as React from "react";
import { Bot, CircleCheck, CircleX, Loader2, Wrench } from "lucide-react";
import { useTranslation } from "react-i18next";

import { cn } from "~/lib/utils";
import type {
  GrantOfferDto,
  ReasoningPart,
  ServerToolPart,
  SubAgentResultPart,
  ToolApprovalHandler,
  ToolPart,
  UIMessagePart,
} from "~/types";

import { ChainOfThought, ChainOfThoughtStep } from "./chain-of-thought";
import { AudioPart } from "./parts/audio-part";
import { DocumentPart } from "./parts/document-part";
import { ImagePart } from "./parts/image-part";
import { ReasoningPart as ReasoningFallbackPart } from "./parts/reasoning-part";
import { ReasoningStepPart } from "./parts/reasoning-step-part";
import { TextPart } from "./parts/text-part";
import { ToolPart as ToolStepPart } from "./parts/tool-part";
import { VideoPart } from "./parts/video-part";

type ThinkingStep =
  | {
      type: "reasoning";
      reasoning: ReasoningPart;
    }
  | {
      type: "tool";
      tool: ToolPart;
    }
  | {
      type: "server_tool";
      serverTool: ServerToolPart;
    };

type MessagePartBlock =
  | {
      type: "thinking";
      steps: ThinkingStep[];
    }
  | {
      type: "content";
      part: UIMessagePart;
      index: number;
    };

export function groupMessageParts(parts: UIMessagePart[]): MessagePartBlock[] {
  const result: MessagePartBlock[] = [];
  let currentThinkingSteps: ThinkingStep[] = [];

  const flushThinkingSteps = () => {
    if (currentThinkingSteps.length === 0) return;
    result.push({ type: "thinking", steps: currentThinkingSteps });
    currentThinkingSteps = [];
  };

  parts.forEach((part, index) => {
    if (part.type === "reasoning") {
      currentThinkingSteps.push({ type: "reasoning", reasoning: part });
      return;
    }

    if (part.type === "tool") {
      currentThinkingSteps.push({ type: "tool", tool: part });
      return;
    }

    // The provider's own web search or code run is a step of the same work, as on the phone.
    if (part.type === "server_tool") {
      currentThinkingSteps.push({ type: "server_tool", serverTool: part });
      return;
    }

    flushThinkingSteps();
    result.push({ type: "content", part, index });
  });

  flushThinkingSteps();
  return result;
}

interface MessagePartsProps {
  parts: UIMessagePart[];
  loading?: boolean;
  onToolApproval?: ToolApprovalHandler;
  onClickCitation?: (id: string) => void;
  /** The standing grant each pending tool's card offers (from the phone's own rule). */
  grantOffers?: GrantOfferDto[];
}

function ServerToolStepPart({
  tool,
  label,
  isFirst,
  isLast,
}: {
  tool: ServerToolPart;
  label: string;
  isFirst?: boolean;
  isLast?: boolean;
}) {
  const icon =
    tool.status === "in_progress" ? (
      <Loader2 className="h-4 w-4 animate-spin text-primary" />
    ) : tool.status === "failed" ? (
      <CircleX className="h-4 w-4 text-destructive" />
    ) : (
      <Wrench className="h-4 w-4 text-primary" />
    );

  return (
    <ChainOfThoughtStep
      isFirst={isFirst}
      isLast={isLast}
      icon={icon}
      label={<span className="text-foreground line-clamp-2 text-sm font-medium">{label}</span>}
    />
  );
}

function SubAgentResultCard({
  part,
  onClickCitation,
}: {
  part: SubAgentResultPart;
  onClickCitation?: (id: string) => void;
}) {
  const succeeded = part.status === "SUCCEEDED";
  const failed = part.status === "FAILED" || part.status === "TIMED_OUT";
  const statusText = part.status.toLowerCase().replace(/_/g, " ");
  const result = part.result?.trim() ? part.result : null;
  const error = part.error?.trim() ? part.error : null;

  return (
    <div data-part="subagent_result" className="space-y-2 rounded-lg border border-muted bg-card p-3">
      <div className="flex items-center gap-2 text-sm">
        <Bot className="size-4 shrink-0 text-primary" />
        <span className="min-w-0 flex-1 truncate font-medium text-foreground">{part.label}</span>
        <span
          className={cn(
            "inline-flex shrink-0 items-center gap-1 text-xs",
            failed ? "text-destructive" : "text-muted-foreground",
          )}
        >
          {succeeded ? <CircleCheck className="size-3.5" /> : <CircleX className="size-3.5" />}
          {statusText}
        </span>
      </div>
      {result && <TextPart text={result} onClickCitation={onClickCitation} />}
      {error && (
        <div className="whitespace-pre-wrap break-words text-destructive text-xs">{error}</div>
      )}
    </div>
  );
}

function renderContentPart(
  part: UIMessagePart,
  t: (key: string, options?: Record<string, unknown>) => string,
  loading?: boolean,
  onClickCitation?: (id: string) => void,
) {
  switch (part.type) {
    case "text":
      return <TextPart text={part.text} isAnimating={loading} onClickCitation={onClickCitation} />;
    case "image":
      return <ImagePart url={part.url} />;
    case "video":
      return <VideoPart url={part.url} />;
    case "audio":
      return <AudioPart url={part.url} />;
    case "document":
      return <DocumentPart url={part.url} fileName={part.fileName} mime={part.mime} />;
    case "reasoning":
      return (
        <ReasoningFallbackPart reasoning={part.reasoning} isFinished={part.finishedAt != null} />
      );
    case "tool":
    case "server_tool":
      return (
        <div className="text-xs text-muted-foreground">{t("message_parts.tool_step_hint")}</div>
      );
    case "subagent_result":
      return <SubAgentResultCard part={part} onClickCitation={onClickCitation} />;
    default: {
      // A type this client does not know (a retired one, or one added on the phone later)
      // says so instead of drawing nothing.
      const type = String((part as { type?: unknown }).type ?? "");
      return (
        <div className="text-xs text-muted-foreground">
          {t("message_parts.unsupported_part", { type })}
        </div>
      );
    }
  }
}

export const MessageParts = React.memo(({
  parts,
  loading = false,
  onToolApproval,
  onClickCitation,
  grantOffers,
}: MessagePartsProps) => {
  const { t } = useTranslation("message");
  const groupedParts = React.useMemo(() => groupMessageParts(parts), [parts]);

  return (
    <>
      {groupedParts.map((block, blockIndex) => {
        if (block.type === "thinking") {
          if (block.steps.length === 0) return null;

          const isReasoningOnlyBlock = block.steps.every((step) => step.type === "reasoning");
          const hasLoadingReasoning = block.steps.some(
            (step) => step.type === "reasoning" && step.reasoning.finishedAt == null,
          );
          const enableAdaptiveWidth = isReasoningOnlyBlock && !hasLoadingReasoning;

          return (
            <ChainOfThought
              key={`thinking-${blockIndex}`}
              className="my-1"
              collapsedAdaptiveWidth={enableAdaptiveWidth}
              collapseLabel={t("message_parts.collapse_thinking")}
              showMoreLabel={(hiddenCount) =>
                t("message_parts.expand_thinking_steps", { count: hiddenCount })
              }
              steps={block.steps}
              renderStep={(step, stepIndex, { isFirst, isLast }) => {
                if (step.type === "reasoning") {
                  const stepKey = step.reasoning.createdAt ?? `${blockIndex}-${stepIndex}`;
                  return (
                    <ReasoningStepPart
                      key={stepKey}
                      reasoning={step.reasoning}
                      collapsedAdaptiveWidth={enableAdaptiveWidth}
                      isFirst={isFirst}
                      isLast={isLast}
                    />
                  );
                }

                if (step.type === "server_tool") {
                  const stepKey = step.serverTool.toolCallId || `${blockIndex}-${stepIndex}`;
                  return (
                    <ServerToolStepPart
                      key={stepKey}
                      tool={step.serverTool}
                      label={t("tool_part.tool_call_with_name", {
                        toolName: step.serverTool.toolName,
                      })}
                      isFirst={isFirst}
                      isLast={isLast}
                    />
                  );
                }

                const stepKey = step.tool.toolCallId || `${blockIndex}-${stepIndex}`;
                return (
                  <ToolStepPart
                    key={stepKey}
                    tool={step.tool}
                    loading={loading && step.tool.output.length === 0}
                    onToolApproval={onToolApproval}
                    grantOffer={grantOffers?.find((offer) => offer.toolCallId === step.tool.toolCallId)}
                    isFirst={isFirst}
                    isLast={isLast}
                  />
                );
              }}
            />
          );
        }

        return (
          <React.Fragment key={`content-${block.index}`}>
            {renderContentPart(block.part, t, loading, onClickCitation)}
          </React.Fragment>
        );
      })}
    </>
  );
});

interface MessagePartProps {
  part: UIMessagePart;
  loading?: boolean;
  onToolApproval?: ToolApprovalHandler;
  onClickCitation?: (id: string) => void;
}

export function MessagePart({ part, loading, onToolApproval, onClickCitation }: MessagePartProps) {
  return (
    <MessageParts
      parts={[part]}
      loading={loading}
      onToolApproval={onToolApproval}
      onClickCitation={onClickCitation}
    />
  );
}
