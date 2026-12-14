package ratelimit;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

public final class RateLimitConfig {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private final long windowNanos;
    private final Map<String, Integer> limits;

    private RateLimitConfig(long windowNanos, Map<String, Integer> limits) {
        this.windowNanos = windowNanos;
        this.limits = Map.copyOf(limits);
    }

    public static RateLimitConfig load(Path path) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(path)) {
            properties.load(reader);
        }
        return fromProperties(properties);
    }

    public static RateLimitConfig fromProperties(Properties properties) {
        String windowValue = properties.getProperty("window.seconds");
        long seconds;
        try {
            seconds = Long.parseLong(windowValue == null ? "" : windowValue.trim());
            if (seconds <= 0) {
                throw new NumberFormatException();
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("window.seconds must be a positive integer", e);
        }
        long windowNanos;
        try {
            windowNanos = Math.multiplyExact(seconds, 1_000_000_000L);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("window.seconds is too large", e);
        }

        Map<String, Integer> limits = new HashMap<>();
        Set<String> tenants = new HashSet<>();
        Set<String> routes = new HashSet<>();
        tenants.add("");
        routes.add("");
        for (String key : properties.stringPropertyNames()) {
            if (key.equals("window.seconds")) {
                continue;
            }
            String[] parts = key.split("\\.", -1);
            if (parts.length == 2 && parts[0].equals("default") && isLimit(parts[1], true)) {
                // Default organization, read, and write thresholds.
            } else if (parts.length == 3 && parts[0].equals("tenant")
                    && validId(parts[1]) && isLimit(parts[2], true)) {
                tenants.add(parts[1]);
            } else if (parts.length == 3 && parts[0].equals("route")
                    && validId(parts[1]) && isLimit(parts[2], false)) {
                routes.add(parts[1]);
            } else if (parts.length == 5 && parts[0].equals("tenant")
                    && validId(parts[1]) && parts[2].equals("route")
                    && validId(parts[3]) && isLimit(parts[4], false)) {
                tenants.add(parts[1]);
                routes.add(parts[3]);
            } else {
                throw new IllegalArgumentException("Unknown configuration key: " + key);
            }
            try {
                int value = Integer.parseInt(properties.getProperty(key).trim());
                if (value <= 0) {
                    throw new NumberFormatException();
                }
                limits.put(key, value);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(key + " must be a positive integer", e);
            }
        }
        for (String key : new String[] {"default.org", "default.read", "default.write"}) {
            if (!limits.containsKey(key)) {
                throw new IllegalArgumentException("Missing configuration key: " + key);
            }
        }
        RateLimitConfig config = new RateLimitConfig(windowNanos, limits);
        for (String tenant : tenants) {
            for (String route : routes) {
                if (config.endpointLimit(tenant, route, false) >= config.endpointLimit(tenant, route, true)) {
                    throw new IllegalArgumentException("Write limit must be lower than read limit for tenant '"
                            + tenant + "' and route '" + route + "'");
                }
            }
        }
        return config;
    }

    private static boolean isLimit(String value, boolean allowOrg) {
        return value.equals("read") || value.equals("write") || (allowOrg && value.equals("org"));
    }

    public static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    public long windowNanos() {
        return windowNanos;
    }

    public int organizationLimit(String tenant) {
        return limits.getOrDefault("tenant." + tenant + ".org", limits.get("default.org"));
    }

    public int endpointLimit(String tenant, String route, boolean read) {
        String kind = read ? "read" : "write";
        String[] keys = {"tenant." + tenant + ".route." + route + "." + kind,
                "route." + route + "." + kind, "tenant." + tenant + "." + kind, "default." + kind};
        for (String key : keys) {
            Integer value = limits.get(key);
            if (value != null) {
                return value;
            }
        }
        throw new IllegalStateException("Missing default limit: " + kind);
    }
}
