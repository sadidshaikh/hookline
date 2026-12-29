# Hookline: rules for coding sessions

## Source of truth
- The design lives in `docs/` (01 requirements → 07 backlog, `DECISIONS.md`, `api/openapi.yaml`). Follow it.
  The original PDF is superseded. If code needs to differ from the design, change the doc (or add an ADR) in the same commit.
- Work milestone by milestone from `docs/07-backlog.md`; tick items as they are done.
- ★ items and these classes are written or reviewed line by line by the owner, so explain them, don't just generate them:
  `OffsetTracker`, `DeliveryConsumerLoop`, `PartitionPauser`, the two Lua scripts, `Router`, `IdempotencyService`, `SafeDnsResolver`.

## Stack
- Java 25 (Gradle toolchain), Spring Boot 4.2.x, Spring MVC on virtual threads, Spring for Apache Kafka,
  JdbcTemplate + Flyway, Redis (Lettuce + Lua), Apache HttpClient 5, Micrometer/Prometheus.
- Gradle Kotlin DSL build scripts; application code is Java. Versions: `gradle/libs.versions.toml` and the Spring Boot BOM.
- Modules: `common` (messages, ids, signing, ssrf, topic names), `api`, `worker`, `mock-receiver`; `dashboard/` (React + TypeScript, built by the api's Gradle build).
- `api` owns the schema: migrations in `api/src/main/resources/db/migration`.

## Commands
- Build: `./gradlew build`
- Infra (1 broker): `cd deploy/compose && docker compose up -d`; 3 brokers: add `-f compose.yaml -f compose.cluster.yaml`
- Run a service: `./gradlew :api:bootRun --args='--spring.profiles.active=local'` (8080), `:worker:bootRun --args='--spring.profiles.active=local'` (8081), `:mock-receiver:bootRun` (8090)
- Fast retry ladder (~40 s instead of ~7.5 h) for checks and demos: worker profiles `local,fast-retries`
- Give mock-receiver an endpoint's secret (from stdin, never echoed): `… | scripts/register-receiver-secret.sh <n>`

- Create a tenant (prints its API key once): `scripts/create-tenant.sh <name>`
- Web dashboard (M11): built into the api jar, `localhost:8080/dashboard`; dev server `cd dashboard && npm run dev` (5173, proxies `/v1`); backend-only build `./gradlew build -PskipDashboard`
- Grafana dashboard `localhost:3000` (folder Hookline, no login to view); alerts `localhost:9090/alerts`. Prometheus scrapes api/worker on 8080/8081.

## Rules
- Tests: write test files only when the owner asks for them in that task.
- Git: this repo commits as `sadidshaikh <shaikhsadid431@gmail.com>` (set in `.git/config`), never the work identity.
  Check `git config user.email` before committing. Remote uses the `personal.github.com` SSH alias. Never push unless asked.
- Headline numbers (throughput, latency) come only from measured runs recorded in `BENCHMARKS.md`.
