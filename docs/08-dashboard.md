# 08 — Dashboard

| | |
|---|---|
| Status | Accepted |
| Author | Sadid Shaikh |
| Date | 2026-12-29 |
| Related | [01 — Requirements](01-requirements.md) · [03 — Architecture](03-architecture.md) · [04 — Low-level design](04-low-level-design.md) · [API](api/openapi.yaml) · ADR-010, 011, 012 in [DECISIONS](DECISIONS.md) |

A web dashboard for a tenant's team: the people at PayFast who set up applications and endpoints, and who need to
find out why ShoeStore did not get a webhook and send it again. It covers everything the API can do, in the shape
webhook providers use (Svix, Hookdeck, Stripe's webhook pages), and stays small: no new product features, only a
UI over the existing ones plus the few read routes a UI needs.

## 1. Users and scope

| Who | Uses the dashboard? |
|---|---|
| Tenant's team (PayFast developers, support) | **Yes.** Everything below. |
| Tenant's customers (ShoeStore) | No. A customer-facing "app portal" (a scoped, short-lived link the tenant hands out) is a later feature. |
| Hookline operator | No. Tenants are still created with `scripts/create-tenant.sh`; the operator uses Grafana and Prometheus. |

**In scope:** sign in with the tenant's API key; applications; endpoints (create, edit, disable, re-enable,
delete, health); sending a test event; the event log with filters; deliveries and every attempt; replay of one
delivery and bulk replay of an endpoint's dead deliveries.

**Out of scope:** user accounts and teammates (ADR-010 explains why); the app portal for tenants' customers;
signing-secret rotation (FR-17, not built); an event-type catalogue; editing or deleting applications (the API has
neither); billing, quotas, anything for the operator.

## 2. Pages

Every page's filters and selection live in the URL, so a link to "ShoeStore's dead deliveries since 10:00" can be
pasted into a chat and opens the same view.

| Page | Route | Shows | Actions | API |
|---|---|---|---|---|
| Sign in | `/dashboard/sign-in` | One field for the API key | Sign in | `POST /v1/session` |
| Overview | `/dashboard` | Last 24 h or 7 days (`?hours=168`) for the tenant: success rate, succeeded, failed and skipped attempts, dead deliveries, disabled endpoints; an hourly chart of attempts (succeeded, failed, skipped); endpoints failing most | — | `GET /v1/stats` |
| Applications | `/dashboard/apps` | All applications, newest first | Create application | `GET`, `POST /v1/apps` |
| Application | `/dashboard/apps/:app` | Tabs: **Endpoints** (URL, filter, status, 24 h success rate) and **Events** (below) | Add endpoint; send test event | `GET /v1/apps/:app`, `GET /v1/apps/:app/endpoints`, `GET /v1/endpoints/:id/stats` |
| Add endpoint | dialog | URL, event-type filter (chips), rate limit | Create; then the **signing secret is shown once** with a copy button and a "I've stored it" confirmation | `POST /v1/apps/:app/endpoints` |
| Endpoint | `/dashboard/endpoints/:id` | Configuration; health (24 h hourly chart, success rate, dead count); **deliveries table** with status filter (all, succeeded, retrying, dead) | Edit URL, filter, rate limit; disable / re-enable; delete (typed confirmation); **replay all dead since …** | `GET`, `PATCH`, `DELETE /v1/endpoints/:id`, `GET /v1/endpoints/:id/deliveries`, `GET /v1/endpoints/:id/stats`, `POST /v1/endpoints/:id/replay` |
| Events | `/dashboard/apps/:app/events` | Event log: type, id, time; filters for event type and time range; keyset paging ("older") | Send test event | `GET /v1/apps/:app/events` |
| Send test event | dialog | Event type, JSON payload editor with a template, optional idempotency key | Send; then open the new event | `POST /v1/apps/:app/events` |
| Event | `/dashboard/events/:id` | Payload (formatted, copyable JSON); one row per delivery: endpoint, status, tries, last status code | Open a delivery | `GET /v1/events/:id`, `GET /v1/events/:id/deliveries` |
| Delivery | `/dashboard/deliveries/:id` | Status, dead reason, next try; **attempt timeline**: outcome, status code, latency, error, start of the response body | **Replay** | `GET /v1/deliveries/:id`, `GET /v1/deliveries/:id/attempts`, `POST /v1/deliveries/:id/replay` |

