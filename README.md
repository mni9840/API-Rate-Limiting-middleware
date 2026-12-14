AI PROMPT:
You're a software engineer on a growing B2B SaaS platform
help build a rate-limiting middleware layer. Build a rate-limiting middleware layer that sits between incoming requests and API handlers, enforcing configurable limits before requests reach application logic. This is a proof of concept, focus on engineering judgment and trade-offs, not production polish.

Requirements:

Per-client rate limiting: configurable per-org thresholds (e.g., 100 req/min standard, 500 premium).
Per-endpoint rate limiting: stricter limits on write endpoints (POST, PUT, DELETE) than reads (GET)
Emphasize on per tenant concurrently and use Atomic counters: ensure that concurrent requests from the same tenant are counted accurately without race conditions.
Meaningful error responses: 429 status, which limit was hit, and a Retry-After header
Configurable limits: defined in a config object or file, adjustable without code changes
Constraints
In-memory only: no Redis, no external cache, no database. Address what breaks under this constraint and what changes when infrastructure becomes available.
Must work as middleware: implement as a middleware layer or decorator/interceptor pattern, not a modification to every individual route.
Async-first communication: your README is how the team understands your work. So keep updating the README with clear explanations of your design decisions, trade-offs, and any limitations encountered during development.

Limitations:
- In-memory storage means that rate limits will reset if the application restarts, which could lead to inconsistent behavior for clients. This is a significant limitation for production use, as it can allow clients to bypass limits after a restart. In a production environment, a persistent store like Redis or a database would be necessary to maintain state across restarts and ensure consistent enforcement of rate limits.
- The current implementation does not support distributed systems. If the application is scaled across multiple instances, each instance will maintain its own in-memory counters, leading to potential inconsistencies in rate limiting across instances. A distributed cache or centralized rate limiting service would be required to handle this scenario effectively.
- The middleware does not currently support dynamic configuration changes at runtime. Any changes to the rate limit configuration would require a restart of the application to take effect. In a production environment, it would be beneficial to implement a mechanism for dynamically updating the configuration without downtime.

## Proof of concept

The application uses Java 21 and the JDK HTTP server; no framework, database, or external dependencies are required. A reusable `RateLimitMiddleware` decorates handlers, leaving application logic unchanged. It shares one `RateLimiter` across protected routes. The demo exposes `/api/orders` and `/api/invoices` on localhost.

Each request must satisfy **both** the organization-wide limit and a limit for the tenant, stable route ID, and method class. GET, HEAD, and OPTIONS are reads; all other methods, including POST, PUT, DELETE, and PATCH, are writes. A read and a write on the same route use separate endpoint counters but share the organization counter. Write thresholds must be strictly lower than read thresholds.

The algorithm uses fixed windows, starting on the first attempt for each scope and resetting lazily when the window expires. A request increments both counters only if both limits permit it; rejected requests consume neither allowance. Per-tenant synchronization makes the check, rollover, and updates to the atomic counters one operation, while different tenants can proceed independently. Fixed windows can allow bursts around window boundaries and are not a rolling-window guarantee. As with most middleware, admitted requests count even when the downstream handler subsequently fails.

The middleware accepts a tenant resolver supplied by the application. Resolve the tenant from **trusted authentication** before invoking the middleware; the demo's `X-Tenant-ID` header is only for local experimentation and must not be trusted in production. Tenant and route IDs are case-sensitive and must be 1–128 ASCII letters, digits, underscores, or hyphens. Missing or invalid tenant IDs receive HTTP 400 without consuming capacity. Register a stable route ID for each protected handler; do not use raw paths containing IDs or query parameters. The demo server uses the JDK's prefix-based context matching.

When a limit is exhausted, the middleware returns HTTP 429 with `Retry-After` in whole seconds (rounded up), a `RateLimit-Exceeded` header, and a JSON body such as:

```json
{"error":"rate limit exceeded","limits":["organization","endpoint_write"]}
```

The list identifies every exhausted scope: `organization`, `endpoint_read`, and/or `endpoint_write`. When multiple scopes are exhausted, the retry delay is the longest time until they have all reset, assuming no intervening requests consume capacity. HEAD responses have no body, so the header identifies the exhausted scope instead.

## Configuration

Edit `rate-limit.properties` and restart the server to apply changes. All values are positive integers; `window.seconds` applies to every scope. The example uses a 60-second window, 100 requests per organization by default, and 500 for `premium`:

```properties
window.seconds=60
default.org=100
default.read=60
default.write=20
tenant.premium.org=500
tenant.premium.read=300
tenant.premium.write=100
route.invoices.read=40
route.invoices.write=10
tenant.premium.route.invoices.read=200
tenant.premium.route.invoices.write=50
```

`default.org`, `default.read`, and `default.write` are required. Organization thresholds use `tenant.<id>.org` when present, otherwise `default.org`. For each endpoint threshold, precedence is `tenant.<id>.route.<route>.<read|write>`, then `route.<route>.<read|write>`, then `tenant.<id>.<read|write>`, then `default.<read|write>`. Route overrides thus take precedence over tenant-wide endpoint overrides; add a tenant-route override when needed. Startup rejects unknown keys, invalid values, and any combination whose effective write threshold is not lower than its read threshold.

