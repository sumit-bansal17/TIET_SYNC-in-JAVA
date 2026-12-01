package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;

final class Seed {
    private static final List<String> DEMO_TABLES = List.of("Department", "Classroom", "User", "StudentProfile",
        "ProfessorProfile", "OfficeHour", "BlockedDate", "TimetableEntry", "MeetingRequest", "Task", "Note",
        "Link", "FileUpload", "Resource", "Notification", "AuditLog");
    private static final String ADMIN_AVATAR = "https://images.unsplash.com/photo-1472099645785-5658abf4ff4e?w=150&auto=format&fit=crop&q=80";
    private final Database db;
    private final Config config;

    Seed(Database db, Config config) {
        this.db = db;
        this.config = config;
    }

    void demo() {
        if (config.production()) throw new IllegalStateException("Demo seed requires a development or test database");
        Map<String, List<Map<String, Object>>> data;
        try (var stream = new ClassPathResource("demo-data.json").getInputStream()) {
            data = new ObjectMapper().readValue(stream, new TypeReference<>() {});
        } catch (IOException error) {
            throw new IllegalStateException("Cannot read demo seed data", error);
        }
        String hash = Accounts.hash("demo123", 10);
        Instant base = Instant.now();
        db.write(() -> {
            for (String table : DEMO_TABLES.reversed()) db.execute("DELETE FROM " + Database.quote(table));
            for (String table : DEMO_TABLES) {
                for (var row : data.get(table)) {
                    if (table.equals("User")) row.put("passwordHash", hash);
                    for (String timestamp : Database.DATES) {
                        if (row.get(timestamp) instanceof Number offset) row.put(timestamp, base.plusMillis(offset.longValue()));
                    }
                    db.insert(table, row);
                }
            }
            return null;
        });
    }

    void production() {
        String email = config.get("ADMIN_EMAIL", "admin@tietsync.internal").strip().toLowerCase(Locale.ROOT);
        String name = config.get("ADMIN_NAME", "System Administrator");
        String hash = Accounts.hash(config.get("ADMIN_PASSWORD", "ChangeMeProd2026!"), 12);
        String[][] departments = {
            {"CSED", "Computer Science and Engineering Department", "CSE"},
            {"ECED", "Electronics and Communication Engineering Department", "ECE"},
            {"MED", "Mechanical Engineering Department", "ME"},
            {"EED", "Electrical and Instrumentation Engineering Department", "EIE"},
            {"CED", "Civil Engineering Department", "CE"},
            {"CHED", "Chemical Engineering Department", "CHE"},
            {"BIOT", "Biotechnology Department", "BT"},
            {"MATH", "School of Mathematics", "MTH"},
            {"PHYS", "School of Physics and Materials Science", "SPMS"},
            {"CHEMS", "School of Chemistry and Biochemistry", "SCBC"}
        };
        db.write(() -> {
            var existing = db.first("User", "WHERE email = ?", email);
            var fields = map("name", name, "passwordHash", hash, "role", "ADMIN", "status", "ACTIVE");
            Map<String, Object> admin;
            if (existing == null) {
                fields.putAll(map("email", email, "avatarUrl", ADMIN_AVATAR));
                admin = db.insert("User", fields);
            } else {
                admin = db.update("User", existing.get("id"), fields);
            }
            for (String[] dept : departments) {
                var current = db.first("Department", "WHERE name = ?", dept[0]);
                if (current == null) db.insert("Department", map("name", dept[0], "fullName", dept[1], "code", dept[2]));
                else db.update("Department", current.get("id"), map("fullName", dept[1], "code", dept[2]));
            }
            db.insert("AuditLog", map("actorId", admin.get("id"), "actorName", admin.get("name"), "actorRole", "ADMIN",
                "action", "SYSTEM_INITIALIZED", "entity", "System", "entityId", admin.get("id"), "details",
                "{\"message\":\"Production database initialized with root administrator and academic departments.\",\"seededAt\":\"" + now() + "\"}"));
            return null;
        });
    }
}