**Throughout:** the tenant's name and a sign-out button in the header; an application switcher; status badges in
one colour scheme (succeeded green, retrying amber, dead red, disabled grey); relative times with the exact time
on hover; copy buttons for every id; empty states that say what to do next ("No events yet: send a test event");
lists refresh on their own every 5 s while visible; light and dark theme.

## 3. Backend additions

All of them go into `openapi.yaml` before code, like the rest of the API.

### 3.1 Session sign-in (ADR-010)

| Route | Does |
|---|---|
| `POST /v1/session` `{ "apiKey": "hk_…" }` | Checks the key; creates a session; sets the cookie; returns `{ tenantName, expiresAt }`. `401` for an unknown key. |
| `GET /v1/session` | `{ tenantName, expiresAt }` for the signed-in tab, or `401`. The dashboard calls it on load. |
| `DELETE /v1/session` | Deletes the session and clears the cookie (sign out). |

- **Session id:** 32 random bytes, base64url. The client gets the id; the database stores only its SHA-256, like
  API keys, so a leaked database gives no working sessions.
- **Table** `dashboard_sessions (token_hash pk, tenant_id, created_at, expires_at)`, in Postgres: sessions must
  survive api restarts and a Redis outage (Redis here holds nothing that has to persist). Expired rows are
  deleted by a periodic job.
- **Lifetime:** 8 hours from sign-in, no sliding renewal. Sign in again after that.
- **Cookie:** `hookline_session`; `HttpOnly` (JavaScript can't read it); `Secure` (except in the `local` profile,
  which runs on plain http); `SameSite=Strict`; `Path=/`; `Max-Age` = the remaining lifetime.
- **Authentication filter:** `ApiKeyFilter` becomes "API key or session". A `Bearer` header wins (machines keep
  working unchanged); otherwise the cookie is looked up. Lookups go through a cache of 30 s, so a sign-out on one
  api instance takes up to 30 s to reach the others. `POST /v1/session` itself needs no prior authentication.
- **CSRF:** `SameSite=Strict` already stops other sites' pages from sending the cookie. As a second layer, any
  request authenticated by the cookie that changes something (`POST`, `PATCH`, `DELETE`) must carry the header
  `X-Hookline-Client: dashboard`. Sign-in (`POST /v1/session`) needs the header too, though it has no cookie yet:
  otherwise a page on another site could sign the browser into the attacker's own tenant ("login CSRF"). A form on another site can't add custom headers, and a script on another site
  can't either without a CORS preflight, which the api never approves.
- **Brute force:** API keys are 32 random bytes, so guessing is not a practical attack. Failed sign-ins are logged
  (never the key) and counted in a metric.

### 3.2 Endpoint deliveries

`GET /v1/endpoints/{id}/deliveries?status=&limit=&cursor=`: the endpoint's deliveries, newest first (by the
event's creation time), keyset-paged on `(created_at, id)` like the event list (M7b). `status` is optional. A new index
`deliveries (endpoint_id, created_at desc, id desc)` serves the unfiltered list; the existing
`deliveries_endpoint_status` serves the filtered one. Another tenant's endpoint returns `404`.

### 3.3 Stats (ADR-012)

| Route | Returns |
|---|---|
| `GET /v1/endpoints/{id}/stats?hours=24` | Per hour: attempts succeeded, failed, skipped; deliveries that died. Totals and success rate. |
| `GET /v1/stats?hours=24` | The same summed for the tenant, plus the 5 endpoints with the most failed attempts, and the number of endpoints disabled. |

`hours` runs from 1 to 168 (the 7-day history retention, NFR-11). Success rate = succeeded ÷ (succeeded + failed);
skipped attempts (circuit open, endpoint disabled or deleted) made no call, so they are shown separately and left
out of the rate.

They read a rollup table written by the history writer, `endpoint_stats_hourly (endpoint_id, hour,
tenant_id, succeeded, failed, skipped, dead)`, not the raw rows: counting an endpoint's raw attempts over 24 h
reads up to 4.3 million rows at its 50/s rate limit, on every page view.

