import createClient, { type Middleware } from "openapi-fetch";
import type { components, paths } from "./schema";

export type Problem = components["schemas"]["Problem"];
export type Schemas = components["schemas"];

/** A non-2xx answer from the api, with its problem details (RFC 9457) when it sent them. */
export class ApiError extends Error {
  readonly status: number;
  readonly problem: Problem | undefined;

  constructor(status: number, problem: Problem | undefined) {
    super(problem?.detail ?? problem?.title ?? `Request failed (${status})`);
    this.name = "ApiError";
    this.status = status;
    this.problem = problem;
  }
}

export function isStatus(error: unknown, status: number): boolean {
  return error instanceof ApiError && error.status === status;
}

/** Network failures and 503 are worth retrying; any other API answer will be the same next time. */
export function isRetryable(error: unknown): boolean {
  return !(error instanceof ApiError) || error.status === 503;
}

let onUnauthorized: () => void = () => {};

/** Called when any request (other than the session routes) gets 401: the session ended or expired. */
export function setUnauthorizedHandler(handler: () => void) {
  onUnauthorized = handler;
}

async function readProblem(response: Response): Promise<Problem | undefined> {
  if (!response.headers.get("content-type")?.includes("json")) return undefined;
  try {
    return (await response.json()) as Problem;
  } catch {
    return undefined;
  }
}

const middleware: Middleware = {
  onRequest({ request }) {
    // Required on every cookie-authenticated change (CSRF): a page on another site can't add it. Sent on reads too,
    // which is harmless and keeps one rule.
    request.headers.set("X-Hookline-Client", "dashboard");
    return request;
  },
  async onResponse({ response, schemaPath }) {
    if (response.ok) return undefined;
    const problem = await readProblem(response.clone());
    // The session routes answer 401 as part of their job (wrong key, not signed in); the guard handles those.
    if (response.status === 401 && schemaPath !== "/v1/session") onUnauthorized();
    throw new ApiError(response.status, problem);
  },
};

/**
 * Typed client for the Hookline API; paths and bodies come from docs/api/openapi.yaml, so a contract change that
 * breaks the UI fails `tsc`. Same origin as the page, so the HttpOnly session cookie goes along by itself.
 */
export const api = createClient<paths>({ baseUrl: window.location.origin, credentials: "same-origin" });
api.use(middleware);

/** The body of a successful call. Errors never get here: the middleware throws {@link ApiError}. */
export async function body<T>(call: Promise<{ data?: T }>): Promise<T> {
  const { data } = await call;
  return data as T;
}
