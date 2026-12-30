import { isRouteErrorResponse, useRouteError } from "react-router";
import { Button } from "@/components/ui/button";

/** Shown when a page throws while rendering (a bug), instead of a blank screen. */
export function CrashPage() {
  const error = useRouteError();
  const message = isRouteErrorResponse(error)
    ? `${error.status} ${error.statusText}`
    : error instanceof Error
      ? error.message
      : "Unknown error";
  return (
    <div className="mx-auto max-w-lg space-y-3 p-10">
      <h1 className="text-xl font-semibold text-slate-900">Something went wrong on this page</h1>
      <p className="text-sm text-slate-600">The dashboard hit an error while showing it. Reloading usually helps.</p>
      <pre className="overflow-auto rounded-md bg-slate-100 p-3 font-mono text-xs text-slate-700">{message}</pre>
      <Button onClick={() => window.location.reload()}>Reload</Button>
    </div>
  );
}
