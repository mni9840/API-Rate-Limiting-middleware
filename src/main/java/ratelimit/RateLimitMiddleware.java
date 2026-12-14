package ratelimit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class RateLimitMiddleware {
    private final RateLimiter limiter;
    private final Function<HttpExchange, String> tenantResolver;

    public RateLimitMiddleware(RateLimiter limiter, Function<HttpExchange, String> tenantResolver) {
        this.limiter = Objects.requireNonNull(limiter);
        this.tenantResolver = Objects.requireNonNull(tenantResolver);
    }

    public HttpHandler wrap(String route, HttpHandler handler) {
        if (!RateLimitConfig.validId(route)) {
            throw new IllegalArgumentException("Invalid route ID: " + route);
        }
        Objects.requireNonNull(handler);
        return exchange -> {
            String tenant = tenantResolver.apply(exchange);
            if (!RateLimitConfig.validId(tenant)) {
                respond(exchange, 400, "{\"error\":\"missing or invalid tenant identity\"}");
                return;
            }
            RateLimiter.Decision decision = limiter.check(tenant, route, isRead(exchange.getRequestMethod()));
            if (!decision.allowed()) {
                exchange.getResponseHeaders().set("Retry-After", Long.toString(decision.retryAfterSeconds()));
                exchange.getResponseHeaders().set("RateLimit-Exceeded",
                        String.join(", ", decision.exhaustedLimits()));
                String limits = decision.exhaustedLimits().stream()
                        .map(limit -> "\"" + limit + "\"")
                        .collect(Collectors.joining(","));
                respond(exchange, 429, "{\"error\":\"rate limit exceeded\",\"limits\":[" + limits + "]}");
                return;
            }
            handler.handle(exchange);
        };
    }

    public static boolean isRead(String method) {
        return "GET".equals(method) || "HEAD".equals(method) || "OPTIONS".equals(method);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
