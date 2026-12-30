import type { RouteObject } from "react-router";
import { RequireSession } from "@/auth/RequireSession";
import { SignInPage } from "@/auth/SignInPage";
import { AppPage } from "@/pages/apps/AppPage";
import { AppsPage } from "@/pages/apps/AppsPage";
import { DeliveryPage } from "@/pages/deliveries/DeliveryPage";
import { EndpointPage } from "@/pages/endpoints/EndpointPage";
import { EventPage } from "@/pages/events/EventPage";
import { CrashPage } from "@/pages/CrashPage";
import { NotFoundPage } from "@/pages/NotFoundPage";
import { OverviewPage } from "@/pages/OverviewPage";

/** The pages of docs/08 §2, under the basename /dashboard. Every page is reachable by its URL. */
export const routes: RouteObject[] = [
  { path: "/sign-in", element: <SignInPage />, errorElement: <CrashPage /> },
  {
    element: <RequireSession />,
    errorElement: <CrashPage />,
    children: [
      {
        // Pathless: a page that throws shows CrashPage inside the shell, so navigation and sign-out still work.
        errorElement: <CrashPage />,
        children: [
          { index: true, element: <OverviewPage /> },
          { path: "apps", element: <AppsPage /> },
          { path: "apps/:app", element: <AppPage tab="endpoints" /> },
          { path: "apps/:app/events", element: <AppPage tab="events" /> },
          { path: "endpoints/:id", element: <EndpointPage /> },
          { path: "events/:id", element: <EventPage /> },
          { path: "deliveries/:id", element: <DeliveryPage /> },
          { path: "*", element: <NotFoundPage /> },
        ],
      },
    ],
  },
];
