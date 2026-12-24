# Tomato Live

Backend service for real-time food delivery order lifecycle, signed payment webhooks, Redis GEO rider tracking, race-safe asynchronous dispatch, SSE live tracking with updating ETA, and grounded AI support.

> **Live URL:** _TBD (to be added after EC2 + Caddy HTTPS deployment)_  
> **API Docs (Swagger UI):** `/docs` (OpenAPI JSON at `/v3/api-docs`)

---

## Architecture

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] --> API[Spring Boot API]
    P[Payment Provider] -->|HMAC Webhook| API
    API -->|Source of truth| PG[(PostgreSQL 16)]
    API -->|GEO + last_seen| RGEO[(Redis 7 GEO)]
    API -->|AFTER_COMMIT event| RSTR[(Redis Streams: dispatch:orders)]
    RSTR --> W[Dispatch Worker]
    W --> RGEO
    W --> PG
    S[Offer Expiry & Safety-Net Scheduler] --> PG
    S --> RSTR
    API -->|AFTER_COMMIT & location pings| RPS[(Redis Pub/Sub)]
    RPS --> SSE[SSE Tracking Gateway]
    SSE --> C
    API -->|Tool facts| SUP[Support Service]
    SUP -->|Function calling| GEM[Gemini API]
    SUP -.fallback.-> TPL[Template Assistant]
```

### Key Design Decisions
- **PostgreSQL is the source of truth:** Redis holds fast location indexes, the dispatch stream, and pub/sub notifications. If Redis loses data, the safety-net scheduler re-queues `READY` orders that have no rider and no `PENDING` offer.
- **Zero double assignment & strict capacity:**
  - Partial unique index on `delivery_offers(order_id) WHERE status = 'PENDING'` allows at most one open offer per order.
  - Accepting an offer runs in a single database transaction with a rider row lock (`SELECT ... FOR UPDATE`), conditional update on the offer (`status = 'PENDING' AND expires_at > now()`), conditional update on the order (`status = 'READY' AND rider_id IS NULL`), and an atomic `(active orders + pending offers) <= capacity` check. Any conflict rolls back and returns `409`.
- **Idempotency everywhere it matters:**
  - Orders enforce unique `(customer_id, idempotency_key)`. Same key + same request body returns the original order (`200`); same key + different body returns `422`.
  - Payment webhook verifies HMAC-SHA256 over raw body bytes (`t=<unix>,v1=<hex>`), rejects stale timestamps (> 5 min) and amount mismatches, and inserts `event_id` with `ON CONFLICT DO NOTHING` (duplicate returns `409` with no side effects).
- **Grounded AI support:** `POST /api/support/ask` reads real facts from Postgres and Redis via tool functions. Delay reasons are computed by deterministic rules in code (`DelayReason`). If `GEMINI_API_KEY` is unset or Gemini fails/times out, a deterministic template fallback responds using the same facts.

---

## Tech Stack
- **Runtime:** Java 21, Spring Boot `3.4.5`, Maven
- **Security:** Spring Security (stateless), HS256 JWT (`jjwt` `0.12.6`), BCrypt, Bean Validation
- **Data:** PostgreSQL 16 (Spring Data JPA `ddl-auto=validate`, `open-in-view=false`, Flyway migrations `V1`–`V5`)
- **Realtime & Queue:** Redis 7 (GEO, Streams consumer group, Pub/Sub), Spring `SseEmitter`
- **Docs:** `springdoc-openapi-starter-webmvc-ui` served at `/docs`
- **AI:** Gemini REST API via Spring `RestClient` (function calling + template fallback)
- **Testing:** JUnit 5, MockMvc, Testcontainers (`1.21.4` for Docker Engine 29 compatibility)

---

## Local Setup

### Prerequisites
- Java 21+
- Maven 3.9+
- Docker & Docker Compose
- Python 3.10+ (for the simulator; standard library only)

### 1. Configure Environment Variables
```bash
cp .env.example .env
```
Edit `.env` and set at least:
- `POSTGRES_PASSWORD` (any local password)
- `JWT_SECRET` (at least 32 bytes; e.g. `openssl rand -hex 32`)
- `PAYMENT_WEBHOOK_SECRET` (e.g. `whsec_aiopen_r2_test`)
- `EVAL_ACTORS_ENABLED=true` (only when running the simulator or eval hooks)

Optional variables:
| Variable | Default | Purpose |
|---|---|---|
| `SERVER_PORT` | `8080` | HTTP port |
| `POSTGRES_HOST` / `POSTGRES_PORT` / `POSTGRES_DB` / `POSTGRES_USER` | `localhost` / `5432` / `tomato` / `tomato` | PostgreSQL connection |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | Redis connection |
| `JWT_EXPIRATION_MINUTES` | `1440` | JWT TTL |
| `ADMIN_EMAIL` / `ADMIN_PASSWORD` | empty | Seeds one `ADMIN` account at startup if both set |
| `PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | `300` | Replay window for `X-Signature` timestamp |
| `RIDER_OFFLINE_THRESHOLD_SECONDS` | `60` | Riders silent longer than this are excluded from dispatch |
| `RIDER_DEFAULT_SEARCH_RADIUS_KM` | `5` | Geo search radius for nearest riders |
| `DISPATCH_WORKER_ENABLED` | `true` | Enable/disable Redis Streams consumer |
| `DISPATCH_OFFER_TTL_SECONDS` | `30` | Offer acceptance timeout before re-dispatch |
| `TRACKING_AVERAGE_SPEED_KMH` | `25` | Assumed city speed for Haversine ETA |
| `GEMINI_API_KEY` | empty | Enables Gemini tool-calling in `/api/support/ask` (falls back if empty) |
| `GEMINI_MODEL` | `gemini-3.1-flash-lite` | Gemini model name |

