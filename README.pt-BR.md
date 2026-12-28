# turnward

**Control plane durável para agentes de IA: aprovação humana, autorização por tool e orçamento de tokens que sobrevivem a um crash.**

[English](README.md)

[![ci](https://github.com/caiocv18/turnward/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/caiocv18/turnward/actions/workflows/ci.yml)
[![coverage](https://raw.githubusercontent.com/caiocv18/turnward/badges/coverage.svg)](https://github.com/caiocv18/turnward/actions/workflows/ci.yml)
![license](https://img.shields.io/badge/license-Apache--2.0-blue)

> **Status:** o núcleo durável está em construção. Um alerta disparado pelo Alertmanager ou pelo Grafana inicia um turno, o turno fica gravado como eventos no Postgres, e um worker o leva até um modelo no Ollama e até o fim. O modelo ainda não recebe nenhuma tool, então hoje ele só lê o alerta e responde; tool e aprovação rodam nos testes, contra fakes. As tools de verdade por MCP, a API de aprovação, os orçamentos e o Kafka ainda são plano; o roadmap abaixo acompanha cada um. Ainda não há autenticação, então não exponha na internet.

## O problema

Um agente de LLM que executa tools em produção é um sistema distribuído com um componente instável, caro e não determinístico no meio. A maioria dos frameworks de agente guarda a conversa em memória: um crash no meio do turno perde o estado, um retry pode executar duas vezes uma tool perigosa e ninguém sabe quantos tokens cada cliente está gastando.

O turnward é a camada durável por baixo do agente:

- **Turnos duráveis.** Cada turno do agente é um stream de eventos no Postgres. Se um worker cai no meio do turno, outro assume, reconstrói o estado a partir dos eventos e continua.
- **Efeitos colaterais seguros.** Todo efeito externo é precedido de um evento `*Started`. Na retomada, tool somente leitura é repetida com chave de idempotência; tool com efeito colateral e sem resultado registrado vira `ToolOutcomeUnknown` e vai para um humano. Nunca é reexecutada às cegas.
- **Aprovação humana e autorização por tool.** Chamada de tool arriscada espera aprovação, e quem pode aprovar cada tool é decidido por tenant, a partir das claims do Keycloak.
- **Orçamento de tokens.** Toda chamada ao LLM é medida por tenant. O ledger no Postgres é a fonte da verdade; o Redis aplica o orçamento com um token bucket fail-closed.

## Caso de uso: agente de runbook de incidentes

![Visão geral do Turnward: os papéis api e worker de uma aplicação Spring Boot sobre um event store no Postgres, com o webhook de alerta e o modelo no Ollama já ligados, e a aprovação, a API da Anthropic, o MCP e os runbooks planejados em tracejado](docs/arquitetura/overview.svg)

O que está construído e o que está planejado, o contexto e os containers do C4 e dois fluxos em execução estão em [`docs/arquitetura/`](docs/arquitetura/README.pt-BR.md), mantidos em dia pelo check `architecture` ([ADR-0016](docs/adr/0016-living-architecture-checked-in-the-pull-request.md)).

Um alerta inicia um turno. O worker busca os trechos de runbook correspondentes no pgvector, pergunta ao modelo o que fazer, chama tools por MCP, para e pede aprovação humana quando a tool é arriscada e encerra o turno com uma resolução. Cada passo é um evento, então o turno inteiro pode ser auditado e retomado.

## Arquitetura

Arquitetura hexagonal num build Maven multi-módulo. O ArchUnit roda no CI para garantir a direção das dependências: o domínio não importa Spring, e os adapters não se conhecem ([ADR-0001](docs/adr/0001-hexagonal-maven-multimodule-archunit.md), em inglês).

| Módulo | Responsabilidade |
|---|---|
| `turnward-domain` | agregado `Turn`, eventos, máquina de estados, políticas de tool. Java puro |
| `turnward-application` | casos de uso e portas: `EventStore`, `LlmPort`, `ToolPort`, `RunbookSearch`, `BudgetPort`, `Outbox` |
| `turnward-adapter-web` | webhook do Alertmanager, API de aprovação e consulta, resource server OAuth2 |
| `turnward-adapter-persistence` | event store JDBC, outbox, lease do worker, Flyway, `PgVectorStore` |
| `turnward-adapter-kafka` | relay do outbox, consumidor da medição |
| `turnward-adapter-llm` | Spring AI (Ollama / Claude API) com Resilience4j |
| `turnward-adapter-mcp-client` | cliente MCP para tools remotas |
| `turnward-adapter-mcp-server` | servidor MCP com as tools do próprio turnward |
| `turnward-adapter-redis` | token bucket do orçamento |
| `turnward-app` | bootstrap; papéis `api` e `worker` por profile |

Fora do Maven: `agents/log-analyst/` (Python, Google ADK servido por MCP), `infra/terraform/` (AWS), `deploy/compose/` (stack local), `docs/adr/` (decisões) e `runbooks/` (runbooks fictícios).

## Stack

Java 25 (Temurin) · Spring Boot 4.1 · Spring AI (Ollama, Claude API) · Postgres + pgvector · Kafka (KRaft) · Redis · Keycloak · MCP (Streamable HTTP) · Python + Google ADK · Resilience4j · OpenTelemetry, Prometheus, Grafana, Tempo · JUnit, Testcontainers, Pact, JaCoCo · Terraform na AWS (ECS Fargate, RDS) · GitHub Actions com OIDC.

## Roadmap

- [x] **S0 Preparação:** versões confirmadas, repo público com branch protection e commits assinados, este README e o ADR-0001.
- [ ] **S1 Núcleo durável:** `mvn verify` verde com ArchUnit; um webhook inicia um turno que consulta runbooks no pgvector, chama o Ollama com tools fake e termina em `TurnCompleted`; CI com Testcontainers, gate do JaCoCo e badge de cobertura. Pronto: o webhook, o worker e o Ollama até `TurnCompleted`, com as tools fake só nos testes, e o CI com o gate e o badge. Falta: os runbooks.
- [ ] **S2 Kafka e resiliência:** o outbox publica no Kafka sem duplicar; ledger de tokens por tenant; orçamento estourado devolve 429; ordem dos operadores do Resilience4j testada; o teste de crash do worker passa.
- [ ] **S3 Segurança e MCP:** Keycloak com dois tenants; aprovação entre tenants recusada com 403; servidor MCP validado num cliente real; log-analyst em Python como servidor MCP remoto; contrato Pact entre Java e Python no CI.
- [ ] **S4 Observabilidade e AWS:** um trace do webhook ao LLM, ao MCP e ao Python no Tempo; dashboard no Grafana; Terraform sobe e desce por workflow com OIDC; demo gravada.

## Rodando localmente

É preciso ter Docker com Compose v2 e um JDK 25. O `deploy/compose/` sobe o Postgres e o Ollama; os dois papéis do turnward rodam no host, do mesmo jar. Rode todos os comandos na raiz do repositório.

**1. A stack.** A primeira vez baixa uns 3,6 GB de imagens e 1,4 GB de modelo.

```bash
test -e deploy/compose/.env || sed "s/^SPRING_DATASOURCE_PASSWORD=.*/SPRING_DATASOURCE_PASSWORD=$(openssl rand -hex 24)/" deploy/compose/.env.example > deploy/compose/.env
docker compose -f deploy/compose/compose.yaml up -d
docker compose -f deploy/compose/compose.yaml logs -f ollama-init   # termina quando o modelo chegou
```

O Postgres escuta em 127.0.0.1:5433 e o Ollama em 127.0.0.1:11434. Um `.env` que já existia fica como está, então ponha `SPRING_DATASOURCE_PASSWORD` nele à mão.

**2. O jar.** `./mvnw verify` é o build completo, com os testes que precisam de Docker.

```bash
./mvnw -B -ntp -DskipTests package
```

**3. Os dois papéis,** cada um no seu terminal. Exporte só esta variável: o mesmo arquivo pode guardar a chave da Anthropic, que não pode chegar a um shell compartilhado. Rode um worker, nunca dois, até existir o lease do worker.

```bash
export SPRING_DATASOURCE_PASSWORD="$(sed -n 's/^SPRING_DATASOURCE_PASSWORD=//p' deploy/compose/.env)"
java -jar turnward-app/target/turnward-app-0.1.0-SNAPSHOT.jar --spring.profiles.active=api --server.address=127.0.0.1
```

```bash
export SPRING_DATASOURCE_PASSWORD="$(sed -n 's/^SPRING_DATASOURCE_PASSWORD=//p' deploy/compose/.env)"
java -jar turnward-app/target/turnward-app-0.1.0-SNAPSHOT.jar --spring.profiles.active=worker
```

**4. Um alerta.** A resposta da primeira requisição traz o id do turno; a segunda lê os eventos desse turno. Acabou quando o último é `TurnCompleted`.

```bash
curl -sS -X POST http://127.0.0.1:8080/webhooks/alertmanager -H 'Content-Type: application/json' -d '{
  "version": "4", "status": "firing", "receiver": "turnward", "alerts": [{
    "status": "firing", "fingerprint": "readme-1", "startsAt": "2026-12-28T12:00:00Z",
    "labels": {"alertname": "HighErrorRate", "severity": "critical", "service": "checkout-demo"},
    "annotations": {"summary": "5xx above 5% for 10 minutes"}}]}'

curl -sS http://127.0.0.1:8080/turns/TURN_ID/events
```

O mesmo alerta de novo responde com o mesmo turno e `"created": false`; troque o `startsAt` para abrir outro. Com o Ollama fora do ar, o turno mostra `LlmCallFailed` e o worker tenta de novo depois de 10 segundos, depois de 20, até 5 minutos; a oitava chamada que falha encerra o turno em `TurnFailed`.

**5. Derrubar.** Pare os dois processos com Ctrl+C. Com `-v`, somem também o banco e o modelo.

```bash
docker compose -f deploy/compose/compose.yaml down
```

Por variável de ambiente, no processo que precisa dela: `SPRING_AI_OLLAMA_CHAT_MODEL` (padrão `qwen3:1.7b`; ponha também no `.env`, para o Compose baixar o modelo), `SPRING_AI_OLLAMA_BASE_URL`, `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` e `SERVER_PORT` (padrão 8080).

Kafka, Redis, Keycloak e a stack de observabilidade entram no Compose junto com as partes que usam cada um.

## Imagem do contêiner

`ghcr.io/caiocv18/turnward-app` é o jar acima sobre um JRE 25 do Temurin, para `linux/amd64` e `linux/arm64`. `edge` acompanha a `main` e `sha-<commit curto>` fica num commit só. Como o jar, uma única imagem roda os dois papéis, sem uma segunda para manter em dia: `SPRING_PROFILES_ACTIVE` escolhe `api` ou `worker`. O processo não é root, e a senha vem só do ambiente.

Com a stack do passo 1 no ar, os processos do passo 3 parados (a porta é a mesma, e continua sendo um worker, nunca dois) e `SPRING_DATASOURCE_PASSWORD` exportada como lá:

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

O health check não está na imagem, porque só um dos papéis escuta numa porta. Ainda não há endpoint de health, então o de cima lê um turno que não existe: a resposta só é 404 enquanto o Postgres responde. As opções da JVM vão em `JDK_JAVA_OPTIONS`. Antes do passo 5, `docker rm -f turnward-api turnward-worker`.

Para construir aqui, na raiz: `docker build -f turnward-app/Dockerfile -t turnward-app .` O jar é compilado uma vez, na plataforma de quem constrói, e o estágio final do [Dockerfile](turnward-app/Dockerfile) só o copia, então o [`images.yml`](.github/workflows/images.yml) monta o arm64 sem emulação. Todo pull request constrói as duas plataformas e roda os dois papéis a partir da imagem amd64, com o [`scripts/smoke-image.sh`](scripts/smoke-image.sh); só a `main` publica. `scripts/smoke-image.sh turnward-app` faz o mesmo aqui: ele traz o próprio Postgres e o remove no fim.

## Decisões

As decisões de arquitetura ficam registradas como ADRs, em inglês, em [`docs/adr/`](docs/adr/README.md).

## Licença

[Apache License 2.0](LICENSE).
