# Containers (C4 nível 2)

*[Read in English](containers.md)*

```mermaid
flowchart TB
    operator([Operador de plantão])
    monitoring[Grafana / Alertmanager]
    vortexalerts[Vortex<br/>alertas de estoque]
    subgraph turnward [Turnward]
        api[papel api<br/>Spring Boot 4.1, Java 25<br/>turnward-app, perfil api]
        worker[papel worker<br/>Spring Boot 4.1, Java 25<br/>turnward-app, perfil worker]
        events[(Event store<br/>PostgreSQL 18 + pgvector 0.8.2<br/>tabela events, Flyway V1)]
        runbooks[(Trechos de runbook<br/>pgvector)]
    end
    ollama[Ollama<br/>dev e teste]
    anthropic[Anthropic Messages API<br/>produção]
    vortexmcp[Vortex<br/>servidor MCP]

    monitoring -->|POST /webhooks/alertmanager<br/>ou /webhooks/grafana| api
    operator -->|GET /turns/id/events| api
    vortexalerts -.->|alertas<br/>itens 21 e 27| api
    operator -.->|aprova ou nega uma tool<br/>item 37| api
    api -->|StartTurn: append de TurnStarted,<br/>versão esperada 0| events
    api -.->|ApprovalGranted ou ApprovalDenied<br/>item 37| events
    worker -->|poller: openTurns a cada 2 s<br/>AdvanceTurn: load, fold, decide,<br/>append antes e depois de cada efeito| events
    worker -.->|runbook top-1 no prompt<br/>item 33| runbooks
    worker -->|LlmPort: POST /api/chat| ollama
    worker -.->|LlmPort, Resilience4j<br/>item 42| anthropic
    worker -.->|ToolPort por MCP<br/>itens 26, 30 e 34| vortexmcp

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

| Legenda | |
|---|---|
| Azul | Construído: código no `main`, testado |
| Cinza | Sistema externo em uso hoje |
| Branco, borda tracejada | Container ou sistema externo planejado |
| Seta contínua | O código dessa chamada existe e tem teste |
| Seta tracejada | Planejada, com o item do programa de portfólio que a traz |
| Cilindro | Banco de dados |

Os dois papéis são uma aplicação Spring Boot só, `turnward-app`, iniciada com o perfil `api` ou `worker`.
O papel `api` serve o webhook de alerta e lê um turno de volta: um alerta disparado vira `StartTurn` sobre
o `JdbcEventStore`, e um reenvio responde 2xx com o mesmo id de turno, sem gravar nada.
O papel `worker` roda o `TurnPoller`, uma thread que lista os turnos abertos a cada 2 segundos e move cada
um com o `AdvanceTurn`: um turno que falha vai para o log e espera, e o seguinte roda do mesmo jeito. Os
dois papéis nunca se falam; um alerta ou uma aprovação que um grava, o outro encontra no stream. Só pode
haver um processo worker até existir o lease (ADR-0006), porque dois rodariam o mesmo turno.

O worker chama o Ollama e ainda não tem tool: o catálogo está vazio e o `ToolPort` dele falha toda chamada,
então é nos testes que um turno usa uma tool. A pilha inteira vai para a instância da demo do Vortex na AWS
com o item 45. Na máquina de quem desenvolve, o `deploy/compose/compose.yaml` sobe o Postgres e o Ollama, e
os dois papéis rodam no host.

| Container | Caminho | Notas |
|---|---|---|
| papel api | `turnward-app` (`application-api.yml`) | Webhook de alerta (Alertmanager v4, contact point do Grafana v1) e `GET /turns/{id}/events`, do `turnward-adapter-web`; tenant pelo label `tenant`, com padrão em `turnward.webhook.default-tenant`. A API de aprovação chega com o item 37 |
| papel worker | `turnward-app` (`application-worker.yml`) | Nunca serve HTTP (`web-application-type: none`). `TurnPoller` numa thread só; quem repete uma chamada ao modelo que falhou é ele, não o Spring AI, depois de 10 s que dobram até 5 min |
| Ollama | `deploy/compose/compose.yaml` | Só em dev, modelo `qwen3:1.7b` com contexto de 8192 tokens e thinking desligado ([ADR-0011](../adr/0011-ollama-dev-anthropic-api-prod.md)) |
| Event store | `turnward-adapter-persistence` | Um stream por turno; `UNIQUE(stream_id, version)` decide entre escritores concorrentes ([ADR-0002](../adr/0002-event-sourcing-in-postgres.md)) |
| Trechos de runbook | `turnward-adapter-persistence` | Planejado, item 33: os runbooks do Vortex com embedding no pgvector |

## Dentro da aplicação

Hexagonal, um módulo Maven por parte ([ADR-0001](../adr/0001-hexagonal-maven-multimodule-archunit.md)).
O `ArchitectureTest` quebra o build quando o domínio ou a aplicação dependem de algo além do JDK e deles
mesmos, ou quando um adapter depende de outro.

| Módulo | Estado | O que guarda |
|---|---|---|
| `turnward-domain` | Construído | `Turn` (fold estrito), `TurnEvent`, `TurnDecider` (puro, no máximo 8 chamadas ao modelo), `ToolPolicy` (`DANGEROUS` exige aprovação, só `READ_ONLY` é repetida depois de um crash) |
| `turnward-application` | Construído | `StartTurn`, `AdvanceTurn`, `ToolCatalog`; portas `EventStore`, `LlmPort`, `ToolPort` |
| `turnward-adapter-persistence` | Construído | `JdbcEventStore`, `TurnEventSerializer`, `UuidV7`, Flyway `V1__create_events.sql` |
| `turnward-app` | Construído | Bootstrap com os perfis `api` e `worker`; liga o `StartTurn` (`TurnUseCaseConfiguration`) e, só no worker, o `AdvanceTurn`, o catálogo vazio, o prompt de sistema e o `TurnPoller` (`WorkerConfiguration`); `ArchitectureTest` |
| `turnward-adapter-web` | Construído (item 20); API de aprovação planejada, item 37 | `AlertWebhookController`, `TurnEventsController`, `AlertLabelReader`; só numa aplicação web, então o worker não expõe nada |
| `turnward-adapter-llm` | Construído para o Ollama (item 32); API da Anthropic com Resilience4j planejada, item 42 | `SpringAiLlm`: a porta `LlmPort` sobre um `ChatModel` do Spring AI, que vê as tools e não consegue rodá-las; só liga quando `spring.ai.model.chat` diz um modelo |
| `turnward-adapter-mcp-client` | Planejado, item 34 | `ToolPort` sobre as tools MCP do Vortex, catálogo fail-closed |
| `turnward-adapter-kafka`, `-redis`, `-mcp-server` | Cascas, sem item datado | Só um `package-info`; fora dos diagramas até um item trazê-los |
