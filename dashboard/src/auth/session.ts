import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api, body, isRetryable, type Schemas } from "@/api/client";

export type Session = Schemas["Session"];

export const SESSION_KEY = ["session"] as const;

// Sign-in and sign-out declare the CSRF header in the contract, so it is passed here as well as by the middleware.
const CLIENT_HEADER = { header: { "X-Hookline-Client": "dashboard" } } as const;

/** Who is signed in. 401 means nobody: the guard sends the user to sign in. */
export function useSession() {
  return useQuery({
    queryKey: SESSION_KEY,
    queryFn: () => body(api.GET("/v1/session")),
    retry: (failures, error) => isRetryable(error) && failures < 3,
    staleTime: 60_000,
  });
}

/** Exchanges the API key for a session cookie. The key goes into this one request and is kept nowhere. */
export function useSignIn() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: (apiKey: string) => body(api.POST("/v1/session", { params: CLIENT_HEADER, body: { apiKey } })),
    onSuccess: (session) => {
      queryClient.clear(); // nothing cached from another tenant's session survives
      queryClient.setQueryData(SESSION_KEY, session);
    },
  });
}

export function useSignOut() {
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: () => body(api.DELETE("/v1/session", { params: CLIENT_HEADER })),
    // Signed out locally even if the request failed: the cookie is cleared by the server or expires anyway.
    onSettled: () => queryClient.clear(),
  });
}

/** Only same-app paths: `next` comes from the URL, so it must not send the user to another site. */
export function safeNext(next: string | null): string {
  return next && next.startsWith("/") && !next.startsWith("//") && !next.startsWith("/\\") ? next : "/";
}
