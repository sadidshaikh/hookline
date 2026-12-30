import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { StrictMode } from "react";
import { createRoot } from "react-dom/client";
import { createBrowserRouter, RouterProvider } from "react-router";
import { isRetryable, setUnauthorizedHandler } from "@/api/client";
import { SESSION_KEY } from "@/auth/session";
import { initTheme } from "@/lib/theme";
import { routes } from "@/routes";
import "./index.css";

initTheme();

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: (failures, error) => isRetryable(error) && failures < 3 },
    mutations: { retry: false },
  },
});

const router = createBrowserRouter(routes, { basename: "/dashboard" });

// Any 401 means the session ended (expired, signed out elsewhere). Checking the session again lets the guard send
// the user to sign-in, and back to the same page afterwards.
setUnauthorizedHandler(() => void queryClient.invalidateQueries({ queryKey: SESSION_KEY }));

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>
  </StrictMode>,
);
