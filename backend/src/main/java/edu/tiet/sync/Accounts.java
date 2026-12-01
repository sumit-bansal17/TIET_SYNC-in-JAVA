package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import com.fasterxml.jackson.core.type.TypeReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.bcrypt.BCrypt;

final class Accounts {
    private static final long SESSION_SECONDS = 7 * 24 * 60 * 60;
    private static final String PROFESSOR_AVATAR = "https://images.unsplash.com/photo-1507003211169-0a1dd7228f2d?w=150&auto=format&fit=crop&q=80";
    private static final String STUDENT_AVATAR = "https://images.unsplash.com/photo-1534528741775-53994a69daeb?w=150&auto=format&fit=crop&q=80";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private final Web web;
    private final Config config;
    private final Database db;

    Accounts(Web web) {
        this.web = web;
        config = web.config;
        db = web.db;
    }

    void routes() {
        web.route("POST", "/api/auth/register", this::register);
        web.route("POST", "/api/auth/login", this::login);
        web.route("POST", "/api/auth/logout", r -> {
            for (String name : List.of(config.cookie(), "token")) {
                r.response.addHeader("Set-Cookie", name + "=; Path=/; Expires=Thu, 01 Jan 1970 00:00:00 GMT");
            }
            return success("Logged out successfully");
        });
        web.auth("GET", "/api/auth/me", r -> format(r.user, true));
        web.auth("PATCH", "/api/auth/change-password", this::changePassword);
    }

    void authorize(Req r, List<String> roles) {
        String header = r.http.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ")
            ? header.split(" ", -1)[1] : or(r.cookie(config.cookie()), r.cookie("token"));
        require(truth(token), 401, "Authentication required. Please sign in.");
        Map<String, Object> user;
        try {
            String id = verify(token);
            user = db.get("User", id);
        } catch (Exception error) {
            throw error(401, "Invalid or expired session token.");
        }
        require(user != null && !"INACTIVE".equals(user.get("status")), 401, "User account is inactive or not found.");
        r.user = user;
        require(roles.isEmpty() || roles.contains(r.role()), 403,
            "Access denied. Requires one of roles: [" + String.join(", ", roles) + "]. You are logged in as " + r.role() + ".");
    }

    private Object register(Req r) {
        var body = r.body();
        String name = string(body, "name", false, 2, "Name must be at least 2 characters");
        String email = email(body).toLowerCase(Locale.ROOT);
        if (!email.endsWith(".edu") && !email.endsWith(".ac.in") && !email.endsWith("@demo.com")) {
            throw validation("email", "Institutional / university email is required (e.g. @thapar.edu)", "code", "custom");
        }
        String password = string(body, "password", false, 6, "Password must be at least 6 characters");
        String inputRole = or(body.getOrDefault("role", "STUDENT"), "");
        var validRoles = List.of("STUDENT", "PROFESSOR", "student", "professor");
        if (!validRoles.contains(inputRole)) {
            throw validation("role", "Invalid option: expected one of \"STUDENT\"|\"PROFESSOR\"|\"student\"|\"professor\"",
                "code", "invalid_value", "values", validRoles);
        }
        String role = inputRole.toUpperCase(Locale.ROOT);
        if (body.containsKey("profile") && !(body.get("profile") instanceof Map)) throw invalidType("profile", "object", body);
        var profile = object(body.get("profile"));
        for (String field : List.of("rollNo", "branch", "year", "teacherCode", "department", "designation", "officeLocation", "officeHours", "research", "bio")) {
            if (profile.containsKey(field) && !(profile.get(field) instanceof String)) {
                throw invalidType("profile." + field, "string", map("profile." + field, profile.get(field)));
            }
        }
        try {
            var user = db.write(() -> {
                require(findEmail(email) == null, 409, "An account with this email already exists.");
                boolean professor = role.equals("PROFESSOR");
                var created = db.insert("User", map("name", name, "email", email, "passwordHash", hash(password, 10),
                    "role", role, "avatarUrl", professor ? PROFESSOR_AVATAR : STUDENT_AVATAR));
                Object id = created.get("id");
                if (professor) {
                    var department = db.first("Department", "");
                    String millis = Long.toString(System.currentTimeMillis());
                    db.insert("ProfessorProfile", map("userId", id, "teacherCode", or(profile.get("teacherCode"), "TCH-" + millis.substring(millis.length() - 4)),
                        "departmentId", department == null ? "dept-1" : department.get("id"), "designation", or(profile.get("designation"), "ASSISTANT"),
                        "officeLocation", or(profile.get("officeLocation"), "Faculty Block"), "bio", or(profile.get("bio"), "Academic instructor and researcher."),
                        "researchAreas", or(profile.get("research"), "Computing Sciences"), "isOnline", true));
                } else {
                    db.insert("StudentProfile", map("userId", id, "rollNo", or(profile.get("rollNo"), "10230" + ThreadLocalRandom.current().nextInt(1000, 10000)),
                        "branch", or(profile.get("branch"), "Computer Science & Engineering"), "year", or(profile.get("year"), "3rd Year (Batch 2023-2027)")));
                }
                return created;
            });
            web.audit(user, "USER_REGISTER", "User", user.get("id"), "New account registered as " + role + ": " + email);
            return r.status(201, session(r, user, false));
        } catch (ApiError error) {
            throw error;
        } catch (Exception error) {
            LOG.warn("Registration error", error);
            throw error(500, "Internal server error during registration");
        }
    }

