package ratelimit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

public final class RateLimiter {
    public record Decision(List<String> exhaustedLimits, long retryAfterSeconds) {
        public Decision {
            exhaustedLimits = List.copyOf(exhaustedLimits);
        }

        public boolean allowed() {
            return exhaustedLimits.isEmpty();
        }
    }

    private record Endpoint(String route, boolean read) {}

    private static final class Window {
        private final AtomicInteger count = new AtomicInteger();
        private long startedAt;
        private boolean started;

        void advance(long now, long duration) {
            if (!started || now - startedAt >= duration) {
                count.set(0);
                startedAt = now;
                started = true;
            }
        }

        long remaining(long now, long duration) {
            return duration - (now - startedAt);
        }
    }

    private static final class TenantState {
        private final Window organization = new Window();
        private final Map<Endpoint, Window> endpoints = new HashMap<>();
    }

    private final ratelimit.RateLimitConfig config;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, TenantState> tenants = new ConcurrentHashMap<>();

    public RateLimiter(ratelimit.RateLimitConfig config) {
        this(config, System::nanoTime);
    }

    public RateLimiter(ratelimit.RateLimitConfig config, LongSupplier clock) {
        this.config = Objects.requireNonNull(config);
        this.clock = Objects.requireNonNull(clock);
    }

    public Decision check(String tenant, String route, boolean read) {
        if (!RateLimitConfig.validId(tenant) || !RateLimitConfig.validId(route)) {
            throw new IllegalArgumentException("Tenant and route IDs must contain only letters, digits, _ or -");
        }
        TenantState state = tenants.computeIfAbsent(tenant, ignored -> new TenantState());
        synchronized (state) {
            long now = clock.getAsLong();
            long duration = config.windowNanos();
            Window organization = state.organization;
            Window endpoint = state.endpoints.computeIfAbsent(new Endpoint(route, read), ignored -> new Window());
            organization.advance(now, duration);
            endpoint.advance(now, duration);
            List<String> exhausted = new ArrayList<>(2);
            long waitNanos = 0;
            if (organization.count.get() >= config.organizationLimit(tenant)) {
                exhausted.add("organization");
                waitNanos = organization.remaining(now, duration);
            }
            if (endpoint.count.get() >= config.endpointLimit(tenant, route, read)) {
                exhausted.add(read ? "endpoint_read" : "endpoint_write");
                waitNanos = Math.max(waitNanos, endpoint.remaining(now, duration));
            }
            if (!exhausted.isEmpty()) {
                long seconds = waitNanos / 1_000_000_000L;
                if (waitNanos % 1_000_000_000L != 0) {
                    seconds++;
                }
                return new Decision(exhausted, Math.max(1, seconds));
            }
            organization.count.incrementAndGet();
            endpoint.count.incrementAndGet();
            return new Decision(List.of(), 0);
        }
    }
}
