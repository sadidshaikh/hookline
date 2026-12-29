import type { RouteObject } from "react-router";
import { RequireSession } from "@/auth/RequireSession";
import { SignInPage } from "@/auth/SignInPage";
import { NotFoundPage } from "@/pages/NotFoundPage";
import { Placeholder } from "@/pages/Placeholder";

/** The pages of docs/08 §2, under the basename /dashboard. Every page is reachable by its URL. */
export const routes: RouteObject[] = [
  { path: "/sign-in", element: <SignInPage /> },
  {
    element: <RequireSession />,
    children: [
      { index: true, element: <Placeholder title="Overview" milestone="M11e" /> },
      { path: "apps", element: <Placeholder title="Applications" milestone="M11d" /> },
      { path: "apps/:app", element: <Placeholder title="Application" milestone="M11d" /> },
      { path: "apps/:app/events", element: <Placeholder title="Events" milestone="M11d" /> },
      { path: "endpoints/:id", element: <Placeholder title="Endpoint" milestone="M11d" /> },
      { path: "events/:id", element: <Placeholder title="Event" milestone="M11d" /> },
      { path: "deliveries/:id", element: <Placeholder title="Delivery" milestone="M11d" /> },
      { path: "*", element: <NotFoundPage /> },
    ],
  },
];
