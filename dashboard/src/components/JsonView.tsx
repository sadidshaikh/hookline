import { CopyButton } from "./CopyButton";

/** Pretty JSON rendered as text (never as HTML: payloads come from tenants' systems). */
export function JsonView({ value }: { value: unknown }) {
  const text = JSON.stringify(value, null, 2);
  return (
    <div className="relative">
      <CopyButton value={text} label="Copy JSON" className="absolute right-2 top-2 bg-white" />
      <pre className="max-h-[28rem] overflow-auto rounded-md border border-slate-200 bg-slate-50 p-4 font-mono text-xs leading-relaxed text-slate-800">
        {text}
      </pre>
    </div>
  );
}
