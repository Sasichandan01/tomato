# Tomato Live

Backend service for real-time food delivery order lifecycle, signed payment webhooks, Redis GEO rider tracking, race-safe asynchronous dispatch, SSE live tracking with updating ETA, grounded AI support, rate limiting, same-route batching, and surge-aware assignment.

> **Live URL:** _TBD (to be added after EC2 + Caddy HTTPS deployment)_  
> **API Docs (Swagger UI):** `/docs` (OpenAPI YAML spec at `/openapi.yaml`)

---

## Architecture

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] --> RL[Redis Token-Bucket Rate Limiter]
    RL --> API[Spring Boot API]
    P[Payment Provider] -->|HMAC Webhook| API
    API -->|Source of truth| PG[(PostgreSQL 16)]
    API -->|GEO + last_seen| RGEO[(Redis 7 GEO)]
    API -->|AFTER_COMMIT event| RSTR[(Redis Streams: dispatch:orders)]
    RSTR --> W[Dispatch Worker]
    W -->|Surge & Batching| RGEO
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
- **PostgreSQL is the source of truth:** Redis holds fast location indexes, the dispatch stream, rate-limit buckets, and pub/sub notifications. If Redis loses data, the safety-net scheduler re-queues `READY` orders that have no rider and no `PENDING` offer.
- **Zero double assignment & strict capacity:**
  - Partial unique index on `delivery_offers(order_id) WHERE status = 'PENDING'` allows at most one open offer per order.
  - Accepting an offer runs in a single database transaction with a rider row lock (`SELECT ... FOR UPDATE`), conditional update on the offer (`status = 'PENDING' AND expires_at > now()`), conditional update on the order (`status = 'READY' AND rider_id IS NULL`), and an atomic `(active orders + pending offers) <= capacity` check. Any conflict rolls back and returns `409`.
- **Idempotency everywhere it matters:**
  - Orders enforce unique `(customer_id, idempotency_key)`. Same key + same request body returns the original order (`200`); same key + different body returns `422`.
  - Payment webhook verifies HMAC-SHA256 over raw body bytes (`t=<unix>,v1=<hex>`), rejects stale timestamps (> 5 min) and amount mismatches, and inserts `event_id` with `ON CONFLICT DO NOTHING` (duplicate returns `409` with no side effects).
- **Grounded AI support:** `POST /api/support/ask` reads real facts from Postgres and Redis via tool functions. Delay reasons are computed by deterministic rules in code (`DelayReason`). If `GEMINI_API_KEY` is unset or Gemini fails/times out, a deterministic template fallback responds using the same facts.

---

## System Capabilities

### 1. Foundation & Health Checks
- Spring Boot `3.4.5` (Java 21, Maven) with `ddl-auto=validate`, `open-in-view=false`, and Flyway migrations starting at `V1__init.sql`.
- Local infrastructure via `docker-compose.yml` running `postgres:16-alpine` and `redis:7-alpine`.
- `GET /health` verifies PostgreSQL (`SELECT 1`) and Redis (`PING`), returning `200` when healthy and `503` if either dependency is down.

### 2. Error Format, Authentication & Actor Seeding
- **Consistent errors:** `GlobalExceptionHandler` returns a uniform `ErrorResponse` JSON (`timestamp`, `status`, `error`, `message`, `path`, optional `fieldErrors`) for validation, malformed JSON, auth/access, constraint violations, and unexpected errors without leaking stack traces.
- **Database (`V2__actors_and_users.sql`):** `users`, `restaurants`, and `riders` tables (`restaurants.id` and `riders.id` reuse `users.id`) with roles `CUSTOMER`, `RESTAURANT`, `RIDER`, and `ADMIN`.
- **JWT security:** Stateless Spring Security with HS256 JWT (`jjwt` `0.12.6`), BCrypt password hashes, `JwtAuthenticationFilter`, `/auth/register`, `/auth/login`, and `/auth/me`. Optional `ADMIN_EMAIL` / `ADMIN_PASSWORD` seeds one `ADMIN` account on startup.
- **Eval actor hook:** `POST /api/eval/actors` (gated by `EVAL_ACTORS_ENABLED=true`) seeds riders, restaurants, and customers near `(lat, lng)` and returns freshly signed JWTs.

