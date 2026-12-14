package ratelimit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.Executors;

public final class DemoServer {
    private DemoServer() {}

    public static void main(String[] args) throws IOException {
        if (args.length > 2) {
            throw new IllegalArgumentException("Usage: DemoServer [config.properties] [port]");
        }
        Path configPath = Path.of(args.length > 0 ? args[0] : "rate-limit.properties");
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 8080;
        ratelimit.RateLimiter limiter = new ratelimit.RateLimiter(ratelimit.RateLimitConfig.load(configPath));
        ratelimit.RateLimitMiddleware middleware = new ratelimit.RateLimitMiddleware(limiter,
                exchange -> exchange.getRequestHeaders().getFirst("X-Tenant-ID"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/orders", middleware.wrap("orders", DemoServer::handle));
        server.createContext("/api/invoices", middleware.wrap("invoices", DemoServer::handle));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("Listening on http://127.0.0.1:" + server.getAddress().getPort());
    }

    private static void handle(HttpExchange exchange) throws IOException {
        byte[] response = ("Handled " + exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + "\n")
                .getBytes(StandardCharsets.UTF_8);
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(200, response.length);
        try (var output = exchange.getResponseBody()) {
            output.write(response);
        }
    }
}