- **Outcome classes:** `SUCCEEDED` → succeeded. `GONE`, `RATE_LIMITED`, `CLIENT_ERROR`, `SERVER_ERROR`, `TIMEOUT`,
  `NETWORK_ERROR`, `BLOCKED`, `INTERNAL_ERROR` → failed. `SKIPPED_CIRCUIT_OPEN`, `ENDPOINT_DISABLED`,
  `ENDPOINT_DELETED` → skipped.
- **Counted once:** the history writer inserts attempts with `on conflict do nothing`, and a batch can be
  processed twice after a rebalance. The counters are incremented only from the rows the insert actually added
  (`returning`), in the same transaction, so a re-processed batch adds nothing. `dead` counts the attempt that ended its delivery as
  `dead` (its `deliveryStatus`), counted once like every attempt; a delivery that dies again after a replay counts
  again. (Counting the delivery row's change to `dead` instead would need `RETURNING` from the delivery upsert,
  which is a JDBC batch.)
- **Retention:** rows older than 7 days are deleted with the rest of the history.

## 4. Frontend (ADR-011)

| Concern | Choice |
|---|---|
| Language and build | TypeScript, React, Vite |
| Routing | React Router; every page reachable by URL |
| Server data | TanStack Query: caching, refetch every 5 s while a list is visible, retry on network errors, invalidation after a change (e.g. after replay, the delivery refreshes) |
| API client | Types generated from `docs/api/openapi.yaml` (`openapi-typescript` + `openapi-fetch`), so the UI fails to compile when the API contract changes |
| UI kit | Tailwind CSS with shadcn/ui components (copied into the repo, not a runtime dependency) |
| Charts | Recharts, for the hourly health charts |
| Forms | React Hook Form + Zod; the same rules as the API (URL format, rate limit 1–1000) checked before sending |

Versions (checked at M11c, pinned exactly in `dashboard/package.json`): Vite 8, React 19, React Router 8 (data
router, basename `/dashboard`), TanStack Query 5, Tailwind CSS 4, `openapi-typescript` 7 with `openapi-fetch` 0.17.
TypeScript is 5.9, not 7: `openapi-typescript` declares a peer dependency on TypeScript 5. Node 26 (LTS) for the
Gradle build. shadcn/ui-style components are written by hand into `src/components/ui` as they are needed.

**Structure:**

```
dashboard/
  src/
    api/          generated types, the fetch client (adds X-Hookline-Client, sends cookies), query hooks
    auth/         session check, sign-in page, guard that sends signed-out users to sign-in
    pages/        one folder per page in §2
    components/   status badge, copy button, JSON view, time, data table, empty state, charts
  index.html, vite.config.ts, package.json
```

**Errors:** a `401` anywhere sends the user to sign in and back to the same page afterwards. API problem details
(`application/problem+json`) are shown as a readable message, with the field for validation errors. A `503`
shows "Hookline is busy, retrying" while TanStack Query retries.

**Security:** the API key is typed once, sent once in the sign-in request, and kept nowhere: not in
`localStorage`, `sessionStorage`, the URL or logs. (`localStorage` holds one thing: the theme choice.) The api serves the dashboard with a strict
`Content-Security-Policy` (`default-src 'self'`, no inline scripts), `X-Frame-Options: DENY` and
`Referrer-Policy: same-origin`. Payloads are rendered as text, never as HTML.

## 5. Where it lives and how it runs

- **Same repository**, new folder `dashboard/` (ADR-011). One `git clone` gives the whole project; API changes and
  the UI that uses them land in one commit; the generated types read `docs/api/openapi.yaml` directly.
- **Production / demo:** `./gradlew build` runs the dashboard build (Node is downloaded by the Gradle Node
  plugin, nothing to install) and copies the output into the api jar. The api serves it at `/dashboard`, and
  unknown paths under `/dashboard/` return `index.html` so page URLs work on reload. One process, one origin:
  the cookie just works and no CORS is configured anywhere.
- **Development:** `npm run dev` in `dashboard/` (Vite on port 5173) proxies `/v1` to the api on 8080, so the
  browser still sees one origin. Changes reload instantly.
