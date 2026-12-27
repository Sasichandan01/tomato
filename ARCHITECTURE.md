# Architecture — Tomato Live

Tomato Live is a single-deployable Spring Boot 3.4.5 (Java 21) backend designed for ~50,000 orders/day in one city (~35 orders/min average, ~350 orders/min at 10× peak hour), with zero double assignments, strict rider capacity limits, live rider location tracking, updating ETA, and grounded AI support.

---

## 1. System & Deployment Diagram

```mermaid
flowchart LR
    Client["Customer / Restaurant / Rider / Evaluator"] -->|HTTPS :443| Caddy["Caddy 2 (TLS + flush_interval -1)"]
    Payment["Payment Provider"] -->|"POST /api/payments/webhook (HMAC)"| Caddy

    subgraph Docker["Docker Network (AWS EC2 t3.small, Mumbai ap-south-1)"]
        Caddy -->|HTTP :8080| App["Spring Boot API + Background Workers"]
        App -->|Source of truth + Flyway V1-V6| PG[("PostgreSQL 16")]
        App -->|"GEO / Streams / Pub-Sub / Rate Limit"| Redis[("Redis 7 (AOF)")]
    end

    App -->|"Function calling (optional)"| Gemini["Gemini REST API"]
    App -.fallback.-> Tpl["TemplateSupportAssistant"]
```

Only ports `80` and `443` (plus restricted SSH `22`) are open on the EC2 host. PostgreSQL, Redis, and the Spring Boot container run strictly on the private Docker network with no host-exposed ports. Caddy handles automatic Let's Encrypt TLS termination and sets `flush_interval -1` so SSE tracking streams are never buffered.

### Application Module Layout (`com.tomato`)
- `controller/` — REST and SSE endpoints (`Health`, `Auth`, `ActorSeed`, `Order`, `OrderTracking`, `PaymentWebhook`, `Rider`, `Dispatch`, `Support`).
- `service/` — Domain logic, state machine, webhook verification, Redis GEO location tracking, async dispatch worker, offer expiry/re-queue scheduler, batching, surge evaluation, SSE Pub/Sub fan-out, ETA math, rate limiting, and grounded AI support.
- `repository/` — Spring Data JPA repositories with conditional updates and row-level locking queries.
- `entity/` & `dto/` — JPA entities/enums and one-record-per-file request/response DTOs.
- `event/` — Spring application events published strictly `AFTER_COMMIT`.
- `security/` — Stateless HS256 JWT auth filter and Redis Lua token-bucket rate-limit filter.
- `config/` & `exception/` — Security, Redis Pub/Sub, scheduling, admin account bootstrap, and uniform `ErrorResponse` handling.

---

## 2. Async Dispatch & Race-Safe Accept Flow

```mermaid
sequenceDiagram
    participant Rest as Restaurant
    participant API as OrderService
    participant PG as PostgreSQL 16
    participant Stream as Redis Stream (dispatch:orders)
    participant Worker as DispatchWorker
    participant Geo as Redis GEO (riders:geo)
    participant Rider as Rider(s)

    Rest->>API: POST /api/orders/{id}/status (READY)
    API->>PG: Update status=READY, ready_at=now() (COMMIT)
    PG-->>API: Committed
    API->>Stream: XADD dispatch:orders (AFTER_COMMIT)

    Worker->>Stream: XREADGROUP dispatch-workers
    Worker->>Geo: GEOSEARCH sorted by distance (5 km / 8 km surge)
    Worker->>PG: Filter online (<60s), not previously expired/rejected, load < capacity
    Worker->>PG: INSERT delivery_offers (PENDING, TTL=30s)
    Note over PG: Partial unique index allows at most 1 PENDING offer per order

    Rider->>API: POST /api/riders/{id}/offers/{offerId}/accept
    API->>PG: BEGIN TX -> Lock rider row (FOR UPDATE)
    API->>PG: Conditional UPDATE offer (PENDING & unexpired)
    API->>PG: Conditional UPDATE order (READY & rider_id IS NULL)
    API->>PG: Verify (active orders + pending offers) <= capacity
    API->>PG: Assign shared batch_id if compatible active order exists -> COMMIT
    API-->>Rider: 200 OK (or rollback -> 409 Conflict)
```

---

## 3. Data Model

### PostgreSQL Schema (Source of Truth, Flyway `V1`–`V6`)