### 3. Orders, Idempotency & State Machine
- **Database (`V3__orders.sql`):** `orders` and `order_items` tables with a unique constraint on `(customer_id, idempotency_key)` and `request_hash` for payload verification.
- **Order lifecycle (`OrderStateMachine`):**
  - Happy path: `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`.
  - `PLACED -> ACCEPTED` is allowed **only when `paymentStatus == PAID`**.
  - Cancellation rules: `CUSTOMER` in `PLACED`; `RESTAURANT` in `PLACED` or `ACCEPTED`; `ADMIN` before `PICKED_UP`; `RIDER` cannot cancel.
- **Idempotent creation:** `POST /api/orders` requires `Idempotency-Key`. Same key + same body returns the original order (`200`); same key + different body returns `422`. Concurrent duplicate inserts catch the unique violation and return the persisted order.
- **After-commit dispatch trigger:** Transitioning to `READY` publishes a Spring application event so dispatch is queued only after the database transaction commits.

### 4. Signed Payment Webhook
- **Database (`V4__payment_events.sql`):** `payment_events` table keyed by unique `event_id` for replay protection.
- **Signature verification (`WebhookSignatureVerifier`):** Validates `X-Signature: t=<unix>,v1=<hex>` against the **raw request body bytes** using HMAC-SHA256 (`PAYMENT_WEBHOOK_SECRET`), constant-time comparison (`MessageDigest.isEqual`), and a ±300 s timestamp tolerance window.
- **Atomic idempotent processing:** Verifies `type == "payment.succeeded"`, order existence, and `amount == order.total`. Inserts `event_id` atomically (`INSERT ... ON CONFLICT DO NOTHING`); duplicates return `409` with zero side effects. Valid events mark `paymentStatus = PAID` and transition `PLACED -> ACCEPTED` in one transaction.

### 5. Rider Locations & Online Presence
- **Redis GEO storage (`RiderLocationService`):** `POST /api/riders/{id}/location` (rider self or admin; validated `lat` in `-90..90` and `lng` in `-180..180`) writes `GEOADD riders:geo <lng> <lat> <riderId>` and `HSET riders:last_seen <riderId> <epochMillis>` with zero Postgres writes on the hot 5 s ping path (for self-pings).
- **Online filtering:** `GEOSEARCH` fetches candidates sorted by ascending distance without an early Redis `.limit(...)`, so offline riders near the center never hide online riders farther inside the radius. Any rider silent longer than `60 s` (`RIDER_OFFLINE_THRESHOLD_SECONDS`) is treated as offline and excluded.

### 6. Asynchronous Dispatch, Offers & Race-Safe Acceptance
- **Database (`V5__dispatch_offers.sql`):** `delivery_offers` table with a **partial unique index** on `(order_id) WHERE status = 'PENDING'` (at most one active offer per order) plus indexes on `(status, expires_at)` and `(rider_id, status)`.
- **Redis Streams queue:** An `@TransactionalEventListener(phase = AFTER_COMMIT)` listener pushes ready order IDs onto Redis Stream `dispatch:orders`. A consumer-group worker reads events outside HTTP requests, skips riders whose earlier offer expired or was rejected, and creates a `PENDING` offer with a 30 s TTL.
- **Offer endpoints:**
  - `GET /api/riders/{id}/offers` returns active non-expired offers (`{"offers":[{"offer_id","order_id"}]}`).
  - `POST /api/riders/{id}/offers/{offerId}/accept` runs in **one transaction** using a strict lock order (`rider -> delivery_offers -> orders`): row-locks the rider, conditionally marks the offer `ACCEPTED` (`PENDING` and unexpired), conditionally assigns the order (`READY` and `rider_id IS NULL`), and verifies `(active orders + pending offers) <= capacity`. Any failure rolls back and returns `409`.
- **Expiry & safety-net scheduler (`OfferExpiryScheduler`):** Expires stale `PENDING` offers so the next nearest rider is tried, and re-queues unassigned `READY` orders that have no `PENDING` offer (protecting against Redis restarts or lost messages).

