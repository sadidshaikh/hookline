import type { ReactNode } from "react";
import { cn } from "@/lib/utils";

export type Tile = { label: string; value: ReactNode; hint?: string; tone?: "bad" | "warn" };

export function StatTiles({ tiles, className }: { tiles: Tile[]; className?: string }) {
  return (
    <div className={cn("grid grid-cols-2 gap-4 sm:grid-cols-3 lg:grid-cols-6", className)}>
      {tiles.map((t) => (
        <div key={t.label} title={t.hint} className="rounded-lg border border-slate-200 bg-white px-4 py-3">
          <div className="text-xs text-slate-500">{t.label}</div>
          <div
            className={cn(
              "mt-1 text-2xl font-semibold tabular-nums text-slate-900",
              t.tone === "bad" && "text-red-700",
              t.tone === "warn" && "text-amber-700",
            )}
          >
            {t.value}
          </div>
        </div>
      ))}
    </div>
  );
}