```mermaid
erDiagram
    users ||--o| restaurants : "id = users.id"
    users ||--o| riders : "id = users.id"
    users ||--o{ orders : "customer_id"
    restaurants ||--o{ orders : "restaurant_id"
    riders ||--o{ orders : "rider_id (nullable)"
    orders ||--o{ order_items : "order_id"
    orders ||--o{ payment_events : "order_id"
    orders ||--o{ delivery_offers : "order_id"
    riders ||--o{ delivery_offers : "rider_id"

    users {
        uuid id PK
        varchar role "CUSTOMER|RESTAURANT|RIDER|ADMIN"
        varchar email UK
        varchar name
        varchar password_hash
        timestamptz created_at
    }
    restaurants {
        uuid id PK
        varchar name
        double lat
        double lng
    }
    riders {
        uuid id PK
        int capacity "CHECK >= 1"
        timestamptz created_at
    }
    orders {
        uuid id PK
        uuid customer_id FK
        uuid restaurant_id FK
        uuid rider_id FK
        varchar status "PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED"
        varchar payment_status "UNPAID|PAID"
        numeric total "CHECK > 0"
        double delivery_lat
        double delivery_lng
        varchar idempotency_key
        varchar request_hash "SHA-256 (64 hex)"
        uuid batch_id "nullable (V6)"
        timestamptz created_at
        timestamptz accepted_at
        timestamptz ready_at
        timestamptz picked_up_at
        timestamptz delivered_at
        timestamptz cancelled_at
    }
    order_items {
        uuid id PK
        uuid order_id FK
        varchar item_name
        int quantity "CHECK >= 1"
        numeric unit_price "CHECK > 0"
    }
    payment_events {
        varchar event_id PK
        uuid order_id FK
        varchar event_type
        numeric amount "CHECK > 0"
        timestamptz received_at
    }
    delivery_offers {
        uuid id PK
        uuid order_id FK
        uuid rider_id FK
        varchar status "PENDING|ACCEPTED|EXPIRED|REJECTED|CANCELLED"
        timestamptz expires_at
        timestamptz created_at
        timestamptz responded_at
    }
```

#### Key Constraints & Indexes
- `orders`: `UNIQUE (customer_id, idempotency_key)` prevents duplicate order creation; indexes on `(status)`, `(rider_id)`, and partial index on `(batch_id) WHERE batch_id IS NOT NULL`.
- `delivery_offers`: partial unique index `uq_delivery_offers_one_pending_per_order` on `(order_id) WHERE status = 'PENDING'` guarantees at most one open offer per order even under concurrent dispatch workers. Additional indexes cover `(status, expires_at)`, `(rider_id, status)`, and `(order_id, rider_id)`.
- `payment_events`: `event_id` primary key enforces atomic idempotency via `INSERT ... ON CONFLICT DO NOTHING`.
- JPA uses `ddl-auto: validate` and `open-in-view: false`, so Flyway migrations (`V1`–`V6`) are the sole schema authority.

### Redis Data Structures (Ephemeral / Reconstructable)

| Key / Channel Pattern | Type | Purpose |
|---|---|---|
| `riders:geo` | Sorted Set (GEO) | Rider coordinates (`GEOADD riders:geo <lng> <lat> <riderId>`) queried via `GEOSEARCH` ascending by distance. |
| `riders:last_seen` | Hash | `<riderId> -> <epochMillis>` for 60 s online cutoff without writing Postgres on every 5 s ping. |
| `dispatch:orders` | Stream | Consumer-group (`dispatch-workers`) async queue populated `AFTER_COMMIT` when orders become `READY`. |
| `tracking:order:{orderId}` | Pub/Sub Channel | Live order status transitions published `AFTER_COMMIT` to connected SSE emitters. |
| `tracking:rider:{riderId}` | Pub/Sub Channel | Live rider location pings fanned out to SSE subscribers tracking that rider's active orders. |
| `ratelimit:tb:{bucket}:{clientKey}` | Hash (Lua) | Atomic token-bucket state with `PEXPIRE` for smooth refill (`auth`, `orders`, `location`, `api`). |

---

## 4. Core Invariants & Failure Handling

