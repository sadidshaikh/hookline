import { useParams } from "react-router";

/** Stands in for a page until it is built (M11d, M11e), so every route of docs/08 §2 already resolves. */
export function Placeholder({ title, milestone }: { title: string; milestone: string }) {
  const params = useParams();
  const shown = Object.entries(params);
  return (
    <section className="space-y-2">
      <h1 className="text-2xl font-semibold text-slate-900">{title}</h1>
      {shown.length > 0 && (
        <p className="font-mono text-sm text-slate-500">
          {shown.map(([k, v]) => `${k}: ${v}`).join("  ·  ")}
        </p>
      )}
      <p className="text-sm text-slate-500">This page is built in {milestone}.</p>
    </section>
  );
}
