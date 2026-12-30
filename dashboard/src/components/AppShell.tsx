import { LogOut } from "lucide-react";
import { NavLink, Outlet, useNavigate } from "react-router";
import { useSignOut, type Session } from "@/auth/session";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import { AppSwitcher } from "./AppSwitcher";
import { Logo } from "./Logo";
import { ThemeToggle } from "./ThemeToggle";

const NAV = [
  { to: "/", label: "Overview", end: true },
  { to: "/apps", label: "Applications", end: false },
];

/** Header (tenant name, navigation, sign-out) around every signed-in page. */
export function AppShell({ session }: { session: Session }) {
  const signOut = useSignOut();
  const navigate = useNavigate();

  return (
    <div className="min-h-screen bg-slate-50">
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex h-14 max-w-6xl items-center gap-6 px-4">
          <Logo />
          <nav className="flex gap-1">
            {NAV.map((item) => (
              <NavLink
                key={item.to}
                to={item.to}
                end={item.end}
                className={({ isActive }) =>
                  cn(
                    "rounded-md px-3 py-1.5 text-sm font-medium",
                    isActive ? "bg-slate-100 text-slate-900" : "text-slate-600 hover:text-slate-900",
                  )
                }
              >
                {item.label}
              </NavLink>
            ))}
          </nav>
          <div className="ml-auto flex items-center gap-3">
            <AppSwitcher />
            <ThemeToggle />
            <span className="text-sm text-slate-600" title="Signed-in tenant">
              {session.tenantName}
            </span>
            <Button
              variant="ghost"
              size="sm"
              disabled={signOut.isPending}
              onClick={() => signOut.mutate(undefined, { onSettled: () => navigate("/sign-in", { replace: true }) })}
            >
              <LogOut /> Sign out
            </Button>
          </div>
        </div>
      </header>
      <main className="mx-auto max-w-6xl px-4 py-8">
        <Outlet />
      </main>
    </div>
  );
}
