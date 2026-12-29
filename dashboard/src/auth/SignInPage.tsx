import { useState, type FormEvent } from "react";
import { Navigate, useNavigate, useSearchParams } from "react-router";
import { isStatus } from "@/api/client";
import { ErrorPanel } from "@/components/ErrorPanel";
import { Logo } from "@/components/Logo";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { safeNext, useSession, useSignIn } from "./session";

/**
 * The tenant's API key, typed once. It lives only in this input's state until the request is sent, and is never
 * written to storage, the URL or logs (docs/08 §4).
 */
export function SignInPage() {
  const [params] = useSearchParams();
  const next = safeNext(params.get("next"));
  const navigate = useNavigate();
  const session = useSession();
  const signIn = useSignIn();
  const [apiKey, setApiKey] = useState("");

  if (session.data && !signIn.isPending) return <Navigate to={next} replace />;

  function submit(e: FormEvent) {
    e.preventDefault();
    signIn.mutate(apiKey.trim(), {
      onSuccess: () => {
        setApiKey("");
        navigate(next, { replace: true });
      },
    });
  }

  return (
    <main className="flex min-h-screen items-center justify-center bg-slate-50 p-4">
      <Card className="w-full max-w-sm">
        <CardHeader>
          <Logo />
          <CardTitle className="pt-4">Sign in to the dashboard</CardTitle>
          <p className="text-sm text-slate-500">Use your tenant's API key. It is exchanged for a session that lasts 8 hours.</p>
        </CardHeader>
        <CardContent>
          <form onSubmit={submit} className="space-y-4">
            <div className="space-y-2">
              <Label htmlFor="apiKey">API key</Label>
              <Input
                id="apiKey"
                type="password"
                autoComplete="off"
                spellCheck={false}
                placeholder="hk_…"
                value={apiKey}
                onChange={(e) => setApiKey(e.target.value)}
                aria-invalid={isStatus(signIn.error, 401) || undefined}
                autoFocus
                required
              />
            </div>
            {isStatus(signIn.error, 401) ? (
              <p role="alert" className="text-sm text-red-700">
                That API key isn't recognised.
              </p>
            ) : signIn.error ? (
              <ErrorPanel error={signIn.error} />
            ) : null}
            <Button type="submit" className="w-full" disabled={signIn.isPending || apiKey.trim() === ""}>
              {signIn.isPending ? "Signing in…" : "Sign in"}
            </Button>
          </form>
        </CardContent>
      </Card>
    </main>
  );
}
