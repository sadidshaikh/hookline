import { useMatch, useNavigate } from "react-router";
import { flatten, useApps } from "@/api/hooks";

/** Jumps to an application from any page (docs/08 §2, "Throughout"). Lists the first page of applications. */
export function AppSwitcher() {
  const apps = useApps();
  const navigate = useNavigate();
  const match = useMatch("/apps/:app/*");
  const rows = flatten(apps.data?.pages);
  if (rows.length === 0) return null;
  return (
    <select
      aria-label="Switch application"
      className="h-8 max-w-48 rounded-md border border-slate-300 bg-white px-2 text-sm text-slate-700"
      value={match?.params.app ?? ""}
      onChange={(e) => e.target.value && navigate(`/apps/${e.target.value}`)}
    >
      <option value="">Application…</option>
      {rows.map((a) => (
        <option key={a.uid} value={a.uid}>
          {a.name}
        </option>
      ))}
    </select>
  );
}
