import { cn } from "@/lib/utils";

// One colour scheme everywhere (docs/08 §2): succeeded green, retrying amber, dead red, disabled grey.
const TONES = {
  green: "bg-emerald-50 text-emerald-700 ring-emerald-600/20",
  amber: "bg-amber-50 text-amber-800 ring-amber-600/20",
  red: "bg-red-50 text-red-700 ring-red-600/20",
  grey: "bg-slate-100 text-slate-600 ring-slate-500/20",
  blue: "bg-sky-50 text-sky-700 ring-sky-600/20",
} as const;

type Tone = keyof typeof TONES;

const STATUS_TONE: Record<string, Tone> = {
  succeeded: "green",
  active: "green",
  retrying: "amber",
  pending: "blue",
  dead: "red",
  disabled: "grey",
};

export function Badge({ tone, children, title }: { tone: Tone; children: React.ReactNode; title?: string }) {
  return (
    <span
      title={title}
      className={cn("inline-flex items-center rounded-md px-2 py-0.5 text-xs font-medium ring-1 ring-inset", TONES[tone])}
    >
      {children}
    </span>
  );
}

/** Delivery status (pending, retrying, succeeded, dead) or endpoint status (active, disabled). */
export function StatusBadge({ status, title }: { status: string; title?: string }) {
  return (
    <Badge tone={STATUS_TONE[status] ?? "grey"} title={title}>
      {status}
    </Badge>
  );
}

/** What one attempt did. Skipped outcomes made no call, so they are grey rather than red. */
export function OutcomeBadge({ outcome }: { outcome: string }) {
  const tone: Tone =
    outcome === "SUCCEEDED"
      ? "green"
      : outcome.startsWith("SKIPPED") || outcome.startsWith("ENDPOINT_")
        ? "grey"
        : outcome === "RATE_LIMITED"
          ? "amber"
          : "red";
  return <Badge tone={tone}>{outcome.toLowerCase().replaceAll("_", " ")}</Badge>;
}
