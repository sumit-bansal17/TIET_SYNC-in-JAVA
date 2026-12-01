package edu.tiet.sync;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.security.SecureRandom;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class Database implements AutoCloseable {
    private static final SecureRandom IDS = new SecureRandom();
    static final Set<String> BOOLEANS = Set.of("isOnline", "isAvailable", "done", "isRead");
    static final Set<String> DATES = Set.of("createdAt", "updatedAt");
    static final Set<String> CREATED = Set.of("User", "MeetingRequest", "Note", "Task", "Link",
        "FileUpload", "Resource", "Notification", "AuditLog");
    static final Set<String> UPDATED = Set.of("MeetingRequest", "Note");
    final boolean sqlite;
    private final HikariDataSource pool;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    Database(Config config) {
        String url = config.database();
        sqlite = url.startsWith("file:") || url.startsWith("jdbc:sqlite:");
        HikariConfig settings = new HikariConfig();
        settings.setInitializationFailTimeout(-1);
        settings.setConnectionTimeout(3000);
        if (sqlite) {
            settings.setJdbcUrl(sqliteUrl(url));
            settings.setMaximumPoolSize(1);
            settings.setMaxLifetime(0);
            settings.addDataSourceProperty("foreign_keys", "true");
            settings.addDataSourceProperty("busy_timeout", "5000");
        } else if (!url.startsWith("jdbc:")) {
            URI parsed = URI.create(url);
            String query = parsed.getRawQuery();
            String authority = parsed.getRawAuthority();
            if (parsed.getRawUserInfo() != null) {
                String[] credentials = parsed.getRawUserInfo().split(":", 2);
                settings.setUsername(decode(credentials[0]));
                if (credentials.length > 1) settings.setPassword(decode(credentials[1]));
                authority = authority.substring(parsed.getRawUserInfo().length() + 1);
            }
            List<String> parameters = new ArrayList<>();
            if (query != null) {
                for (String item : query.split("&")) {
                    if (item.startsWith("schema=")) {
                        parameters.add("currentSchema=" + item.substring("schema=".length()));
                    } else if (item.startsWith("host=") && decode(item.substring(5)).startsWith("/")) {
                        String directory = decode(item.substring(5));
                        int port = parsed.getPort() < 0 ? 5432 : parsed.getPort();
                        parameters.add("socketFactory=org.newsclub.net.unix.AFUNIXSocketFactory%24FactoryArg");
                        parameters.add("socketFactoryArg=" + URLEncoder.encode(directory + "/.s.PGSQL." + port, StandardCharsets.UTF_8));
                        parameters.add("sslmode=disable");
                    } else {
                        parameters.add(item);
                    }
                }
            }
            settings.setJdbcUrl("jdbc:postgresql://" + authority + parsed.getRawPath()
                + (parameters.isEmpty() ? "" : "?" + String.join("&", parameters)));
        } else {
            settings.setJdbcUrl(url);
        }
        pool = new HikariDataSource(settings);
        jdbc = new JdbcTemplate(pool);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(pool));
    }

    private static String sqliteUrl(String url) {
        if (url.startsWith("jdbc:")) return url;
        String file = url.substring("file:".length());
        if (file.startsWith("/") || file.startsWith(":memory:")) return "jdbc:sqlite:" + url;
        String[] parts = file.split("\\?", 2);
        Path path = Path.of("prisma").resolve(parts[0]).normalize();
        return "jdbc:sqlite:file:" + path + (parts.length == 2 ? "?" + parts[1] : "");
    }

    static String decode(String value) { return URLDecoder.decode(value, StandardCharsets.UTF_8); }

    void migrate() {
        String schema = sqlite ? "schema-sqlite.sql" : "schema-postgresql.sql";
        try {
            String sql = new ClassPathResource(schema).getContentAsString(StandardCharsets.UTF_8);
            write(() -> {
                for (String part : sql.replaceAll("(?m)^--.*$", "").split(";")) {
                    String statement = part.strip();
                    if (statement.isEmpty()) continue;
                    if (statement.startsWith("ALTER TABLE")) {
                        String constraint = statement.split("\"")[3];
                        if (number("SELECT count(*) FROM pg_constraint WHERE conname = ? AND connamespace = current_schema()::regnamespace", constraint) > 0) continue;
                    }
                    jdbc.execute(statement.replaceFirst("^CREATE (TABLE|UNIQUE INDEX|INDEX) ", "CREATE $1 IF NOT EXISTS "));
                }
                return null;
            });
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Unable to read database schema", error);
        }
    }

    <T> T write(Supplier<T> action) {
        return transactions.execute(status -> {
            if (!sqlite) jdbc.execute("SELECT pg_advisory_xact_lock(736064231)");
            return action.get();
        });
    }

    List<Map<String, Object>> query(String sql, Object... args) {
        return jdbc.query(sql, (rs, index) -> row(rs), args);
    }

    Map<String, Object> one(String sql, Object... args) {
        return query(sql, args).stream().findFirst().orElse(null);
    }

    List<Map<String, Object>> list(String table, String suffix, Object... args) {
        return query("SELECT * FROM " + quote(table) + " " + suffix, args);
    }

    Map<String, Object> first(String table, String suffix, Object... args) {
        return one("SELECT * FROM " + quote(table) + " " + suffix + " LIMIT 1", args);
    }

    Map<String, Object> get(String table, Object id) {
        return first(table, "WHERE id = ?", id);
    }

    long number(String sql, Object... args) {
        return Objects.requireNonNull(jdbc.queryForObject(sql, Long.class, args));
    }

    int execute(String sql, Object... args) { return jdbc.update(sql, args); }

    Map<String, Object> insert(String table, Map<String, Object> values) {
        var fields = new LinkedHashMap<>(values);
        fields.putIfAbsent("id", newId());
        if (CREATED.contains(table)) fields.putIfAbsent("createdAt", Instant.now());
        if (UPDATED.contains(table)) fields.putIfAbsent("updatedAt", Instant.now());
        String columns = fields.keySet().stream().map(Database::quote).collect(Collectors.joining(", "));
        String placeholders = fields.keySet().stream().map(key -> "?").collect(Collectors.joining(", "));
        execute("INSERT INTO " + quote(table) + " (" + columns + ") VALUES (" + placeholders + ")",
            fields.values().stream().map(this::parameter).toArray());
        return get(table, fields.get("id"));
    }

    Map<String, Object> update(String table, Object id, Map<String, Object> values) {
        var fields = new LinkedHashMap<>(values);
        if (UPDATED.contains(table)) fields.put("updatedAt", Instant.now());
        if (!fields.isEmpty()) {
            String columns = fields.keySet().stream().map(key -> quote(key) + " = ?").collect(Collectors.joining(", "));
            var arguments = new ArrayList<>(fields.values());
            arguments.add(id);
            int changed = execute("UPDATE " + quote(table) + " SET " + columns + " WHERE id = ?",
                arguments.stream().map(this::parameter).toArray());
            if (changed == 0) return null;
        }
        return get(table, id);
    }

    boolean delete(String table, Object id) { return execute("DELETE FROM " + quote(table) + " WHERE id = ?", id) > 0; }

    private static String newId() {
        var id = new StringBuilder("c").append(Long.toString(System.currentTimeMillis(), 36));
        while (id.length() < 25) id.append(Character.forDigit(IDS.nextInt(36), 36));
        return id.toString();
    }

    private Object parameter(Object value) {
        if (value instanceof Instant instant) {
            return sqlite ? instant.toEpochMilli() : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        }
        return value;
    }

    private Map<String, Object> row(ResultSet rs) throws SQLException {
        var result = new LinkedHashMap<String, Object>();
        var metadata = rs.getMetaData();
        for (int index = 1; index <= metadata.getColumnCount(); index++) {
            String name = metadata.getColumnLabel(index);
            Object value = rs.getObject(index);
            if (value != null && BOOLEANS.contains(name)) value = rs.getBoolean(index);
            if (value != null && DATES.contains(name)) {
                Instant date;
                if (!sqlite && value instanceof Timestamp) {
                    date = rs.getObject(index, LocalDateTime.class).toInstant(ZoneOffset.UTC);
                } else if (value instanceof Number numeric) {
                    date = Instant.ofEpochMilli(numeric.longValue());
                } else {
                    String dateText = value.toString().replace(' ', 'T');
                    date = Instant.parse(dateText.endsWith("Z") || dateText.matches(".*[+-]\\d{2}:\\d{2}$") ? dateText : dateText + "Z");
                }
                value = Web.iso(date);
            }
            result.put(name, value);
        }
        return result;
    }

    static String quote(String name) { return "\"" + name + "\""; }
    @Override public void close() { pool.close(); }
}
