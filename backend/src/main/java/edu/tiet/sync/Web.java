package edu.tiet.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

@RestController
final class Web implements AutoCloseable {
    static final Logger LOG = LoggerFactory.getLogger(Web.class);
    static final DateTimeFormatter ISO = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();
    static final int BODY_LIMIT = 15 * 1024 * 1024;
    static final String BACKEND = "TIET-Sync Academic Backend";
    final List<Route> routes = new ArrayList<>();
    final Database db;
    final Config config;
    final ObjectMapper json;
    final Accounts accounts;
    private final Storage storage;
    private final Limits general = new Limits(1000);
    private final Limits login = new Limits(30);

    Web(Database db, Config config, ObjectMapper json) {
        this.db = db;
        this.config = config;
        this.json = json;
        accounts = new Accounts(this);
        var directory = new Directories(this);
        var schedule = new Schedule(this);
        storage = new Storage(config);
        accounts.routes();
        directory.routes();
        schedule.routes();
        new Meetings(this, storage).routes();
        var workspace = new Workspace(this, storage);
        workspace.routes();
        new Operations(this).routes();
        new Admin(this, schedule).routes();
        route("GET", "/api/health", r -> map("status", "ok", "system", BACKEND,
            "timestamp", iso(config.now()), "uptime", Math.round(ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0)));
        route("GET", "/api/ready", r -> {
            try {
                db.number("SELECT 1");
                return map("status", "ready", "database", "connected", "system", BACKEND, "timestamp", iso(config.now()));
            } catch (Exception error) {
                return r.status(503, map("status", "unready", "database", "disconnected",
                    "error", config.production() ? "Database unavailable" : error.getMessage()));
            }
        });
        workspace.summaryRoutes();
    }

    @Override public void close() { storage.close(); }

    interface Handler { Object handle(Req request) throws Exception; }
    record Route(String method, Pattern path, List<String> names, List<String> roles, Handler handler) {}

    void route(String method, String path, Handler handler, String... roles) {
        if (roles.length == 0) add(method, path, handler, null);
        else add(method, path, handler, List.of(roles));
    }

    void auth(String method, String path, Handler handler) { add(method, path, handler, List.of()); }

    private void add(String method, String path, Handler handler, List<String> roles) {
        var names = new ArrayList<String>();
        var expression = new StringBuilder("^");
        for (String part : path.substring(1).split("/")) {
            expression.append('/');
            if (part.startsWith(":")) {
                names.add(part.substring(1));
                expression.append("([^/]+)");
            } else {
                expression.append(Pattern.quote(part));
            }
        }
        routes.add(new Route(method, Pattern.compile(expression + "/?$", Pattern.CASE_INSENSITIVE), names, roles, handler));
    }

