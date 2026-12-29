# turnward

**Durable control plane for AI agents: human approval, per-tool authorization and token budgets that survive a crash.**

[Português (Brasil)](README.pt-BR.md)

[![ci](https://github.com/caiocv18/turnward/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/caiocv18/turnward/actions/workflows/ci.yml)
[![coverage](https://raw.githubusercontent.com/caiocv18/turnward/badges/coverage.svg)](https://github.com/caiocv18/turnward/actions/workflows/ci.yml)
![license](https://img.shields.io/badge/license-Apache--2.0-blue)

> **Status:** the durable core is being built. A firing alert from Alertmanager or Grafana starts a turn, the turn is stored as events in Postgres, and a worker takes it to a model on Ollama and on to its end. The model is offered no tool yet, so today it only reads the alert and answers; tools and approval run in the tests, against fakes. The real tools over MCP, the approval API, the budgets and Kafka are still planned; the roadmap below tracks them. There is no authentication yet, so keep it off the internet.

## The problem

An LLM agent that runs tools in production is a distributed system with an unreliable, expensive and non-deterministic component in the middle. Most agent frameworks keep the conversation in memory, so a crash in the middle of a turn loses the state, a retry can run a dangerous tool twice, and nobody knows how many tokens each customer is burning.

turnward is the durable layer underneath the agent:

- **Durable turns.** Every agent turn is an event stream in Postgres. A worker that crashes mid-turn is replaced, and the next one rebuilds the state from the events and continues.
- **Safe side effects.** Every external effect is preceded by a `*Started` event. On resume, read-only tools are retried with an idempotency key; a tool with side effects and no recorded outcome becomes `ToolOutcomeUnknown` and goes to a human. It is never blindly re-executed.
- **Human approval and per-tool authorization.** Risky tool calls wait for an approval, and who may approve which tool is decided per tenant from Keycloak claims.
- **Token budgets.** Every LLM call is metered per tenant. A Postgres ledger is the source of truth; Redis enforces the budget with a token bucket that fails closed.

## Use case: incident runbook agent

![Turnward overview: the api and worker roles of one Spring Boot application over a Postgres event store, with the alert webhook and the Ollama model connected, and the planned approval, Anthropic API, MCP and runbook links dashed](docs/arquitetura/overview.svg)

Built and planned parts, the C4 context and containers and two runtime flows are in [`docs/arquitetura/`](docs/arquitetura/README.md), kept current by the `architecture` check ([ADR-0016](docs/adr/0016-living-architecture-checked-in-the-pull-request.md)).

An alert starts a turn. The worker retrieves the matching runbook chunks from pgvector, asks the model what to do, calls tools over MCP, stops for human approval when a tool is risky, and finishes the turn with a resolution. Every step is an event, so the whole turn can be audited and resumed.

## Architecture

Hexagonal architecture in a Maven multi-module build. ArchUnit runs in CI to keep the dependency direction honest: the domain does not import Spring, and adapters do not know each other ([ADR-0001](docs/adr/0001-hexagonal-maven-multimodule-archunit.md)).

| Module | Responsibility |
|---|---|
| `turnward-domain` | `Turn` aggregate, events, state machine, tool policies. Plain Java |
| `turnward-application` | use cases and ports: `EventStore`, `LlmPort`, `ToolPort`, `RunbookSearch`, `BudgetPort`, `Outbox` |
| `turnward-adapter-web` | Alertmanager webhook, approval and query API, OAuth2 resource server |
| `turnward-adapter-persistence` | JDBC event store, outbox, worker lease, Flyway, `PgVectorStore` |
| `turnward-adapter-kafka` | outbox relay, metering consumer |
| `turnward-adapter-llm` | Spring AI (Ollama / Claude API) with Resilience4j |
| `turnward-adapter-mcp-client` | MCP client for remote tools |
| `turnward-adapter-mcp-server` | MCP server exposing turnward's own tools |
| `turnward-adapter-redis` | budget token bucket |
| `turnward-app` | bootstrap; `api` and `worker` roles by profile |

Outside Maven: `agents/log-analyst/` (Python, Google ADK served over MCP), `infra/terraform/` (AWS), `deploy/compose/` (local stack), `docs/adr/` (decisions) and `runbooks/` (fictional runbooks).

## Stack

Java 25 (Temurin) · Spring Boot 4.1 · Spring AI (Ollama, Claude API) · Postgres + pgvector · Kafka (KRaft) · Redis · Keycloak · MCP (Streamable HTTP) · Python + Google ADK · Resilience4j · OpenTelemetry, Prometheus, Grafana, Tempo · JUnit, Testcontainers, Pact, JaCoCo · Terraform on AWS (ECS Fargate, RDS) · GitHub Actions with OIDC.

## Roadmap

- [x] **S0 Preparation:** versions confirmed, public repo with branch protection and signed commits, this README and ADR-0001.
- [ ] **S1 Durable core:** `mvn verify` green with ArchUnit; a webhook starts a turn that queries runbooks in pgvector, calls Ollama with fake tools and ends in `TurnCompleted`; CI with Testcontainers, a JaCoCo gate and a coverage badge. Done: the webhook, the worker and Ollama up to `TurnCompleted`, with the fake tools in the tests only, and CI with the gate and the badge. Left: the runbooks.
- [ ] **S2 Kafka and resilience:** outbox publishes to Kafka without duplicates; token ledger per tenant; budget overflow returns 429; Resilience4j operator order tested; worker crash test passes.
- [ ] **S3 Security and MCP:** Keycloak with two tenants; cross-tenant approval is rejected with 403; MCP server validated with a real client; Python log-analyst as a remote MCP server; Pact contract between Java and Python in CI.
- [ ] **S4 Observability and AWS:** one trace from webhook to LLM to MCP to Python in Tempo; Grafana dashboard; Terraform up and down by workflow with OIDC; recorded demo.

## Running locally

You need Docker with Compose v2 and a JDK 25. `deploy/compose/` runs Postgres and Ollama; the two roles of turnward run on the host, from one jar. Run every command from the root of the repository.

**1. The stack.** The first run downloads about 3.6 GB of images and 1.4 GB of model.

```bash
test -e deploy/compose/.env || sed "s/^SPRING_DATASOURCE_PASSWORD=.*/SPRING_DATASOURCE_PASSWORD=$(openssl rand -hex 24)/" deploy/compose/.env.example > deploy/compose/.env
docker compose -f deploy/compose/compose.yaml up -d
docker compose -f deploy/compose/compose.yaml logs -f ollama-init   # returns when the model is there
```

Postgres listens on 127.0.0.1:5433 and Ollama on 127.0.0.1:11434. A `.env` from before is left alone, so add `SPRING_DATASOURCE_PASSWORD` to it by hand.

**2. The jar.** `./mvnw verify` is the full build, with the tests that need Docker.

```bash
./mvnw -B -ntp -DskipTests package
```

**3. The two roles,** each in a terminal of its own. Export only this variable: the same file may hold the Anthropic key, which must not reach a shared shell. Run one worker, never two, until the worker lease exists.

```bash
export SPRING_DATASOURCE_PASSWORD="$(sed -n 's/^SPRING_DATASOURCE_PASSWORD=//p' deploy/compose/.env)"
java -jar turnward-app/target/turnward-app-0.1.0-SNAPSHOT.jar --spring.profiles.active=api --server.address=127.0.0.1
```

```bash
export SPRING_DATASOURCE_PASSWORD="$(sed -n 's/^SPRING_DATASOURCE_PASSWORD=//p' deploy/compose/.env)"
java -jar turnward-app/target/turnward-app-0.1.0-SNAPSHOT.jar --spring.profiles.active=worker
```

**4. An alert.** The answer to the first request carries the turn id; the second reads the events of that turn. It is done when the last one is `TurnCompleted`.

```bash
curl -sS -X POST http://127.0.0.1:8080/webhooks/alertmanager -H 'Content-Type: application/json' -d '{
  "version": "4", "status": "firing", "receiver": "turnward", "alerts": [{
    "status": "firing", "fingerprint": "readme-1", "startsAt": "2026-12-28T12:00:00Z",
    "labels": {"alertname": "HighErrorRate", "severity": "critical", "service": "checkout-demo"},
    "annotations": {"summary": "5xx above 5% for 10 minutes"}}]}'

curl -sS http://127.0.0.1:8080/turns/TURN_ID/events
```

The same alert again answers with the same turn and `"created": false`; change `startsAt` for a new one. When Ollama is down, the turn shows `LlmCallFailed` and the worker tries again after 10 seconds, then 20, up to 5 minutes; the eighth failed call ends it in `TurnFailed`.

**5. Down.** Stop the two processes with Ctrl+C. Add `-v` to drop the database and the model too.

```bash
docker compose -f deploy/compose/compose.yaml down
```

Set by environment variable, for the process that needs it: `SPRING_AI_OLLAMA_CHAT_MODEL` (default `qwen3:1.7b`; put it in `.env` too, so that Compose downloads it), `SPRING_AI_OLLAMA_BASE_URL`, `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SERVER_PORT` (default 8080).

Kafka, Redis, Keycloak and the observability stack join the Compose file with the parts that use them.

## Container image

`ghcr.io/caiocv18/turnward-app` is the jar above on a Temurin 25 JRE, for `linux/amd64` and `linux/arm64`. `edge` follows `main` and `sha-<short commit>` stays on one commit. Like the jar, one image runs both roles, so there is no second one to keep in step: `SPRING_PROFILES_ACTIVE` picks `api` or `worker`. The process is not root, and the password comes only from the environment.

With the stack of step 1 up, the processes of step 3 stopped (same port, and still one worker, never two) and `SPRING_DATASOURCE_PASSWORD` exported as there:

```bash
docker run -d --name turnward-api --network turnward_default -p 127.0.0.1:8080:8080 \
  -e SPRING_PROFILES_ACTIVE=api -e SPRING_DATASOURCE_PASSWORD \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/turnward \
  --health-cmd 'wget -qO- http://127.0.0.1:8080/turns/00000000-0000-0000-0000-000000000000/events 2>&1 | grep -q "HTTP/1.1 404"' \
  ghcr.io/caiocv18/turnward-app:edge

docker run -d --name turnward-worker --network turnward_default \
  -e SPRING_PROFILES_ACTIVE=worker -e SPRING_DATASOURCE_PASSWORD \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/turnward \
  -e SPRING_AI_OLLAMA_BASE_URL=http://ollama:11434 \
  ghcr.io/caiocv18/turnward-app:edge
```

The health check is not in the image, because only one of the roles listens on a port. There is no health endpoint yet, so the one above reads a turn that does not exist: the answer is 404 only while Postgres answers. JVM flags go in `JDK_JAVA_OPTIONS`. Before step 5, `docker rm -f turnward-api turnward-worker`.

To build it here, from the root: `docker build -f turnward-app/Dockerfile -t turnward-app .` The jar is compiled once, on the platform of the builder, and the final stage of the [Dockerfile](turnward-app/Dockerfile) only copies it, so [`images.yml`](.github/workflows/images.yml) builds arm64 without emulation. Every pull request builds both platforms and runs both roles from the amd64 image, with [`scripts/smoke-image.sh`](scripts/smoke-image.sh); only `main` publishes. `scripts/smoke-image.sh turnward-app` does the same here: it brings its own Postgres and removes it at the end.

## Decisions

Architecture decisions are recorded as ADRs in [`docs/adr/`](docs/adr/README.md).

## License

[Apache License 2.0](LICENSE).