### 7. Realtime SSE Tracking & Updating ETA
- **Redis Pub/Sub fan-out:** Status changes (published after commit) and rider location pings propagate over Redis Pub/Sub to active SSE subscribers tracked per order in `OrderTrackingService`.
- **SSE endpoint (`GET /api/orders/{id}/track`):** Enforces ownership (customer, assigned rider, restaurant, or admin), sends an immediate snapshot event on connect, streams live status/location/ETA updates, handles `DispatcherType.ASYNC` cleanly on completion, and emits periodic heartbeats so reverse proxies do not buffer or drop idle connections.
- **ETA calculation (`EtaCalculator`):** Straight-line Haversine distance divided by `TRACKING_AVERAGE_SPEED_KMH` (default `25 km/h`), summing rider → restaurant → customer before pickup and rider → customer after pickup.

### 8. Grounded AI Support & Delay Classification
- **Tool-backed facts (`OrderFactsService`):** Enforces customer/admin ownership and exposes real Postgres/Redis state: order status, timestamps, payment status, rider location/last-seen, and live ETA.
- **Deterministic delay rules (`DelayReason`):** Classified purely in code (`ON_TIME`, `PAYMENT_PENDING`, `WAITING_FOR_RESTAURANT`, `NO_RIDER_AVAILABLE`, `OFFER_TIMED_OUT`, `RIDER_ASSIGNED_DELAY`, `RIDER_SILENT`, `DELIVERED`, `CANCELLED`).
- **Gemini + fallback (`SupportAssistant`):** `POST /api/support/ask` uses Spring `RestClient` (8 s timeout) for Gemini function calling when `GEMINI_API_KEY` is configured, and falls back seamlessly to `TemplateSupportAssistant` if the key is unset or Gemini fails/rate-limits. Facts are never fabricated.

### 9. OpenAPI Documentation & Load Simulator
- **Interactive docs:** `springdoc-openapi-starter-webmvc-ui` exposes Swagger UI at `/docs` backed by the hand-authored OpenAPI 3.0.3 spec at `/openapi.yaml` (Bearer JWT security scheme, all routes, headers, schemas, and error status codes).
- **Simulator (`simulator/simulate.py`):** Standard-library Python script that seeds actors via `POST /api/eval/actors`, sends moving rider GPS pings every 5 s, drives orders through payment → ready → accept → pickup → deliver, and reports double assignments, capacity violations, and assignment latency percentiles (`p50`, `p95`, `max`).

### 10. Token-Bucket Rate Limiting
- **Redis Lua token bucket (`RateLimitService`):** Atomic Bucket4j-style token bucket executed via Lua (`HSET` + `PEXPIRE`) for smooth continuous refill with no fixed-window cliff and zero extra dependencies. Fails open if Redis is temporarily unavailable.
- **Per-endpoint buckets (`RateLimitFilter`):** Sized for ~50,000 orders/day (~35/min avg, ~350/min at 10× peak hour), keyed by authenticated `userId` (falling back to `X-Forwarded-For` / client IP):
  - `auth` (`/auth/**`, per IP): burst `40`, refill `20` / `60s`
  - `orders` (`POST /api/orders`, per customer): burst `30`, refill `15` / `60s`
  - `location` (`POST /api/riders/{id}/location`, per rider): burst `60`, refill `30` / `60s`
  - `api` (all other endpoints, per user/IP): burst `240`, refill `480` / `60s`
- **Headers & exemptions:** Adds `X-RateLimit-Bucket`, `X-RateLimit-Limit`, `X-RateLimit-Remaining`, and `Retry-After` on `429 Too Many Requests` with standard `ErrorResponse` JSON. Exempts `/health`, `/docs/**`, `/swagger-ui/**`, `/v3/api-docs/**`, `/openapi.yaml`, `/api/payments/webhook`, and `/api/eval/actors`.

### 11. Same-Route Order Batching
- **Database (`V6__order_batching.sql`):** Adds nullable, indexed `batch_id UUID` on `orders`.
- **Compatibility rules (`RouteBatchingService`):** Reuses `EtaCalculator` Haversine distance to pair a `READY` order with a rider's single unbatched active order (`READY` or `PICKED_UP`, when `capacity >= 2`) if pickup distance ≤ `0.5 km` (`DISPATCH_BATCH_PICKUP_RADIUS_KM`) and drop-off distance ≤ `1.5 km` (`DISPATCH_BATCH_DROPOFF_RADIUS_KM`).
- **Dispatch & accept integration:** Dispatch runs a two-pass loop — preferring an eligible rider with a compatible active order first, then falling back to the next eligible rider. On offer acceptance, `OfferService` assigns a shared `batch_id` to both orders inside the same transaction while enforcing strict rider capacity.

