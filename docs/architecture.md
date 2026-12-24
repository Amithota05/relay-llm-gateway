# Relay design notes

[Request overview](../README.md#request-path) · [Operations](operations.md) · [Demo](demo.md)

## Can this answer be reused?

```mermaid
flowchart TD
  A[Validated request] --> B{Standalone and cacheable?}
  B -->|No| P[Provider]
  B -->|Yes| C[Hash tenant, instructions, schema, route and settings]
  C --> D{Exact normalized prompt in scope?}
  D -->|Yes| L[L1 replay]
  D -->|No| E[Local BGE embedding]
  E --> F[Redis HNSW with scope filter]
  F --> G{Threshold and route guards pass?}
  G -->|Yes| H[L2 replay]
  G -->|No| P
```

[Plan](../src/main/java/dev/relay/Plan.java) decides eligibility. [SemanticCache](../src/main/java/dev/relay/SemanticCache.java) looks for an exact digest before computing a 384-dimensional vector. Short queries can skip the vector path entirely. The tenant and instructions constrain the candidate set before ranking. [Guard](../src/main/java/dev/relay/Guard.java) checks quantities and polarity on all routes. Balanced and strict also check entities. Strict asks a local cross-encoder to confirm the pair.

An embedding failure can safely become a miss. A missing budget balance for a previously initialized tenant must block dispatch. The cost of failing open differs between these two operations.

## Who pays for concurrent requests?

```mermaid
sequenceDiagram
    participant C as Client
    participant G as Gateway
    participant D as PostgreSQL
    participant R as Redis
    participant W as Worker
    C->>G: Chat request with virtual key
    G->>D: Authenticate and read limits
    G->>R: Atomic window checks and cost hold
    alt Limit exceeded
        G-->>C: HTTP 429
    else Admitted
        G->>G: Cache lookup or provider dispatch
        G-->>C: Flush JSON or stream
        G->>W: Hand off usage and request ID
        W->>D: Insert ledger row by request ID
        W->>R: Settle hold after ledger commit
        W->>W: Export telemetry and cache eligible replies
    end
```

[Budget](../src/main/java/dev/relay/Budget.java) reserves for up to two attempts. This prevents two callers from independently consuming the same remaining allowance. A request can be denied even if its answer would have been cached. In the [20-way test](benchmarks/35908e2/chaos.json), five requests were admitted and the final charge was $0.00025 against a $0.005 cap. Admission uses an upper estimate. Reconciliation uses reported usage when available.

[Control](../src/main/java/dev/relay/Control.java) retries settlement. A crash can leave a hold behind. A durable queue and a reconciler keyed by request ID would allow replay after restart. Never clear all holds to repair one request.

## When can traffic switch providers?

```mermaid
stateDiagram-v2
    [*] --> Closed
    Closed --> Open: Ten consecutive failures
    Open --> HalfOpen: Probe permitted after 30 seconds
    HalfOpen --> Closed: Probe succeeds
    HalfOpen --> Open: Probe fails
```

[Proxy](../src/main/java/dev/relay/Proxy.java) keeps a breaker per provider. Before output begins it can dispatch to one alternate provider. Once text reaches the caller, switching could splice two different answers into one stream. A broken stream ends in error. Only a complete eligible text stream with a stop finish and terminal marker can be reused. Cached streams reproduce the answer with new chunk boundaries.
