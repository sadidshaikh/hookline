import type { RouteObject } from "react-router";
import { RequireSession } from "@/auth/RequireSession";
import { SignInPage } from "@/auth/SignInPage";
import { AppPage } from "@/pages/apps/AppPage";
import { AppsPage } from "@/pages/apps/AppsPage";
import { DeliveryPage } from "@/pages/deliveries/DeliveryPage";
import { EndpointPage } from "@/pages/endpoints/EndpointPage";
import { EventPage } from "@/pages/events/EventPage";
import { NotFoundPage } from "@/pages/NotFoundPage";
import { Placeholder } from "@/pages/Placeholder";

/** The pages of docs/08 §2, under the basename /dashboard. Every page is reachable by its URL. */
export const routes: RouteObject[] = [
  { path: "/sign-in", element: <SignInPage /> },
  {
    element: <RequireSession />,
    children: [
      { index: true, element: <Placeholder title="Overview" milestone="M11e" /> },
      { path: "apps", element: <AppsPage /> },
      { path: "apps/:app", element: <AppPage tab="endpoints" /> },
      { path: "apps/:app/events", element: <AppPage tab="events" /> },
      { path: "endpoints/:id", element: <EndpointPage /> },
      { path: "events/:id", element: <EventPage /> },
      { path: "deliveries/:id", element: <DeliveryPage /> },
      { path: "*", element: <NotFoundPage /> },
    ],
  },
];