### 2. Start PostgreSQL & Redis
```bash
docker compose up -d
docker compose ps
```

### 3. Run the Backend
```bash
set -a && source .env && set +a
mvn -f backend/pom.xml spring-boot:run
```
Verify:
- Health: `curl -i http://localhost:8080/health`
- Swagger UI: [http://localhost:8080/docs](http://localhost:8080/docs)
- OpenAPI JSON: [http://localhost:8080/v3/api-docs](http://localhost:8080/v3/api-docs)

---

## API Overview

| Method & Path | Auth | Description |
|---|---|---|
| `GET /health` | Public | Checks PostgreSQL (`SELECT 1`) and Redis (`PING`); returns `200` or `503`. |
| `GET /docs` | Public | Interactive Swagger UI (OpenAPI JSON at `/v3/api-docs`). |
| `POST /auth/register` | Public | Register a `CUSTOMER`, `RESTAURANT`, or `RIDER` and return a JWT. |
| `POST /auth/login` | Public | Authenticate with email/password and return a JWT. |
| `GET /auth/me` | JWT | Current authenticated user profile. |
| `POST /api/eval/actors` | Public (if `EVAL_ACTORS_ENABLED=true`) | Seed riders, restaurants, and customers near `(lat, lng)` with JWTs. |
| `POST /api/orders` | `CUSTOMER` | Create order (requires `Idempotency-Key` header). `201` created, `200` replay, `422` key mismatch. |
| `GET /api/orders/{id}` | Owner / Assigned Rider / Admin | Get order details (`id`, `status`, `paymentStatus`, `total`, timestamps, `riderId`). |
| `POST /api/orders/{id}/status` | Role-checked | Advance order state machine or cancel according to role rules. |
| `GET /api/orders/{id}/track` | Owner / Assigned Rider / Admin | SSE stream emitting initial snapshot, live status updates, rider location, and ETA. |
| `POST /api/payments/webhook` | HMAC `X-Signature` | Process signed `payment.succeeded` webhook idempotently and move `PLACED -> ACCEPTED`. |
| `POST /api/riders/{id}/location` | Rider (self) / Admin | Store rider location in Redis GEO and refresh `last_seen` timestamp. |
| `GET /api/riders/{id}/offers` | Rider (self) / Admin | List active non-expired `PENDING` offers (`{"offers":[{"offer_id","order_id"}]}`). |
| `POST /api/riders/{id}/offers/{offerId}/accept` | Rider (self) / Admin | Atomically accept offer (`200`) or reject race/expiry/capacity conflict (`409`). |
| `POST /api/support/ask` | Order Customer / Admin | Answer order questions with real tool facts and deterministic `delay_reason`. |

### Documented Design Choices (Where Brief Was Open-Ended)
- **Order create body:** `{"restaurantId":"<uuid>","items":[{"name":"Biryani","quantity":1,"unitPrice":250.00}],"deliveryLocation":{"lat":12.97,"lng":77.59}}`. Server calculates `total` from item quantities × unit prices.
- **Admin account creation:** Optional `ADMIN_EMAIL` and `ADMIN_PASSWORD` env vars seed a single `ADMIN` account on startup (skipped if already present).
- **Cancellation rules:**
  - `CUSTOMER`: only in `PLACED`.
  - `RESTAURANT`: only in `PLACED` or `ACCEPTED`.
  - `ADMIN`: before `PICKED_UP` (`PLACED`, `ACCEPTED`, `READY`).
  - `RIDER`: cannot cancel.
- **Duplicate payment webhook:** Returns `409 Conflict` with zero side effects.
- **Payment acceptance:** `PLACED -> ACCEPTED` is blocked unless `paymentStatus == PAID`.
- **ETA calculation:** Straight-line Haversine distance divided by `TRACKING_AVERAGE_SPEED_KMH` (default `25 km/h`), summing rider → restaurant → customer before pickup and rider → customer after pickup.
- **Consistent error format:** All errors return `{"timestamp","status","error","message","path","fieldErrors"?}`.

---

## Testing

Run the full unit, MockMvc, and Testcontainers integration test suite (requires Docker running for Testcontainers):
```bash
mvn -f backend/pom.xml clean test
```
Highlights:
- `OrderStateMachineTest` & `OrderServiceIdempotencyTest` — state transitions, cancellation rules, idempotent creation.
- `WebhookSignatureVerifierTest` & `PaymentWebhookServiceTest` — HMAC verification, timestamp skew, duplicate event idempotency.
- `RiderLocationServiceTest` — Redis GEO distance ordering, radius filtering, 60 s offline cutoff.
- `DispatchRaceIntegrationTest` — real Postgres + Redis concurrency tests for single-winner accept, capacity limits, and expiry re-dispatch.
- `OrderTrackingIntegrationTest` — real SSE snapshot, live updates, and `403` ownership check.
- `OrderFactsServiceTest`, `SupportServiceTest`, `SupportControllerTest` — deterministic delay classifier, Gemini/template fallback, ownership checks.
- `OpenApiDocsIntegrationTest` — verifies `/docs` and `/v3/api-docs` load without JWT and expose all required routes.

---

## Simulator & Load Test

With the backend running and `EVAL_ACTORS_ENABLED=true`:

```bash
# G2: 200 orders, 100 moving riders (burst)
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test \
  python3 simulator/simulate.py --base-url http://localhost:8080 --orders 200 --riders 100

# Evaluation load test: 300 orders, 100 moving riders over 2 minutes
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test \
  python3 simulator/simulate.py --base-url http://localhost:8080 --orders 300 --riders 100 --duration-seconds 120
```

Pass criteria printed at the end:
- `Orders not delivered: 0`
- `Double assignments: 0`
- `Server rider mismatches: 0`
- `Capacity violations: 0`
- Assignment latency percentiles (`p50`, `p95`, `max`) reported in milliseconds.

---

## Project Layout
```text
Tomato/
├── docker-compose.yml          # Local PostgreSQL 16 + Redis 7
├── .env.example                # Environment variable template
├── simulator/
│   └── simulate.py             # Stdlib-only simulator & load tester
└── backend/
    ├── pom.xml
    └── src/main/
        ├── java/com/tomato/
        │   ├── config/         # Security, OpenAPI, Redis Pub/Sub, scheduling, admin seed
        │   ├── controller/     # REST & SSE controllers
        │   ├── dto/            # Request/response records (one per file)
        │   ├── entity/         # JPA entities & enums
        │   ├── event/          # After-commit domain events
        │   ├── exception/      # ApiException & GlobalExceptionHandler
        │   ├── repository/     # Spring Data JPA repositories
        │   ├── security/       # JWT service & auth filter
        │   └── service/        # Domain, dispatch, tracking, webhook, AI support logic
        └── resources/
            ├── application.yml
            └── db/migration/   # Flyway V1__init.sql .. V5__dispatch_offers.sql
```
