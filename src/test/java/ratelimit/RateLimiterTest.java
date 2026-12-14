package ratelimit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class RateLimiterTest {
    private static final long SECOND = 1_000_000_000L;

    public static void main(String[] args) throws Exception {
        configuration();
        boundariesAndIsolation();
        combinedLimits();
        concurrency();
        httpMiddleware();
        http429Response();
        System.out.println("All rate limiter tests passed.");
    }

    private static RateLimitConfig config(String properties) throws IOException {
        Properties parsed = new Properties();
        parsed.load(new StringReader(properties));
        return RateLimitConfig.fromProperties(parsed);
    }

    private static void configuration() throws Exception {
        RateLimitConfig config = config("""
                window.seconds=60
                default.org=100
                default.read=60
                default.write=20
                tenant.premium.org=500
                tenant.premium.read=300
                tenant.premium.write=100
                route.orders.read=40
                route.orders.write=10
                tenant.premium.route.orders.read=200
                tenant.premium.route.orders.write=50
                """);
        equal(100, config.organizationLimit("standard"));
        equal(500, config.organizationLimit("premium"));
        equal(60, config.endpointLimit("standard", "other", true));
        equal(300, config.endpointLimit("premium", "other", true));
        equal(40, config.endpointLimit("standard", "orders", true));
        equal(200, config.endpointLimit("premium", "orders", true));
        equal(50, config.endpointLimit("premium", "orders", false));
        equal(60L * SECOND, config.windowNanos());
        equal(500, RateLimitConfig.load(Path.of("rate-limit.properties")).organizationLimit("premium"));
        invalid("window.seconds=60\ndefault.org=1\ndefault.read=2\n");
        invalid("window.seconds=0\ndefault.org=1\ndefault.read=2\ndefault.write=1\n");
        invalid("window.seconds=9223372037\ndefault.org=1\ndefault.read=2\ndefault.write=1\n");
        invalid("window.seconds=1\ndefault.org=0\ndefault.read=2\ndefault.write=1\n");
        invalid("window.seconds=1\ndefault.org=1\ndefault.read=2\ndefault.write=1\nbad.key=1\n");
        invalid("window.seconds=1\ndefault.org=1\ndefault.read=2\ndefault.write=2\n");
        invalid("window.seconds=1\ndefault.org=5\ndefault.read=10\ndefault.write=2\n"
                + "tenant.acme.write=8\nroute.orders.read=5\n");
    }

    private static void invalid(String properties) throws Exception {
        try {
            config(properties);
            throw new AssertionError("Expected invalid configuration: " + properties);
        } catch (IllegalArgumentException expected) {
            check(!expected.getMessage().isBlank(), "configuration error should be meaningful");
        }
    }

    private static void boundariesAndIsolation() throws Exception {
        AtomicLong clock = new AtomicLong();
        RateLimiter limiter = new RateLimiter(config("""
                window.seconds=10
                default.org=20
                default.read=3
                default.write=1
                tenant.premium.org=40
                tenant.premium.read=5
                tenant.premium.write=2
                """), clock::get);
        check(limiter.check("a", "orders", true).allowed(), "first read");
        check(limiter.check("a", "orders", true).allowed(), "second read");
        check(limiter.check("a", "orders", true).allowed(), "third read");
        RateLimiter.Decision denied = limiter.check("a", "orders", true);
        equal(List.of("endpoint_read"), denied.exhaustedLimits());
        equal(10L, denied.retryAfterSeconds());
        check(limiter.check("a", "orders", false).allowed(), "write has separate counter");
        check(limiter.check("a", "invoices", true).allowed(), "route has separate counter");
        check(limiter.check("b", "orders", true).allowed(), "tenant has separate counter");
        for (int i = 0; i < 5; i++) {
            check(limiter.check("premium", "orders", true).allowed(), "premium override");
        }
        check(!limiter.check("premium", "orders", true).allowed(), "premium limit");
        clock.set(9 * SECOND + 1);
        equal(1L, limiter.check("a", "orders", true).retryAfterSeconds());
        clock.set(10 * SECOND - 1);
        check(!limiter.check("a", "orders", true).allowed(), "not yet at boundary");
        clock.set(10 * SECOND);
        check(limiter.check("a", "orders", true).allowed(), "exact boundary resets");
        check(RateLimitMiddleware.isRead("GET"), "GET is read");
        check(RateLimitMiddleware.isRead("HEAD"), "HEAD is read");
        check(RateLimitMiddleware.isRead("OPTIONS"), "OPTIONS is read");
        for (String method : List.of("POST", "PUT", "DELETE", "PATCH", "CUSTOM")) {
            check(!RateLimitMiddleware.isRead(method), method + " is write");
        }
    }

    private static void combinedLimits() throws Exception {
        AtomicLong clock = new AtomicLong();
        RateLimiter limiter = new RateLimiter(config("""
                window.seconds=10
                default.org=3
                default.read=2
                default.write=1
                """), clock::get);
        check(limiter.check("a", "one", true).allowed(), "first allowed");
        check(limiter.check("a", "one", true).allowed(), "second allowed");
        equal(List.of("endpoint_read"), limiter.check("a", "one", true).exhaustedLimits());
        check(limiter.check("a", "two", true).allowed(), "endpoint rejection did not consume org quota");
        equal(List.of("organization", "endpoint_read"), limiter.check("a", "one", true).exhaustedLimits());
        equal(List.of("organization"), limiter.check("a", "three", true).exhaustedLimits());

        AtomicLong staggeredClock = new AtomicLong();
        RateLimiter staggered = new RateLimiter(config("""
                window.seconds=10
                default.org=2
                default.read=2
                default.write=1
                """), staggeredClock::get);
        check(staggered.check("a", "one", true).allowed(), "start org window");
        staggeredClock.set(5 * SECOND);
        check(staggered.check("a", "two", false).allowed(), "start later endpoint window");
        staggeredClock.set(10 * SECOND);
        check(staggered.check("a", "one", true).allowed(), "new org window");
        check(staggered.check("a", "one", true).allowed(), "fill new org window");
        RateLimiter.Decision both = staggered.check("a", "two", false);
        equal(List.of("organization", "endpoint_write"), both.exhaustedLimits());
        equal(10L, both.retryAfterSeconds());
        staggeredClock.set(11 * SECOND + 1);
        equal(9L, staggered.check("a", "two", false).retryAfterSeconds());

        AtomicLong laterEndpointClock = new AtomicLong();
        RateLimiter laterEndpoint = new RateLimiter(config("""
                window.seconds=10
                default.org=2
                default.read=2
                default.write=1
                """), laterEndpointClock::get);
        check(laterEndpoint.check("a", "one", true).allowed(), "start earlier org window");
        laterEndpointClock.set(5 * SECOND);
        check(laterEndpoint.check("a", "two", false).allowed(), "fill later endpoint window");
        RateLimiter.Decision later = laterEndpoint.check("a", "two", false);
        equal(List.of("organization", "endpoint_write"), later.exhaustedLimits());
        equal(10L, later.retryAfterSeconds());
    }

    private static void concurrency() throws Exception {
        RateLimiter limiter = new RateLimiter(config("""
                window.seconds=60
                default.org=40
                default.read=30
                default.write=10
                """), () -> 0L);
        try (var executor = Executors.newFixedThreadPool(32)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<RateLimiter.Decision>> futures = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                final String tenant = i % 2 == 0 ? "a" : "b";
                futures.add(executor.submit(() -> {
                    start.await();
                    return limiter.check(tenant, "orders", true);
                }));
            }
            start.countDown();
            int allowedA = 0;
            int allowedB = 0;
            for (int i = 0; i < futures.size(); i++) {
                if (futures.get(i).get().allowed()) {
                    if (i % 2 == 0) allowedA++;
                    else allowedB++;
                }
            }
            equal(30, allowedA);
            equal(30, allowedB);
            for (int i = 0; i < 10; i++) {
                check(limiter.check("a", "invoices", true).allowed(), "rejections did not consume org quota");
            }
            equal(List.of("organization"), limiter.check("a", "invoices", true).exhaustedLimits());
        }
        RateLimiter orgLimiter = new RateLimiter(config("""
                window.seconds=60
                default.org=25
                default.read=100
                default.write=50
                """), () -> 0L);
        try (var executor = Executors.newFixedThreadPool(32)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<RateLimiter.Decision>> futures = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                final String route = "route" + i % 4;
                futures.add(executor.submit(() -> {
                    start.await();
                    return orgLimiter.check("a", route, false);
                }));
            }
            start.countDown();
            int allowed = 0;
            for (Future<RateLimiter.Decision> future : futures) {
                if (future.get().allowed()) allowed++;
            }
            equal(25, allowed);
        }
    }

    private static void httpMiddleware() throws Exception {
        RateLimiter limiter = new RateLimiter(config("""
                window.seconds=60
                default.org=3
                default.read=2
                default.write=1
                """), () -> 0L);
        RateLimitMiddleware middleware = new RateLimitMiddleware(limiter,
                exchange -> exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
        AtomicInteger handled = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/one", middleware.wrap("one", exchange -> handled(exchange, handled)));
        server.createContext("/two", middleware.wrap("two", exchange -> handled(exchange, handled)));
        try (var executor = Executors.newFixedThreadPool(4)) {
            server.setExecutor(executor);
            server.start();
            try {
                HttpClient client = HttpClient.newHttpClient();
                String base = "http://127.0.0.1:" + server.getAddress().getPort();
                equal(400, request(client, base + "/one", "GET", null).statusCode());
                equal(400, request(client, base + "/one", "GET", "bad.id").statusCode());
                equal(0, handled.get());
                equal(200, request(client, base + "/one", "GET", "a").statusCode());
                equal(200, request(client, base + "/one", "GET", "a").statusCode());
                HttpResponse<String> endpoint = request(client, base + "/one", "GET", "a");
                equal(429, endpoint.statusCode());
                check(endpoint.body().contains("\"endpoint_read\""), "read limit in body");
                equal("60", endpoint.headers().firstValue("Retry-After").orElseThrow());
                equal("endpoint_read", endpoint.headers().firstValue("RateLimit-Exceeded").orElseThrow());
                HttpResponse<String> head = request(client, base + "/one", "HEAD", "a");
                equal(429, head.statusCode());
                equal("", head.body());
                equal("endpoint_read", head.headers().firstValue("RateLimit-Exceeded").orElseThrow());
                equal(200, request(client, base + "/two", "GET", "a").statusCode());
                HttpResponse<String> org = request(client, base + "/two", "GET", "a");
                equal(429, org.statusCode());
                check(org.body().contains("\"organization\""), "org limit in body");
                equal(200, request(client, base + "/one", "POST", "b").statusCode());
                HttpResponse<String> write = request(client, base + "/one", "POST", "b");
                equal(429, write.statusCode());
                check(write.body().contains("\"endpoint_write\""), "write limit in body");
                equal(4, handled.get());
            } finally {
                server.stop(0);
            }
        }
    }

    private static void http429Response() throws Exception {
        AtomicLong clock = new AtomicLong();
        RateLimiter limiter = new RateLimiter(config("""
                window.seconds=60
                default.org=1
                default.read=2
                default.write=1
                """), clock::get);
        RateLimitMiddleware middleware = new RateLimitMiddleware(limiter,
                exchange -> exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
        AtomicInteger handled = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/one", middleware.wrap("one", exchange -> handled(exchange, handled)));
        server.start();
        try {
            HttpClient client = HttpClient.newHttpClient();
            String uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/one";
            equal(200, request(client, uri, "POST", "a").statusCode());
            clock.set(20 * SECOND);
            HttpResponse<String> response = request(client, uri, "POST", "a");
            equal(429, response.statusCode());
            equal("40", response.headers().firstValue("Retry-After").orElseThrow());
            equal("organization, endpoint_write", response.headers().firstValue("RateLimit-Exceeded").orElseThrow());
            check(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"),
                    "JSON content type");
            equal("{\"error\":\"rate limit exceeded\",\"limits\":[\"organization\",\"endpoint_write\"]}",
                    response.body());
            equal(1, handled.get());
        } finally {
            server.stop(0);
        }
    }

    private static HttpResponse<String> request(HttpClient client, String uri, String method, String tenant)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(uri))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (tenant != null) {
            builder.header("X-Tenant-ID", tenant);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void handled(HttpExchange exchange, AtomicInteger count) throws IOException {
        count.incrementAndGet();
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }
}
