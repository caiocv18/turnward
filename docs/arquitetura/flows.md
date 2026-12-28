# Runtime flows

*[Leia em português](flows.pt-BR.md)*

Everything here is code in `main`; a note names the item of the portfolio program that brings what is still
missing.

## Starting a turn

```mermaid
sequenceDiagram
    autonumber
    participant M as Grafana / Alertmanager
    participant W as api role (webhook)
    participant S as StartTurn
    participant E as JdbcEventStore
    participant P as Postgres (events)

    M->>W: POST /webhooks/alertmanager (v4) or /webhooks/grafana (v1)
    W->>W: check every alert first: any invalid one is 400 and starts nothing
    loop each alert with status firing (resolved: no-op with a log)
        W->>S: start(TurnStarted), tenant from the tenant label or the default
    S->>S: TurnId.forAlert(tenant, fingerprint, startsAt)
    S->>E: append(turnId, tenant, expected version 0, [TurnStarted])
    E->>P: in one transaction: current version of the stream
    alt the stream is empty
        E->>P: insert version 1, event id UUIDv7
        P-->>E: committed
        S-->>W: Result(turnId, created = true)
    else redelivery, or another writer won the race
        P-->>E: version is not 0, or events_stream_version_uk violated
        E-->>S: ConcurrencyConflictException
        S-->>W: Result(turnId, created = false), same turn
    end
    end
    W-->>M: 202 with the turn ids, or 503 when the store fails
```

The turn id is derived from the alert, so a redelivered alert finds its stream taken and returns the same
turn: idempotent without a table of its own. A redelivery answers 2xx, never 409, or the sender would retry
a delivery that already worked; a store failure answers 503, because sending the group again is safe.
`GET /turns/{id}/events` reads the stream back (404 when it is empty).

## Advancing a turn

```mermaid
sequenceDiagram
    autonumber
    participant K as worker poller
    participant A as AdvanceTurn
    participant E as EventStore
    participant D as Domain (Turn, TurnDecider)
    participant L as LlmPort
    participant T as ToolPort

    K->>E: openTurns(), 2 s after the last poll ended
    E-->>K: turns with no terminal event, oldest first
    K->>A: run(turnId), one turn at a time
    loop until Halt, or a model call fails
        A->>E: load(turnId)
        A->>D: Turn.fold(events)
        A->>D: TurnDecider.decide(state)
        D-->>A: next command
        alt CallLlm
            A->>E: LlmCallStarted
            A->>L: system prompt, history, tool catalog
            note over L: Ollama today, Anthropic API item 42
            L-->>A: text, tool calls, tokens
            A->>E: LlmCallCompleted, or LlmCallFailed and the run ends
        else ProposeTool
            A->>E: ToolCallProposed, risk from ToolCatalog
        else ExecuteTool (READ_ONLY, SIDE_EFFECT or approved)
            A->>E: ToolCallStarted, idempotency key turnId:toolCallId
            A->>T: execute
            note over T: fakes in the tests, Vortex MCP tools item 34
            T-->>A: result or error
            A->>E: ToolCallCompleted, ToolCallFailed or ToolOutcomeUnknown
        else AwaitApproval (DANGEROUS)
            A->>E: ApprovalRequested
        else Complete or Fail
            A->>E: TurnCompleted, or TurnFailed after 8 model calls
        else Halt
            A-->>K: state: ended, or waiting for a human
        end
    end
    note over K: model call failed, or the run threw: this turn waits 10 s, then 20 s, up to 5 min
```

- Every effect is preceded by its `*Started` event, and no transaction spans an effect. A crash leaves a
  stream the next run can read: a `READ_ONLY` tool that started is run again, any other becomes
  `ToolOutcomeUnknown` and waits for a human.
- A lost append race before an effect makes the run decide again from the new state. After an effect, the
  run reloads and appends the same outcome, so the effect is never repeated.
- A failed model call is one of the 8 the turn has, and nothing below the poller retries it. The wait
  doubles with each failure in a row, so a turn outlives an outage of the model of about 15 minutes. The
  other turns are not held by it.
- `openTurns` lists the turns that wait for a human too. Running one of them again reads its stream and
  halts, which is how the worker notices an approval.
- A stop lets the run in progress finish for up to 8 seconds and starts no other. A run cut after that reads
  as a crash.
- A turn halted in `AWAITING_APPROVAL` moves again only when `ApprovalGranted`, `ApprovalDenied` or
  `ApprovalExpired` is appended. Today only the tests append them; the approval API is item 37.