## Build, test, and run

Select a Java 21 JDK. On macOS, if a different JDK is the default, run `export JAVA_HOME=$(/usr/libexec/java_home -v 21)` and `export PATH="$JAVA_HOME/bin:$PATH"` first.

```sh
mkdir -p out/main out/test
javac -d out/main src/main/java/ratelimit/*.java
javac -cp out/main -d out/test src/test/java/ratelimit/*.java
java -cp out/main:out/test ratelimit.RateLimiterTest
java -cp out/main ratelimit.DemoServer rate-limit.properties 8080
```

The config file and port are optional; they default to `rate-limit.properties` and `8080`. Try requests in another terminal:

```sh
curl -i -H 'X-Tenant-ID: standard' http://127.0.0.1:8080/api/orders
curl -i -X POST -H 'X-Tenant-ID: premium' http://127.0.0.1:8080/api/invoices
```

To see a 429 quickly, temporarily reduce the relevant limits in the properties file, restart the server, and send enough requests to exceed a threshold.

## Operational trade-offs

In-memory counters are local to the process: restarting resets them, and running multiple instances can multiply a tenant's effective allowance. State grows with the number of distinct tenants and route IDs; there is no eviction. Restrict identity and route cardinality at trusted integration boundaries. Configuration is read once at startup and updates are not applied dynamically.

With shared infrastructure, a centralized store such as Redis could hold expiring window counters across instances. A single atomic operation (for example, a Lua script) must check and update the organization and endpoint counters together, including window expiry, to preserve the all-or-nothing guarantee. Production work must also choose and document behavior when the store is unavailable, handle operational failures, and design safe configuration changes. A shared cache alone does not guarantee persistence across restarts without appropriate durability configuration.
## AWS migration path (architecture only)

Target architecture: Amazon API Gateway fronts an internal load balancer that distributes traffic across ECS tasks running this middleware. Redis holds the shared counters; DynamoDB holds tenant metadata.

```mermaid
flowchart LR
    Client([API clients]) --> APIGW[Amazon API Gateway<br/>authentication, coarse throttling]
    APIGW -->|VPC Link| ALB[Application Load Balancer<br/>internal]
    subgraph ECS[ECS service - multiple tasks]
        T1[Task: rate-limit middleware + API handlers]
        T2[Task: rate-limit middleware + API handlers]
    end
    ALB --> T1
    ALB --> T2
    T1 & T2 -->|atomic check-and-increment<br/>Lua script| Redis[(ElastiCache Redis<br/>window counters)]
    T1 & T2 -->|tenant plan, limit overrides<br/>cached in-process| DDB[(DynamoDB<br/>tenant metadata)]
```

Request flow: API Gateway authenticates the caller and passes a trusted tenant ID to the service. The middleware resolves the tenant's limits (local cache backed by DynamoDB), runs one atomic Redis operation covering the organization and endpoint counters, and either calls the handler or returns 429 with `Retry-After`.

```mermaid
flowchart LR
    P1["Phase 1 - current<br/>Single process, in-memory counters,<br/>properties file"]
    P2["Phase 2<br/>ECS behind ALB, still in-memory<br/>(per-task limits)"]
    P3["Phase 3<br/>Redis counters shared by all tasks,<br/>atomic Lua script"]
    P4["Phase 4<br/>DynamoDB tenant metadata replaces<br/>properties file, API Gateway in front"]
    P1 --> P2 --> P3 --> P4
```

| Phase | Change | Effect |
|-------|--------|--------|
| 1 | Current proof of concept | Limits are per process; restart resets counts |
| 2 | Containerize and run on ECS behind an ALB | Scales out, but each task counts separately, so a tenant's effective limit multiplies by task count |
| 3 | Replace in-memory windows with Redis | Limits become global per tenant and survive task restarts; the Redis script keeps the all-or-nothing check across both scopes |
| 4 | Move tenant plans and overrides to DynamoDB, add API Gateway | Limits change without a restart (via cache refresh); API Gateway handles authentication and coarse throttling |

Design notes:
- **Counters (Redis):** keys are tenant, scope, and window, with expiry matching the window. A shared store alone is not durable; counters lost on failover only briefly loosen limits.
- **Tenant metadata (DynamoDB):** keyed by tenant ID, read through a short-lived in-process cache so the request path rarely calls DynamoDB. Stale entries are tolerated for the cache duration.
- **Failure behavior:** if Redis is unreachable, the service must choose fail-open (availability) or fail-closed (protection), and a local in-memory fallback limiter can bound the damage. Decide and document this before launch.
- **Latency:** each request adds one Redis round trip; keep Redis in the same region and subnets as ECS.
- **Layering:** API Gateway throttling is a coarse outer guard and does not replace per-tenant, per-endpoint limits in the middleware.
