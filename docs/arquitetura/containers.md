# Containers (C4 level 2)

*[Leia em português](containers.pt-BR.md)*

```mermaid
flowchart TB
    operator([On-call operator])
    monitoring[Grafana / Alertmanager]
    vortexalerts[Vortex<br/>stock alerts]
    subgraph turnward [Turnward]
        api[api role<br/>Spring Boot 4.1, Java 25<br/>turnward-app, profile api]
        worker[worker role<br/>Spring Boot 4.1, Java 25<br/>turnward-app, profile worker]
        events[(Event store<br/>PostgreSQL 18 + pgvector 0.8.2<br/>table events, Flyway V1)]
        runbooks[(Runbook chunks<br/>pgvector)]
    end
    ollama[Ollama<br/>dev and test]
    anthropic[Anthropic Messages API<br/>production]
    vortexmcp[Vortex<br/>MCP server]

    monitoring -->|POST /webhooks/alertmanager<br/>or /webhooks/grafana| api
    operator -->|GET /turns/id/events| api
    vortexalerts -.->|alerts<br/>items 21 and 27| api
    operator -.->|approve or deny a tool<br/>item 37| api
    api -->|StartTurn: append TurnStarted,<br/>expected version 0| events
    api -.->|ApprovalGranted or ApprovalDenied<br/>item 37| events
    worker -->|poller: openTurns every 2 s<br/>AdvanceTurn: load, fold, decide,<br/>append before and after each effect| events
    worker -.->|top-1 runbook in the prompt<br/>item 33| runbooks
    worker -->|LlmPort: POST /api/chat| ollama
    worker -.->|LlmPort, Resilience4j<br/>item 42| anthropic
    worker -.->|ToolPort over MCP<br/>items 26, 30 and 34| vortexmcp

    classDef person fill:#08427b,color:#fff,stroke:#052e56
    classDef container fill:#438dd5,color:#fff,stroke:#2e6295
    classDef store fill:#438dd5,color:#fff,stroke:#2e6295
    classDef planned fill:#fff,color:#333,stroke:#2e6295,stroke-dasharray:6 4
    classDef external fill:#999,color:#fff,stroke:#6b6b6b
    class operator person
    class api,worker container
    class events store
    class monitoring,ollama external
    class runbooks,vortexalerts,vortexmcp,anthropic planned
```

| Legend | |
|---|---|
| Blue | Built: code in `main`, tested |
| Grey | External system in use today |
| White, dashed border | Planned container or external system |
| Solid arrow | The code of that call exists and is tested |
| Dashed arrow | Planned, with the item of the portfolio program that brings it |
| Cylinder | Database |

The two roles are one Spring Boot application, `turnward-app`, started with the `api` or the `worker`
profile. The `api` role serves the alert webhook and reads a turn back: a firing alert becomes
`StartTurn` on `JdbcEventStore`, and a redelivery answers 2xx with the same turn id and writes nothing.
The `worker` role runs `TurnPoller`, one thread that lists the open turns every 2 seconds and moves each
one with `AdvanceTurn`: a turn that fails is logged and waits, and the next one runs all the same. The two
roles never talk to each other; an alert or an approval written by one is found in the stream by the other.
There must be one worker process until the lease exists (ADR-0006), because two would run the same turn.

The worker calls Ollama and has no tool yet: its catalog is empty and its `ToolPort` fails every call, so
the tests are where a turn uses a tool. The whole stack moves to the Vortex demo instance on AWS with
item 45. On a developer's machine, `deploy/compose/compose.yaml` runs Postgres and Ollama, and the two roles
run on the host.

| Container | Path | Notes |
|---|---|---|
| api role | `turnward-app` (`application-api.yml`) | Alert webhook (Alertmanager v4, Grafana contact point v1) and `GET /turns/{id}/events` from `turnward-adapter-web`; tenant from the `tenant` label, default `turnward.webhook.default-tenant`. The approval API comes with item 37 |
| worker role | `turnward-app` (`application-worker.yml`) | Never serves HTTP (`web-application-type: none`). `TurnPoller` on one thread; a failed model call is retried by it, not by Spring AI, after 10 s that double up to 5 min |
| Ollama | `deploy/compose/compose.yaml` | Dev only, model `qwen3:1.7b` with a context of 8192 tokens and thinking off ([ADR-0011](../adr/0011-ollama-dev-anthropic-api-prod.md)) |
| Event store | `turnward-adapter-persistence` | One stream per turn; `UNIQUE(stream_id, version)` decides concurrent writers ([ADR-0002](../adr/0002-event-sourcing-in-postgres.md)) |
| Runbook chunks | `turnward-adapter-persistence` | Planned, item 33: the Vortex runbooks embedded in pgvector |

## Inside the application

Hexagonal, one Maven module per part ([ADR-0001](../adr/0001-hexagonal-maven-multimodule-archunit.md)).
`ArchitectureTest` fails the build when the domain or the application depends on anything beyond the JDK
and themselves, or when one adapter depends on another.

| Module | State | What it holds |
|---|---|---|
| `turnward-domain` | Built | `Turn` (strict fold), `TurnEvent`, `TurnDecider` (pure, at most 8 model calls), `ToolPolicy` (`DANGEROUS` needs approval, only `READ_ONLY` is retried after a crash) |
| `turnward-application` | Built | `StartTurn`, `AdvanceTurn`, `ToolCatalog`; ports `EventStore`, `LlmPort`, `ToolPort` |
| `turnward-adapter-persistence` | Built | `JdbcEventStore`, `TurnEventSerializer`, `UuidV7`, Flyway `V1__create_events.sql` |
| `turnward-app` | Built | Bootstrap with the `api` and `worker` profiles; wires `StartTurn` (`TurnUseCaseConfiguration`) and, for the worker only, `AdvanceTurn`, the empty catalog, the system prompt and `TurnPoller` (`WorkerConfiguration`); `ArchitectureTest` |
| `turnward-adapter-web` | Built (item 20); approval API planned, item 37 | `AlertWebhookController`, `TurnEventsController`, `AlertLabelReader`; only in a web application, so the worker exposes nothing |
| `turnward-adapter-llm` | Built for Ollama (item 32); the Anthropic API with Resilience4j planned, item 42 | `SpringAiLlm`: `LlmPort` on a Spring AI `ChatModel`, which sees the tools and cannot run them; on only when `spring.ai.model.chat` names a model |
| `turnward-adapter-mcp-client` | Planned, item 34 | `ToolPort` over the Vortex MCP tools, fail-closed catalog |
| `turnward-adapter-kafka`, `-redis`, `-mcp-server` | Shells, no dated item | Only a `package-info`; out of the diagrams until an item brings them |