    private Object login(Req r) {
        var body = r.body();
        String email = email(body).toLowerCase(Locale.ROOT).strip();
        String password = string(body, "password", false, 1, "Password required");
        try {
            var user = findEmail(email);
            if (user == null && email.equals("prof@demo.com")) user = findEmail("professor@demo.com");
            require(user != null, 401, "Invalid email or password");
            require(!"INACTIVE".equals(user.get("status")), 403, "This academic account has been deactivated. Please contact administrator.");
            boolean demo = !config.production() && s(user, "email").endsWith("@demo.com") && Set.of("demo123", "password123").contains(password);
            require(matches(password, s(user, "passwordHash")) || demo, 401, "Invalid email or password");
            web.audit(user, "USER_LOGIN", "Auth", user.get("id"),
                "User signed in successfully: " + user.get("email") + " (" + user.get("role") + ")");
            return session(r, user, true);
        } catch (ApiError error) {
            throw error;
        } catch (Exception error) {
            LOG.warn("Login error", error);
            throw error(500, "Internal server error during login");
        }
    }

    private Object changePassword(Req r) {
        var body = r.body();
        String old = string(body, "oldPassword", false, 1, "Old password required");
        String replacement = string(body, "newPassword", false, 6, "New password must be at least 6 characters");
        db.write(() -> {
            var user = db.get("User", r.id());
            require(user != null, 404, "User not found");
            require(matches(old, s(user, "passwordHash")), 400, "Current password is incorrect");
            db.update("User", r.id(), map("passwordHash", hash(replacement, 10)));
            return null;
        });
        web.audit(r, "PASSWORD_CHANGED", "User", r.id(), "User updated their password successfully");
        return success("Password updated successfully");
    }

    private Object session(Req r, Map<String, Object> user, boolean includeHours) {
        String token = sign(user);
        r.response.addHeader("Set-Cookie", ResponseCookie.from(config.cookie(), token).httpOnly(true)
            .secure(config.production()).sameSite(config.production() ? "None" : "Lax").path("/").maxAge(SESSION_SECONDS).build().toString());
        return map("user", format(user, includeHours), "token", token);
    }

    Map<String, Object> findEmail(String email) { return db.first("User", "WHERE email = ?", email); }

    Map<String, Object> format(Map<String, Object> user, boolean includeHours) {
        var result = pick(user, "id", "name", "email", "avatarUrl", "status");
        result.put("role", s(user, "role").toLowerCase(Locale.ROOT));
        result.put("avatar", user.get("avatarUrl"));
        var student = studentProfile(user.get("id"));
        var professor = professorProfile(user.get("id"));
        Map<String, Object> profile = map("designation", "Dean Academic Administration", "department", "Administration");
        if (student != null) {
            profile = pick(student, "rollNo", "branch", "year");
        } else if (professor != null) {
            profile = pick(professor, "teacherCode", "designation", "officeLocation", "bio", "isOnline");
            profile.put("department", departmentName(professor));
            profile.put("research", professor.get("researchAreas"));
            profile.put("officeHours", or(includeHours ? hourText(officeHours(professor.get("id"))) : null, "Mon-Fri: 03:00 PM - 05:00 PM"));
        }
        result.put("profile", profile);
        return result;
    }

