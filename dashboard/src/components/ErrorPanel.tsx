import { ApiError } from "@/api/client";

/** A failed request, said plainly. 503 and network errors are retried by TanStack Query before this shows. */
export function ErrorPanel({ error }: { error: unknown }) {
  const busy = !(error instanceof ApiError) || error.status === 503;
  return (
    <div role="alert" className="rounded-md border border-red-200 bg-red-50 p-4 text-sm text-red-800">
      {busy
        ? "Hookline can't be reached right now. It will keep retrying; reload the page to try again."
        : error.message}
    </div>
  );
}
