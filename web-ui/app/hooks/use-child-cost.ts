import * as React from "react";

import api from "~/services/api";
import type { CostDto } from "~/types";

/** How long the chat's own cost must hold still before the sub-agents' spend is asked again. */
export const CHILD_COST_SETTLE_MS = 400;
/** While a reply runs its sub-agents spend on their own: asked again this often meanwhile. */
export const CHILD_COST_POLL_MS = 12_000;

/** Two costs as one: "~" (estimated) when either is; null when neither could be priced. */
export function addCosts(own: CostDto | null, child: CostDto | null): CostDto | null {
  if (!child || child.usd <= 0) return own;
  if (!own) return child;
  return { usd: own.usd + child.usd, estimated: own.estimated || child.estimated };
}

/**
 * What the open chat's sub-agents spent, as the phone adds it to the chat's cost. Asked again once
 * [refreshKey] (the chat's own cost and whether it is generating) has settled: the phone refreshes
 * its figure when the chat's own cost changes, too. A failed ask keeps the last figure.
 */
export function useChildCost(
  conversationId: string | null,
  refreshKey: string,
  /** Ask again this often as well (0: only when [refreshKey] changes). */
  pollMs = 0,
): CostDto | null {
  const [cost, setCost] = React.useState<{ id: string; value: CostDto } | null>(null);
  const [tick, setTick] = React.useState(0);

  React.useEffect(() => {
    if (!conversationId || pollMs <= 0) return;
    const timer = setInterval(() => setTick((value) => value + 1), pollMs);
    return () => clearInterval(timer);
  }, [conversationId, pollMs]);

  React.useEffect(() => {
    if (!conversationId) return;
    let active = true;
    const timer = setTimeout(() => {
      api
        .get<CostDto>(`conversations/${conversationId}/child-cost`)
        .then((value) => {
          if (active) setCost({ id: conversationId, value });
        })
        .catch((error: unknown) => {
          console.warn("Sub-agent spend unavailable:", error);
        });
    }, CHILD_COST_SETTLE_MS);
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [conversationId, refreshKey, tick]);

  return cost && cost.id === conversationId ? cost.value : null;
}