- **Backend-only builds:** `./gradlew build -PskipDashboard` skips the Node build, for fast backend loops.
- **Build wiring (M11c):** the node-gradle plugin in `api/build.gradle.kts` downloads Node and runs `npm ci` and
  `npm run build` (which first generates `src/api/schema.d.ts` from `openapi.yaml`, so the generated file is not
  committed). The Node download repository is declared in `settings.gradle.kts`: if the plugin added it to the
  api project, Gradle would stop using the settings repositories there. `DashboardConfig` serves the files (hashed
  `assets/` cached for a year, `index.html` `no-cache`, page paths fall back to `index.html`, missing files with an
  extension stay 404; `/` redirects to `/dashboard/`); `DashboardHeadersFilter` adds the headers above.
- **Overview and finish (M11e):** the overview and the endpoint page share one chart (Recharts; attempts per
  hour, stacked) and a 24 h / 7 days picker kept in the URL. A page that throws while rendering shows an error page
  inside the shell (header and sign-out still work), not a blank screen. Dark theme: the `.dark` class on `<html>`
  remaps Tailwind's palette variables to their mirror shade (50 ↔ 950 … 500 stays), so components keep their
  ordinary classes and need no `dark:` variants; `scripts/gen-dark-theme.mjs` generates `theme-dark.css` from
  Tailwind's own values. Chart colours are CSS variables per theme, since SVG attributes can't take classes. The
  header toggle cycles system → light → dark; the choice is applied before the first render, so there is no flash.
- **Pages (M11d):** dialogs use the native `<dialog>` element, not Radix: Radix's scroll lock injects a `<style>`
  tag, which the CSP blocks. Short ids show the *last* 8 characters: UUIDv7 ids start with a timestamp, so their
  first 8 are the same for everything created in the same minute. A just-sent event can be `404` for a moment
  (history lag), so the event page retries `404` for a few seconds. Bulk replay keeps calling with `nextCursor`
  until the API has replayed everything since the chosen time. Forms check the API's rules first (Zod) and put
  the API's per-field `errors` on the matching field.
- **Errors (M11c):** any 401 outside the session routes re-checks the session; the guard then sends the user to
  sign-in with `?next=` (same-app paths only) and back afterwards.

## 6. Milestones

Added to [07 — Backlog](07-backlog.md) as M11a–M11e. Tests are written when the owner asks for them in that task,
as for every milestone.

| | Builds | Done when |
|---|---|---|
| **M11a** Sessions (M) | ADR-010; `dashboard_sessions` migration; the three session routes; "key or session" filter; CSRF header check; cleanup job; openapi | Sign in with curl gets a cookie; the cookie works on `GET /v1/apps`; a `POST` without the header gets `403`; sign-out ends it; an expired session gets `401` |
| **M11b** Read routes for the UI (M) | Endpoint deliveries route and index; `endpoint_stats_hourly` and its writer; the two stats routes; openapi | Stats after an S2 match the attempts table exactly; re-processing a history batch leaves them unchanged |
| **M11c** Dashboard skeleton (M) | `dashboard/` project; generated client; layout, header, sign-in and sign-out, guard; Gradle build serving it at `/dashboard` | `./gradlew build`, then the jar serves the dashboard; sign in, reload any page, sign out |
| **M11d** Pages (L) | Every page and dialog in §2 | Every API action in §2 can be done from the browser: create an app and an endpoint, send a test event, see it delivered, break the endpoint, watch retries and the circuit, replay one, bulk-replay the rest |
| **M11e** Overview and finish (S) | Overview page; health charts; empty, loading and error states; dark theme; README section with screenshots | Someone new can follow the README to a signed-in dashboard showing a delivered test event |

## 7. Risks

| Risk | Handling |
|---|---|
| The UI grows into product work (accounts, portal, analytics) | §1's out-of-scope list; anything new needs a doc change first, like the backend |
| Stats counters drift from the real attempts | Counted from inserted rows only (§3.3); M11b's check compares them with the attempts table after a load run |
| Session cookie misconfigured (missing `HttpOnly`/`Secure`, CSRF gap) | Fixed attributes in one place; M11a's check covers each one |
| Node toolchain slows the backend build | `-PskipDashboard` |