    @RequestMapping("/**")
    public void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
        Req req = new Req(request, response);
        addSecurityHeaders(response);
        try {
            if (cors(req)) return;
            String path = request.getRequestURI();
            String method = request.getMethod();
            if (path.equalsIgnoreCase("/api") || path.regionMatches(true, 0, "/api/", 0, 5)) {
                general.check(req, "Too many requests from this IP, please try again later.");
                if (request.getContentLengthLong() > BODY_LIMIT && !req.multipart()) throw error(413, "request entity too large");
                if (path.matches("(?i)/api/auth/login/?") && method.equals("POST") && !config.test()) {
                    login.check(req, "Too many login attempts. Please try again later.");
                }
                for (Route route : routes) {
                    if (!(route.method().equals(method) || method.equals("HEAD") && route.method().equals("GET"))) continue;
                    var match = route.path().matcher(path);
                    if (!match.matches()) continue;
                    for (int i = 0; i < route.names().size(); i++) req.params.put(route.names().get(i), Database.decode(match.group(i + 1).replace("+", "%2B")));
                    if (route.roles() != null) accounts.authorize(req, route.roles());
                    Object result = route.handler().handle(req);
                    if (result != null) send(req, result);
                    return;
                }
                throw error(404, "API endpoint " + method + " " + req.originalUrl() + " not found.");
            }
            serve(req);
        } catch (ApiError error) {
            response.setStatus(error.status);
            send(req, error.body);
        } catch (Exception error) {
            LOG.error("Error handling {} {}", request.getMethod(), request.getRequestURI(), error);
            if (response.isCommitted()) return;
            response.setStatus(500);
            String message = config.production() || error.getMessage() == null
                ? "Internal academic server error" : error.getMessage();
            if (!request.getRequestURI().startsWith("/api") && req.accepts("text/html")) {
                send(req, template("500.html").replace("{{ERROR_MESSAGE}}", escape(message)));
            } else {
                send(req, map("error", message));
            }
        } finally {
            LOG.debug("{} {} {}", request.getMethod(), request.getRequestURI(), response.getStatus());
        }
    }

    private boolean cors(Req r) {
        String origin = r.http.getHeader("Origin");
        r.response.addHeader("Vary", "Origin");
        if (origin != null) {
            if (config.production() && Arrays.stream(config.client().split(",")).map(String::strip).noneMatch(origin::equals)) {
                throw error(500, "Internal academic server error");
            }
            r.response.setHeader("Access-Control-Allow-Origin", origin);
        }
        r.response.setHeader("Access-Control-Allow-Credentials", "true");
        if (r.http.getMethod().equals("OPTIONS")) {
            r.response.setHeader("Access-Control-Allow-Methods", "GET,POST,PUT,PATCH,DELETE,OPTIONS");
            r.response.setHeader("Access-Control-Allow-Headers", "Content-Type,Authorization,X-Requested-With");
            r.response.setStatus(204);
            return true;
        }
        return false;
    }

    private void addSecurityHeaders(HttpServletResponse response) {
        map("Cross-Origin-Opener-Policy", "same-origin", "Cross-Origin-Resource-Policy", "cross-origin",
            "Origin-Agent-Cluster", "?1", "Referrer-Policy", "no-referrer", "Strict-Transport-Security", "max-age=31536000; includeSubDomains",
            "X-Content-Type-Options", "nosniff", "X-DNS-Prefetch-Control", "off", "X-Download-Options", "noopen",
            "X-Frame-Options", "SAMEORIGIN", "X-Permitted-Cross-Domain-Policies", "none", "X-XSS-Protection", "0")
            .forEach((key, value) -> response.setHeader(key, value.toString()));
    }

    private void serve(Req r) throws IOException {
        String path = r.http.getRequestURI();
        if (Set.of("GET", "HEAD").contains(r.http.getMethod())) {
            if (path.equals("/")) {
                if (r.accepts("application/json")) {
                    var endpoints = new LinkedHashMap<String, Object>();
                    for (String group : List.of("health", "auth", "professors", "classrooms", "timetable", "requests", "workspace",
                        "resources", "notifications", "dashboard", "admin")) {
                        endpoints.put(group, "/api/" + group);
                    }
                    send(r, map("status", "ok", "system", "TIET-Sync Academic API Server", "port", config.port(),
                        "frontendUrl", config.client(), "healthCheck", "/api/health",
                        "documentation", "See README.md and openapi.json for full API specifications", "endpoints", endpoints));
                } else {
                    String demo = config.production() ? "" : template("demo-accounts.html");
                    send(r, template("index.html").replace("{{VERSION}}", "1.0.0").replace("{{ENV}}", config.mode())
                        .replace("{{DEMO_ACCOUNTS_SECTION}}", demo));
                }
                return;
            }
            if (path.equals("/docs") || path.equals("/docs/")) {
                send(r, template("docs.html"));
                return;
            }
            if (path.equals("/openapi.json")) {
                if (sendFile(r, Path.of("openapi.json"), MediaType.APPLICATION_JSON_VALUE)) return;
                throw error(404, "OpenAPI specification not found");
            }
            for (String root : List.of("server/public", "public")) {
                Path base = Path.of(root).toAbsolutePath();
                Path file = base.resolve(Database.decode(path.substring(1).replace("+", "%2B"))).normalize();
                if (file.startsWith(base) && sendFile(r, file, r.http.getServletContext().getMimeType(file.toString()))) return;
            }
        }
        r.response.setStatus(404);
        if (r.accepts("text/html")) {
            send(r, template("404.html").replace("{{REQUEST_PATH}}", escape(r.originalUrl())));
        } else {
            send(r, map("error", "Route " + r.http.getMethod() + " " + r.originalUrl() + " not found. API routes are under /api/*",
                "frontendUrl", config.client()));
        }
    }

    private String template(String name) throws IOException {
        return Files.readString(Path.of("server/src/views", name))
            .replace("{{PORT}}", Integer.toString(config.port())).replace("{{CLIENT_URL}}", escape(config.client()));
    }

    private boolean sendFile(Req r, Path file, String type) throws IOException {
        if (!Files.isRegularFile(file)) return false;
        r.response.setContentType(type == null ? "application/octet-stream" : type);
        r.response.setContentLengthLong(Files.size(file));
        if (!r.http.getMethod().equals("HEAD")) Files.copy(file, r.response.getOutputStream());
        return true;
    }

    private void send(Req r, Object body) throws IOException {
        boolean html = body instanceof String;
        r.response.setContentType(html ? "text/html;charset=UTF-8" : "application/json;charset=UTF-8");
        byte[] bytes = html ? body.toString().getBytes(StandardCharsets.UTF_8) : json.writeValueAsBytes(body);
        if (r.http.getMethod().equals("HEAD")) r.response.setContentLength(bytes.length);
        else r.response.getOutputStream().write(bytes);
    }

    final class Req {
        final HttpServletRequest http;
        final HttpServletResponse response;
        final Map<String, String> params = new LinkedHashMap<>();
        Map<String, Object> user;
        private Map<String, Object> body;

        Req(HttpServletRequest http, HttpServletResponse response) {
            this.http = http;
            this.response = response;
        }

        String p(String key) { return params.get(key); }
        String q(String key) { return http.getParameter(key); }
        String id() { return str(user.get("id")); }
        String role() { return str(user.get("role")); }
        boolean admin() { return role().equals("ADMIN"); }
        boolean accepts(String value) { return or(http.getHeader("Accept"), "").contains(value); }
        boolean multipart() { return or(http.getContentType(), "").startsWith("multipart/"); }
        String originalUrl() { return http.getRequestURI() + (http.getQueryString() == null ? "" : "?" + http.getQueryString()); }
        Object status(int code, Object value) { response.setStatus(code); return value; }

        String cookie(String name) {
            if (http.getCookies() != null) {
                for (Cookie cookie : http.getCookies()) if (cookie.getName().equals(name)) return cookie.getValue();
            }
            return null;
        }

        MultipartFile file(String name) {
            if (!(http instanceof MultipartHttpServletRequest multi)) return null;
            var files = multi.getMultiFileMap();
            if (files.size() > 1 || !files.isEmpty() && (files.get(name) == null || files.get(name).size() != 1)) {
                throw error(500, "Unexpected field");
            }
            return multi.getFile(name);
        }

        Map<String, Object> body() {
            if (body != null) return body;
            body = new LinkedHashMap<>();
            String contentType = or(http.getContentType(), "");
            if (multipart() || contentType.startsWith("application/x-www-form-urlencoded")) {
                http.getParameterMap().forEach((key, values) -> body.put(key, values.length == 1 ? values[0] : Arrays.asList(values)));
            } else if (contentType.startsWith("application/json")) {
                try {
                    byte[] bytes = http.getInputStream().readNBytes(BODY_LIMIT + 1);
                    if (bytes.length > BODY_LIMIT) throw error(413, "request entity too large");
                    if (bytes.length > 0) {
                        Object parsed = json.readValue(bytes, Object.class);
                        if (!(parsed instanceof Map)) throw error(400, "Validation error: Invalid request body");
                        body = object(parsed);
                    }
                } catch (IOException error) {
                    throw error(400, "Invalid request body");
                }
            }
            return body;
        }
    }

    private static final class Limits {
        record Window(long start, int count) {}
        private final ConcurrentHashMap<String, Window> clients = new ConcurrentHashMap<>();
        private final int max;
        private volatile long lastCleanup;
        Limits(int max) { this.max = max; }

        void check(Req req, String message) {
            long time = Instant.now().getEpochSecond();
            if (time - lastCleanup > 900) {
                lastCleanup = time;
                clients.values().removeIf(window -> window.start() + 900 <= time);
            }
            String address = req.http.getHeader("X-Forwarded-For");
            String client = address == null ? req.http.getRemoteAddr() : address.substring(address.lastIndexOf(',') + 1).strip();
            Window window = clients.compute(client, (key, previous) -> previous == null || previous.start() + 900 <= time
                ? new Window(time, 1) : new Window(previous.start(), previous.count() + 1));
            req.response.setHeader("RateLimit-Policy", max + ";w=900");
            req.response.setIntHeader("RateLimit-Limit", max);
            req.response.setIntHeader("RateLimit-Remaining", Math.max(0, max - window.count()));
            req.response.setIntHeader("RateLimit-Reset", (int) (window.start() + 900 - time));
            if (window.count() > max) {
                req.response.setIntHeader("Retry-After", (int) (window.start() + 900 - time));
                throw error(429, message);
            }
        }
    }

    static final class ApiError extends RuntimeException {
        final int status;
        final Map<String, Object> body;
        ApiError(int status, Map<String, Object> body) {
            super(str(body.get("error")));
            this.status = status;
            this.body = body;
        }
    }

    static ApiError error(int status, String message) { return new ApiError(status, map("error", message)); }
    static void require(boolean valid, int status, String message) { if (!valid) throw error(status, message); }
    static Map<String, Object> map(Object... pairs) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }
    static Map<String, Object> pick(Map<String, Object> source, String... fields) {
        var result = new LinkedHashMap<String, Object>();
        for (String field : fields) if (source.containsKey(field)) result.put(field, source.get(field));
        return result;
    }
    static Map<String, Object> success() { return map("success", true); }
    static Map<String, Object> success(String message) { return map("success", true, "message", message); }
    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value) { return value instanceof Map ? (Map<String, Object>) value : Map.of(); }
    static List<?> array(Object value) { return value instanceof List<?> list ? list : List.of(); }
    static String str(Object value) { return value == null ? null : value.toString(); }
    static String s(Map<String, Object> data, String key) { return str(data.get(key)); }
    static boolean truth(Object value) {
        return value != null && !Boolean.FALSE.equals(value) && !"".equals(value) && (!(value instanceof Number n) || n.doubleValue() != 0);
    }
    static String or(Object value, String fallback) { return truth(value) ? str(value) : fallback; }
    static boolean eq(Object left, Object right) { return Objects.equals(left, right); }
    static boolean filter(String value) { return truth(value) && !"all".equalsIgnoreCase(value); }
    static Object first(List<?> rows) { return rows.isEmpty() ? null : rows.getFirst(); }
    static String iso(Instant date) { return ISO.format(date); }
    static String now() { return iso(Instant.now()); }
    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
    static boolean url(String text) {
        try { return URI.create(text).isAbsolute(); }
        catch (IllegalArgumentException error) { return false; }
    }
    String json(Object value) {
        try { return json.writeValueAsString(value); }
        catch (IOException error) { throw new IllegalArgumentException("Cannot encode JSON", error); }
    }
    void audit(Req r, String action, String entity, Object id, Object details) {
        audit(r.user, action, entity, id, details);
    }
    void audit(Map<String, Object> actor, String action, String entity, Object id, Object details) {
        try {
            db.insert("AuditLog", map("actorId", actor.get("id"), "actorName", or(actor.get("name"), "System"),
                "actorRole", or(actor.get("role"), "SYSTEM"), "action", action, "entity", entity,
                "entityId", id, "details", details instanceof String ? details : json(details)));
        } catch (Exception error) {
            LOG.warn("Failed to write audit log", error);
        }
    }
    void notify(Object user, String type, String title, String message, String link) {
        try {
            db.insert("Notification", map("userId", user, "type", type, "title", title, "message", message, "link", link));
        } catch (Exception error) {
            LOG.warn("Failed to create notification", error);
        }
    }

    static ApiError validation(String key, String message, Object... issue) {
        var details = map(issue);
        details.put("path", List.of(key.split("\\.")));
        details.put("message", message);
        return new ApiError(400, map("error", "Validation error: " + key + ": " + message, "details", List.of(details)));
    }
    static String string(Map<String, Object> body, String key, boolean optional, int minimum, String message) {
        Object value = body.get(key);
        if (optional && !body.containsKey(key)) return null;
        if (!(value instanceof String text)) throw invalidType(key, "string", body);
        if (text.length() < minimum) throw validation(key, message, "origin", "string", "code", "too_small", "minimum", minimum, "inclusive", true);
        return text;
    }
    static ApiError invalidType(String key, String expected, Map<String, Object> body) {
        Object value = body.get(key);
        String actual = value == null ? (body.containsKey(key) ? "null" : "undefined")
            : value instanceof String ? "string" : value instanceof Number ? "number" : value instanceof Boolean ? "boolean"
            : value instanceof List ? "array" : "object";
        return validation(key, "Invalid input: expected " + expected + ", received " + actual,
            "expected", expected, "code", "invalid_type");
    }
}
