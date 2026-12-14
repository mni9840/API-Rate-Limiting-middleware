# Rate-limiting middleware proof of concept

## Problem and approach

Build a Java 21 middleware layer using the JDK HTTP server. Enforce both an organization-wide limit and an endpoint-specific limit before application handlers execute. Use per-tenant, in-memory fixed-window atomic counters; each endpoint has separate read and write counters, with writes configured more strictly than reads. A request is admitted only if both limits permit it, and an endpoint rejection must not consume the organization allowance.

## Requirement validation

- **Per-client thresholds:** a default organization limit and tenant-specific overrides support examples such as 100 requests/minute for a standard organization and 500 for a premium organization.
- **Per-endpoint thresholds:** use a stable application-provided route identifier, not the raw URL, so dynamic paths do not create accidental separate limits. Track endpoint read and write allowances separately per tenant and route. GET, HEAD, and OPTIONS count as reads; all other methods count as writes. Validate that the write threshold is strictly lower than the read threshold for each effective policy.
- **Concurrency and atomic counters:** use atomic counters for window counts and coordinate each tenant's complete check-and-consume operation, including lazy window rollover, so concurrent requests cannot exceed either threshold or partially consume a limit. Different tenants can proceed independently.
- **Meaningful responses:** reject with HTTP 429, identify every exhausted limit in a structured response, and include a whole-second `Retry-After`, rounded up to at least one second. If both limits are exhausted, use the longest wait needed before the request can satisfy both. Reject missing or invalid demo identity before touching counters.
- **Configuration without code changes:** load a validated external properties file at startup. Configure a shared window duration, default organization/read/write thresholds, and per-tenant and per-route overrides; document precedence and complete examples. Changes require restart. Invalid or inconsistent settings fail startup with a clear error.
- **In-memory and middleware constraints:** wrap route handlers using a reusable HTTP adapter with an application-supplied tenant resolver; do not embed rate-limiting logic in handlers. Use only in-process state, with no external service.
- **Async-first documentation:** update the README throughout implementation with design, configuration, commands, behavior, trade-offs, limitations, and the path to distributed operation.

## Implementation todos

1. Define and load immutable, validated configuration from a properties file, including shared window duration and default plus tenant/route-specific overrides. Resolve effective endpoint policies consistently, validate strict write/read ordering, and document precedence and the example values.
2. Implement a framework-independent fixed-window limiter with an injectable monotonic clock. Maintain atomic counts and window start times for each tenant's organization and route/method-class scopes. Protect the check, rollover, and commit of both scopes with one per-tenant critical section; only increment both after both checks pass. Windows start on the first attempt for each scope and reset lazily. Return exhausted scopes and remaining window durations.
3. Implement a reusable HTTP handler decorator receiving a stable route identifier and tenant resolver. Reject invalid identity without counting, classify methods, invoke the limiter, return an informative 429 and correct `Retry-After`, or call the original handler on success.
4. Add a runnable JDK HTTP server demonstrating two protected routes, common read/write methods, default and premium tenant policies, and a demo-only tenant-header resolver. Share one limiter across all protected routes.
5. Add dependency-free automated tests for configuration loading and precedence, invalid configuration, default and tenant overrides, both limit types and their interaction, read/write classification, route and tenant isolation, exact window boundaries and retry rounding, no partial consumption on rejection, and concurrent requests for one and multiple tenants. Test HTTP status, response details, headers, and downstream-handler non-invocation using a real local HTTP server.
6. Document Java 21 setup, compilation, tests, configuration and restart behavior, sample requests, algorithm and method semantics, identity trust boundary, and limitations; run the focused tests and HTTP smoke check.

## Considerations and trade-offs

- Fixed windows are simple and atomic but allow bursts across window boundaries; state exactly when windows start and reset. No guarantee of smoothly distributed traffic is implied.
- The application must resolve tenant identity from trusted authentication. The demo header is not authentication; do not trust it in a real deployment.
- Limits are per process, so multiple instances multiply effective limits; restarts reset counts, and unbounded tenant/route cardinality can grow memory. Describe these explicitly and avoid claiming distributed enforcement.
- With infrastructure available, move counters and window expiry to a shared store and perform the combined check-and-increment atomically, for example in a Redis Lua script; address key expiry, operational failures and the chosen fail-open/fail-closed behavior before deploying. This remains future work.
- Java 21 is installed, but the default shell currently selects Java 17. Document explicit Java 21 selection. Avoid external dependencies and preserve existing worktree contents.
