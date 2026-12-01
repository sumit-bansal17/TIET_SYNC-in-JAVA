package edu.tiet.sync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

final class Config {
    private final Map<String, String> values;

    Config() { this(environment()); }

    Config(Map<String, String> values) {
        this.values = Map.copyOf(values);
        validate();
    }

    private static Map<String, String> environment() {
        var values = new HashMap<String, String>();
        if (!"test".equals(System.getenv("NODE_ENV")) && Files.isRegularFile(Path.of(".env"))) {
            try {
                for (String line : Files.readAllLines(Path.of(".env"))) {
                    line = line.strip().replaceFirst("^export\\s+", "");
                    int separator = line.indexOf('=');
                    if (separator < 1 || line.startsWith("#")) continue;
                    String key = line.substring(0, separator).strip();
                    String value = line.substring(separator + 1).strip();
                    if (value.startsWith("\"") || value.startsWith("'")) {
                        int end = value.lastIndexOf(value.charAt(0));
                        if (end > 0) value = value.substring(1, end);
                    } else {
                        value = value.split("#", 2)[0].strip();
                    }
                    values.put(key, value);
                }
            } catch (IOException error) {
                throw new IllegalStateException("Unable to load .env", error);
            }
        }
        values.putAll(System.getenv());
        return values;
    }

    private void validate() {
        if (!Set.of("development", "production", "test").contains(mode())) {
            throw new IllegalArgumentException("Invalid NODE_ENV");
        }
        if (production() && get("DATABASE_URL", "").isBlank()) {
            throw new IllegalArgumentException("DATABASE_URL is required in production");
        }
        if (secret().length() < 16 || production() && secret().contains("dev_only")) {
            throw new IllegalArgumentException("Configure a valid JWT_SECRET for " + mode());
        }
        if (!Set.of("local", "s3", "gcs").contains(driver()) || !driver().equals("local") && bucket().isBlank()) {
            throw new IllegalArgumentException("Configure STORAGE_DRIVER and STORAGE_BUCKET");
        }
    }

    String get(String key, String fallback) { return values.getOrDefault(key, fallback); }
    String mode() { return get("NODE_ENV", "development"); }
    boolean production() { return mode().equals("production"); }
    boolean test() { return mode().equals("test"); }
    Instant now() {
        String fixed = get("TIET_SYNC_TEST_NOW", "");
        return test() && !fixed.isEmpty() ? Instant.parse(fixed) : Instant.now();
    }
    int port() { return Integer.parseInt(get("PORT", "5050")); }
    String database() { return get("DATABASE_URL", "file:./dev.db"); }
    String secret() { return get("JWT_SECRET", "tiet_sync_dev_only_secret_change_me"); }
    String issuer() { return get("JWT_ISSUER", "tiet-sync"); }
    String audience() { return get("JWT_AUDIENCE", "tiet-sync-app"); }
    String cookie() { return get("COOKIE_NAME", "tiet_sync_token"); }
    String client() { return get("CLIENT_URL", "http://localhost:3000"); }
    String logLevel() {
        String level = get("LOG_LEVEL", "info").toUpperCase(java.util.Locale.ROOT);
        if (!Set.of("FATAL", "ERROR", "WARN", "INFO", "DEBUG", "TRACE").contains(level)) {
            throw new IllegalArgumentException("Invalid LOG_LEVEL");
        }
        return level;
    }
    String driver() { return get("STORAGE_DRIVER", "local"); }
    String bucket() { return get("STORAGE_BUCKET", ""); }
    String region() { return get("AWS_REGION", "us-east-1"); }
    long uploadLimit() { return Long.parseLong(get("MAX_UPLOAD_SIZE_BYTES", "10485760")); }
    long quota() { return Long.parseLong(get("MAX_USER_STORAGE_BYTES", "20971520")); }
    Path uploads() {
        return Path.of(test() ? get("TEST_UPLOADS_DIR", "uploads") : "uploads").toAbsolutePath().normalize();
    }
}
