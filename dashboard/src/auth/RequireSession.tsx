import { Navigate, useLocation } from "react-router";
import { isStatus } from "@/api/client";
import { AppShell } from "@/components/AppShell";
import { ErrorPanel } from "@/components/ErrorPanel";
import { useSession } from "./session";

/**
 * Wraps every page but sign-in. Not signed in (401, also when any later request gets 401 and the session is checked
 * again): go to sign-in, and come back to this page afterwards.
 */
export function RequireSession() {
  const session = useSession();
  const location = useLocation();

  if (isStatus(session.error, 401)) {
    const next = encodeURIComponent(location.pathname + location.search);
    return <Navigate to={`/sign-in?next=${next}`} replace />;
  }
  if (session.data) return <AppShell session={session.data} />;
  if (session.error) {
    return (
      <div className="mx-auto max-w-md p-8">
        <ErrorPanel error={session.error} />
      </div>
    );
  }
  return <p className="p-8 text-sm text-slate-500">Loading…</p>;
}
