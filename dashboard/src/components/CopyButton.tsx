import { Check, Copy } from "lucide-react";
import { useState } from "react";
import { shortId } from "@/lib/format";
import { cn } from "@/lib/utils";

export function CopyButton({ value, label = "Copy", className }: { value: string; label?: string; className?: string }) {
  const [copied, setCopied] = useState(false);
  return (
    <button
      type="button"
      aria-label={label}
      title={copied ? "Copied" : label}
      className={cn("inline-flex rounded p-1 text-slate-400 hover:bg-slate-100 hover:text-slate-700", className)}
      onClick={(e) => {
        e.preventDefault();
        e.stopPropagation();
        void navigator.clipboard.writeText(value).then(() => {
          setCopied(true);
          setTimeout(() => setCopied(false), 1500);
        });
      }}
    >
      {copied ? <Check className="size-3.5 text-emerald-600" /> : <Copy className="size-3.5" />}
    </button>
  );
}

/** A UUID shown short, with the full value on hover and a copy button. */
export function Id({ value, full = false }: { value: string; full?: boolean }) {
  return (
    <span className="inline-flex items-center gap-0.5 font-mono text-xs text-slate-600">
      <span title={value}>{full ? value : shortId(value)}</span>
      <CopyButton value={value} label="Copy id" />
    </span>
  );
}
