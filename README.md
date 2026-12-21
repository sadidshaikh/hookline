# Hookline

A multi-tenant webhook delivery platform: tenants send events to one API, and Hookline delivers them
to their customers' HTTPS endpoints with retries, signing, per-endpoint isolation and full delivery history.

**Status:** design complete; implementation in progress (milestone M0). Numbers will appear in
[BENCHMARKS.md](BENCHMARKS.md) only after they are measured.

## Design
- [Requirements](docs/01-requirements.md) · [Capacity](docs/02-capacity.md) · [Architecture](docs/03-architecture.md) · [ADRs](docs/DECISIONS.md)
- [Data model](docs/04-data-model.md) · [Low-level design](docs/04-low-level-design.md) · [API](docs/api/openapi.yaml)
- [Failure modes and security](docs/05-failure-modes-and-security.md) · [Testing and load testing](docs/06-testing-and-load-testing.md) · [Backlog](docs/07-backlog.md)

## Run locally
Requires Docker. Java 25 is downloaded by Gradle if missing.

```bash
cd deploy/compose && docker compose up -d   # (HOOKLINE_REDIS_PORT=6380 etc. if a port is taken) Kafka, Postgres, Redis, kafka-ui :8088, Prometheus :9090, Grafana :3000
./gradlew build
./gradlew :api:bootRun --args='--spring.profiles.active=local'   # local: allows http and localhost endpoints
scripts/create-tenant.sh PayFast             # prints an API key once
```