### 12. Surge-Aware Dispatch & Load Balancing
- **Demand/supply evaluation (`SurgeEvaluator`):** Compares citywide unassigned `READY` orders (`OrderRepository.countUnassignedReadyOrders()`) against online nearby riders within `RIDER_DEFAULT_SEARCH_RADIUS_KM`. If `onlineNearbyRiders == 0`, it surges whenever `unassignedReadyOrders > 0`.
- **Dynamic radius & ranking:** When `demandSupplyRatio >= 1.5` (`DISPATCH_SURGE_THRESHOLD`):
  - Search radius expands from `5 km` to `8 km` (`DISPATCH_SURGE_SEARCH_RADIUS_KM`).
  - Candidates are ranked by `distanceKm + (activeOrders + pendingOffers) * 1.0 km` (`DISPATCH_SURGE_LOAD_PENALTY_KM`, tiebreak on distance) so load spreads evenly instead of overloading the closest rider.
  - Under normal demand, standard nearest-rider distance ordering is preserved unchanged.
- **Admin observability endpoint:** `GET /api/dispatch/surge?lat=&lng=` (`ADMIN` only, validated coordinates) returns real-time surge status, counts, ratio, active search radius, threshold, and load penalty.

---

## Tech Stack
- **Runtime:** Java 21, Spring Boot `3.4.5`, Maven
- **Security:** Spring Security (stateless), HS256 JWT (`jjwt` `0.12.6`), BCrypt, Bean Validation
- **Data:** PostgreSQL 16 (Spring Data JPA `ddl-auto=validate`, `open-in-view=false`, Flyway migrations `V1`–`V6`)
- **Realtime, Queue & Rate Limiting:** Redis 7 (GEO, Streams consumer group, Pub/Sub, Lua token bucket), Spring `SseEmitter`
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
| `RIDER_DEFAULT_SEARCH_RADIUS_KM` | `5` | Default geo search radius for nearest riders |
| `DISPATCH_WORKER_ENABLED` | `true` | Enable/disable Redis Streams consumer |
| `DISPATCH_OFFER_TTL_SECONDS` | `30` | Offer acceptance timeout before re-dispatch |
| `DISPATCH_BATCH_PICKUP_RADIUS_KM` | `0.5` | Max distance between restaurant pickups for batching |
| `DISPATCH_BATCH_DROPOFF_RADIUS_KM` | `1.5` | Max distance between drop-offs for batching |
| `DISPATCH_SURGE_THRESHOLD` | `1.5` | Demand/supply ratio that activates surge mode |
| `DISPATCH_SURGE_SEARCH_RADIUS_KM` | `8` | Expanded search radius during surge |
| `DISPATCH_SURGE_LOAD_PENALTY_KM` | `1.0` | Distance penalty per active/pending order during surge |
| `TRACKING_AVERAGE_SPEED_KMH` | `25` | Assumed city speed for Haversine ETA |
| `RATE_LIMIT_ENABLED` | `true` | Enable/disable Redis token-bucket rate limiter |
| `RATE_LIMIT_AUTH_CAPACITY` / `REFILL_TOKENS` / `REFILL_PERIOD_SECONDS` | `40` / `20` / `60` | Auth bucket limits (per IP) |
| `RATE_LIMIT_ORDERS_CAPACITY` / `REFILL_TOKENS` / `REFILL_PERIOD_SECONDS` | `30` / `15` / `60` | Order creation bucket limits (per customer) |
| `RATE_LIMIT_LOCATION_CAPACITY` / `REFILL_TOKENS` / `REFILL_PERIOD_SECONDS` | `60` / `30` / `60` | Rider ping bucket limits (per rider) |
| `RATE_LIMIT_API_CAPACITY` / `REFILL_TOKENS` / `REFILL_PERIOD_SECONDS` | `240` / `480` / `60` | General API bucket limits (per user/IP) |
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
- OpenAPI YAML: [http://localhost:8080/openapi.yaml](http://localhost:8080/openapi.yaml)

---

## API Overview

| Method & Path | Auth | Description |
|---|---|---|
| `GET /health` | Public | Checks PostgreSQL (`SELECT 1`) and Redis (`PING`); returns `200` or `503`. |
| `GET /docs` | Public | Interactive Swagger UI backed by `/openapi.yaml`. |
| `POST /auth/register` | Public | Register a `CUSTOMER`, `RESTAURANT`, or `RIDER` and return a JWT. |
| `POST /auth/login` | Public | Authenticate with email/password and return a JWT. |
| `GET /auth/me` | JWT | Current authenticated user profile. |
| `POST /api/eval/actors` | Public (if `EVAL_ACTORS_ENABLED=true`) | Seed riders, restaurants, and customers near `(lat, lng)` with JWTs. |
| `POST /api/orders` | `CUSTOMER` | Create order (requires `Idempotency-Key` header). `201` created, `200` replay, `422` key mismatch. |
| `GET /api/orders/{id}` | Owner / Assigned Rider / Admin | Get order details (`id`, `status`, `paymentStatus`, `total`, `batchId`, timestamps, `riderId`). |
| `POST /api/orders/{id}/status` | Role-checked | Advance order state machine or cancel according to role rules. |
| `GET /api/orders/{id}/track` | Owner / Assigned Rider / Admin | SSE stream emitting initial snapshot, live status updates, rider location, and ETA. |
| `POST /api/payments/webhook` | HMAC `X-Signature` | Process signed `payment.succeeded` webhook idempotently and move `PLACED -> ACCEPTED`. |
| `POST /api/riders/{id}/location` | Rider (self) / Admin | Store rider location in Redis GEO and refresh `last_seen` timestamp. |
| `GET /api/riders/{id}/offers` | Rider (self) / Admin | List active non-expired `PENDING` offers (`{"offers":[{"offer_id","order_id"}]}`). |
| `POST /api/riders/{id}/offers/{offerId}/accept` | Rider (self) / Admin | Atomically accept offer (`200`), assigning shared `batchId` if batched, or reject conflict (`409`). |
| `GET /api/dispatch/surge?lat=&lng=` | `ADMIN` | Inspect real-time demand/supply ratio, surge flag, active radius, and load penalty. |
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

Run the full unit, MockMvc, and Testcontainers integration test suite (**160 tests**, requires Docker running for Testcontainers):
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
- `OpenApiDocsIntegrationTest` — verifies `/docs` points to `/openapi.yaml`, and `/openapi.yaml` loads without JWT or rate limits, parses cleanly, contains all API routes and status codes, and resolves every `$ref`.
- `RateLimitServiceTest`, `RateLimitFilterTest`, `RateLimitRedisIntegrationTest` — token-bucket bursts, `429` + `Retry-After`, smooth refill, exempt paths, fail-open behavior.
- `RouteBatchingServiceTest` & `OfferServiceTest` — compatible pickup/drop-off pairing, radius rejections, shared `batch_id` assignment on accept.
- `SurgeEvaluatorTest`, `DispatchServiceTest`, `DispatchControllerTest` — surge threshold, zero-rider edge case, expanded radius, load-balanced ranking, admin-only endpoint guards.

---

## Simulator & Load Test

With the backend running and `EVAL_ACTORS_ENABLED=true`:

```bash
# 200 orders, 100 moving riders (burst)
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test \
  python3 simulator/simulate.py --base-url http://localhost:8080 --orders 200 --riders 100

# 300 orders, 100 moving riders over 2 minutes
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test \
  python3 simulator/simulate.py --base-url http://localhost:8080 --orders 300 --riders 100 --duration-seconds 120
```

Pass criteria printed at the end:
- `Orders not delivered: 0`
- `Double assignments: 0`
- `Server rider mismatches: 0`
- `Capacity violations: 0`
- Assignment latency percentiles (`p50`, `p95`, `max`) reported in milliseconds.

Recorded local baseline results (prior to adding rate limiting, batching, and surge):
- **200 orders / 100 riders (burst):** passed in `10.97 s` — `0` double assignments, `0` capacity violations (`p50=4338 ms`, `p95=7288 ms`).
- **300 orders / 100 riders (2 min):** passed in `123.25 s` — `0` double assignments, `0` capacity violations, `2500/0` pings (`p50=603 ms`, `p95=950 ms`).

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
        │   ├── security/       # JWT service, auth filter, rate-limit filter
        │   └── service/        # Domain, dispatch, batching, surge, tracking, webhook, AI support, rate limiting
        └── resources/
            ├── application.yml
            └── db/migration/   # Flyway V1__init.sql .. V6__order_batching.sql
```
