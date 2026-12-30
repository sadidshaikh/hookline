import { Bar, BarChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis, type TooltipContentProps } from "recharts";
import type { HourStats } from "@/api/hooks";

const SERIES = [
  { key: "succeeded", label: "Succeeded", color: "var(--chart-succeeded)" },
  { key: "failed", label: "Failed", color: "var(--chart-failed)" },
  { key: "skipped", label: "Skipped", color: "var(--chart-skipped)" },
] as const;

const hourFormat = new Intl.DateTimeFormat(undefined, { hour: "2-digit", minute: "2-digit" });
const dayHourFormat = new Intl.DateTimeFormat(undefined, { weekday: "short", hour: "2-digit" });
const fullFormat = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });

/**
 * Attempts per hour, stacked: succeeded, failed (a call that did not succeed), skipped (no call: circuit open,
 * endpoint disabled). Hours are shown in local time; the API's hours are UTC starts, so this is exact.
 */
export function HourlyChart({ series, height = 220 }: { series: HourStats[]; height?: number }) {
  const long = series.length > 24;
  const data = series.map((h) => ({ ...h, t: new Date(h.hour).getTime() }));
  return (
    <div>
      <ResponsiveContainer width="100%" height={height}>
        <BarChart data={data} margin={{ top: 8, right: 8, bottom: 0, left: -12 }} barCategoryGap={long ? 1 : "15%"}>
          <CartesianGrid vertical={false} stroke="var(--chart-grid)" />
          <XAxis
            dataKey="t"
            tickFormatter={(t: number) => (long ? dayHourFormat : hourFormat).format(t)}
            tick={{ fontSize: 11, fill: "var(--chart-axis)" }}
            tickLine={false}
            axisLine={{ stroke: "var(--chart-grid)" }}
            minTickGap={24}
          />
          <YAxis
            allowDecimals={false}
            tick={{ fontSize: 11, fill: "var(--chart-axis)" }}
            tickLine={false}
            axisLine={false}
            width={48}
          />
          <Tooltip content={ChartTooltip} cursor={{ fill: "var(--chart-cursor)" }} />
          {SERIES.map((s) => (
            <Bar key={s.key} dataKey={s.key} name={s.label} stackId="attempts" fill={s.color} isAnimationActive={false} />
          ))}
        </BarChart>
      </ResponsiveContainer>
      <div className="mt-2 flex flex-wrap gap-4 text-xs text-slate-500">
        {SERIES.map((s) => (
          <span key={s.key} className="flex items-center gap-1.5">
            <svg className="size-2.5" viewBox="0 0 10 10" aria-hidden>
              <rect width="10" height="10" rx="2" fill={s.color} />
            </svg>
            {s.label}
          </span>
        ))}
      </div>
    </div>
  );
}

function ChartTooltip({ active, payload }: TooltipContentProps) {
  const row = payload?.[0]?.payload as (HourStats & { t: number }) | undefined;
  if (!active || !row) return null;
  return (
    <div className="rounded-md border border-slate-200 bg-white px-3 py-2 text-xs shadow-md">
      <div className="mb-1 font-medium text-slate-900">{fullFormat.format(row.t)}</div>
      <div className="grid grid-cols-[auto_auto] gap-x-4 text-slate-600">
        <span>Succeeded</span>
        <span className="text-right tabular-nums">{row.succeeded}</span>
        <span>Failed</span>
        <span className="text-right tabular-nums">{row.failed}</span>
        <span>Skipped</span>
        <span className="text-right tabular-nums">{row.skipped}</span>
        <span>Dead deliveries</span>
        <span className="text-right tabular-nums">{row.dead}</span>
      </div>
    </div>
  );
}