- **Zero double assignment:** Enforced at three layers — partial unique index (`delivery_offers` pending per order), strict lock order (`rider -> delivery_offers -> orders`) inside a single `@Transactional` accept, and conditional SQL updates (`status = 'PENDING' AND expires_at > now()`, `status = 'READY' AND rider_id IS NULL`). Any race conflict rolls back and returns `409 Conflict`.
- **Strict rider capacity:** Rider row lock serializes concurrent accepts for the same rider and verifies `(active orders + pending offers) <= capacity` before commit.
- **Accept after expiry:** Conditional update checks `expires_at > now()` in Postgres (not just app memory), while `OfferExpiryScheduler` expires stale `PENDING` offers and re-queues the order so the next nearest rider receives it.
- **Redis loss safety:** PostgreSQL is the sole source of truth. If Redis restarts or drops messages, `OfferExpiryScheduler` scans for unassigned `READY` orders with no `PENDING` offer and re-enqueues them onto `dispatch:orders`.
- **Idempotency & replay protection:**
  - `POST /api/orders` stores SHA-256 `request_hash` alongside `(customer_id, idempotency_key)`: same key + same body returns `200`, different body returns `422`.
  - `POST /api/payments/webhook` verifies HMAC-SHA256 over raw body bytes (`t=<unix>,v1=<hex>`) in constant time within ±300 s, checks amount == `order.total`, and atomically inserts `event_id` (duplicate returns `409` with zero side effects).
- **Grounded AI support:** `POST /api/support/ask` exposes only read-only tool functions (`getOrderStatus`, `getDeliveryEtaAndLocation`, `classifyDelayReason`) backed by Postgres/Redis. Delay codes come purely from deterministic code rules (`DelayReason`). If `GEMINI_API_KEY` is absent or Gemini fails/times out, `TemplateSupportAssistant` answers from the exact same facts.

---

## 5. Key Trade-offs

| Decision | Chosen Approach | Alternative Considered | Rationale |
|---|---|---|---|
| **Service topology** | Modular single deployable (`com.tomato`) | Microservices | Easier to run, debug, and keep strict transactional invariants on dispatch/accept without distributed transactions. Horizontal scaling is still straightforward because auth is stateless JWT and Redis coordinates queue, rate limits, and Pub/Sub. |
| **Rider location writes** | Redis GEO + `riders:last_seen` hash | Postgres row insert/update per 5 s ping | At 100+ riders pinging every 5 s (20+ writes/s, much higher at city scale), Redis avoids DB write amplification while supporting sub-millisecond radius queries. No early Redis `.limit()` is applied so offline riders near the center never mask online riders farther within the radius. |
| **Realtime transport** | SSE (`SseEmitter`) + Redis Pub/Sub | WebSockets | Order tracking is unidirectional server → client. SSE works cleanly over standard HTTP/HTTPS proxies (`flush_interval -1`, 15 s heartbeat) with native reconnect support and zero extra protocol overhead. |
| **ETA calculation** | Straight-line Haversine / `25 km/h` | External routing/maps API | Deterministic, zero latency, zero API cost/rate limits; computes rider → restaurant → customer before pickup and rider → customer after pickup. |
| **Rate limiter** | Atomic Redis Lua token bucket (fail-open) | External gateway / Bucket4j library | Zero extra dependencies, smooth refill without fixed-window spikes, and fails open if Redis briefly hiccups so traffic isn't dropped. |
| **Same-route batching** | Pair up to 2 orders within `0.5 km` pickup / `1.5 km` drop-off | Full VRP route solver | Simple, predictable O(active load) check that shares a `batch_id` inside the same accept transaction while strictly preserving capacity. |
| **Surge dispatch** | Citywide ratio `unassignedReady / onlineNearbyRiders >= 1.5` expands radius `5 -> 8 km` and adds `1.0 km` penalty per active/pending order | Dynamic pricing / ML demand forecast | Directly solves assignment starvation and hot-rider overload under spikes with a single admin observability endpoint (`GET /api/dispatch/surge`). |
| **Deployment** | Single EC2 (`t3.small`) + Docker Compose + Caddy | ALB + ECS + RDS + ElastiCache | Lowest cost and fastest setup for assignment scale while keeping HTTPS, automatic cert renewal, and zero public DB/Redis exposure. |

### Scaling Beyond One Instance
Because state is externalized into PostgreSQL and Redis:
1. Run 2+ Spring Boot instances behind an AWS Application Load Balancer (idle timeout > heartbeat interval; 15 s heartbeat is already enabled).
2. Move PostgreSQL to RDS and Redis to ElastiCache (AOF/replication).
3. Redis Streams consumer groups split dispatch work across workers automatically, PostgreSQL row locks/constraints keep accepts race-safe across replicas, and Redis Pub/Sub delivers SSE updates regardless of which instance holds the customer's stream.