    Map<String, Object> studentProfile(Object userId) { return db.first("StudentProfile", "WHERE \"userId\" = ?", userId); }
    Map<String, Object> professorProfile(Object userId) { return db.first("ProfessorProfile", "WHERE \"userId\" = ?", userId); }
    String departmentName(Map<String, Object> profile) {
        var department = profile == null ? null : db.get("Department", profile.get("departmentId"));
        return department == null ? "CSED" : or(department.get("name"), "CSED");
    }

    List<Map<String, Object>> officeHours(Object profileId) { return db.list("OfficeHour", "WHERE \"professorId\" = ?", profileId); }
    static String hourText(List<Map<String, Object>> hours) {
        return hours.stream().map(h -> h.get("dayName") + ": " + h.get("startTime") + " - " + h.get("endTime"))
            .collect(Collectors.joining(" | "));
    }

    private static String email(Map<String, Object> body) {
        String email = string(body, "email", false, 0, "");
        if (!email.matches("(?i)^(?!\\.)(?!.*\\.\\.)[A-Z0-9_'+.\\-]*[A-Z0-9_+\\-]@(?:[A-Z0-9][A-Z0-9\\-]*\\.)+[A-Z]{2,}$")) {
            throw validation("email", "Invalid email address", "origin", "string", "code", "invalid_format", "format", "email");
        }
        return email;
    }

    static String hash(String password, int rounds) {
        return BCrypt.hashpw(passwordBytes(password), BCrypt.gensalt(rounds));
    }

    static boolean matches(String password, String hash) {
        return BCrypt.checkpw(passwordBytes(password), hash);
    }

    private static byte[] passwordBytes(String password) {
        byte[] bytes = password.getBytes(StandardCharsets.UTF_8);
        return bytes.length <= 72 ? bytes : java.util.Arrays.copyOf(bytes, 72);
    }

    private String sign(Map<String, Object> user) {
        long now = config.now().getEpochSecond();
        String header = encoded(web.json(map("alg", "HS256", "typ", "JWT")));
        String payload = encoded(web.json(map("id", user.get("id"), "role", user.get("role"),
            "iat", now, "exp", now + SESSION_SECONDS, "aud", config.audience(), "iss", config.issuer())));
        String token = header + "." + payload;
        return token + "." + ENCODER.encodeToString(signature(token, "HmacSHA256"));
    }

    private String verify(String token) throws Exception {
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || !token.matches("[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+\\.[A-Za-z0-9_\\-]+")) throw new IllegalArgumentException();
        var header = web.json.readValue(DECODER.decode(parts[0]), new TypeReference<Map<String, Object>>() {});
        String mac = switch (or(header.get("alg"), "")) {
            case "HS256" -> "HmacSHA256";
            case "HS384" -> "HmacSHA384";
            case "HS512" -> "HmacSHA512";
            default -> throw new IllegalArgumentException();
        };
        if (!MessageDigest.isEqual(signature(parts[0] + "." + parts[1], mac), DECODER.decode(parts[2]))) throw new IllegalArgumentException();
        var payload = web.json.readValue(DECODER.decode(parts[1]), new TypeReference<Map<String, Object>>() {});
        long now = config.now().getEpochSecond();
        if (!(payload.get("id") instanceof String id) || !eq(payload.get("iss"), config.issuer())
            || !eq(payload.get("aud"), config.audience()) && !array(payload.get("aud")).contains(config.audience())
            || payload.containsKey("exp") && (!(payload.get("exp") instanceof Number exp) || exp.longValue() <= now)
            || payload.containsKey("nbf") && (!(payload.get("nbf") instanceof Number nbf) || nbf.longValue() > now)) {
            throw new IllegalArgumentException();
        }
        return id;
    }

    private byte[] signature(String text, String algorithm) {
        try {
            Mac mac = Mac.getInstance(algorithm);
            mac.init(new SecretKeySpec(config.secret().getBytes(StandardCharsets.UTF_8), algorithm));
            return mac.doFinal(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception error) {
            throw new IllegalStateException("Cannot sign session", error);
        }
    }

    private static String encoded(String value) { return ENCODER.encodeToString(value.getBytes(StandardCharsets.UTF_8)); }
}
