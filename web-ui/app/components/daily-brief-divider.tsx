import { dailyBriefLabel } from "~/lib/daily-brief";
import type { MessageDto } from "~/types";

/** Where a Daily brief starts in its shared chat, in place of its hidden turn: a quiet pill. */
export function DailyBriefDivider({ turn }: { turn: MessageDto }) {
  return (
    <div data-daily-brief className="flex justify-center py-2">
      <span className="max-w-full truncate rounded-full bg-muted/70 px-3 py-1 text-xs text-muted-foreground">
        {dailyBriefLabel(turn)}
      </span>
    </div>
  );
}
