import { exact, relative } from "@/lib/format";

/** Relative time, with the exact local time on hover. */
export function Time({ iso, className }: { iso: string | null | undefined; className?: string }) {
  if (!iso) return <span className="text-slate-400">—</span>;
  return (
    <time dateTime={iso} title={exact(iso)} className={className}>
      {relative(iso)}
    </time>
  );
}
