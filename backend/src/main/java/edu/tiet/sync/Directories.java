package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.dao.DuplicateKeyException;

final class Directories {
    static final String ROOM_IMAGE = "https://images.unsplash.com/photo-1577495508048-b635879837f1?w=600&auto=format&fit=crop&q=80";
    private final Web web;
    private final Database db;
    private final Accounts accounts;

    Directories(Web web) {
        this.web = web;
        db = web.db;
        accounts = web.accounts;
    }

    void routes() {
        web.route("GET", "/api/professors", this::professors);
        web.route("GET", "/api/professors/:id", this::professor);
        web.route("PATCH", "/api/professors/me", this::editProfessor, "PROFESSOR");
        web.route("GET", "/api/classrooms", this::classrooms);
        web.route("GET", "/api/classrooms/:id", r -> {
            noCache(r);
            var room = db.get("Classroom", r.p("id"));
            require(room != null, 404, "Classroom not found");
            var result = room(room, false);
            result.put("schedule", db.list("TimetableEntry", "WHERE \"roomId\" = ?", r.p("id")));
            return result;
        });
        web.route("POST", "/api/classrooms", r -> {
            noCache(r);
            return createClassroom(r, false);
        }, "ADMIN");
        web.route("DELETE", "/api/classrooms/:id", r -> {
            require(db.delete("Classroom", r.p("id")), 500, "Failed to delete classroom");
            return success("Classroom deleted");
        }, "ADMIN");
    }

    private Object professors(Req r) {
        var args = new ArrayList<Object>();
        var query = new StringBuilder("""
            SELECT u.* FROM "User" u
            LEFT JOIN "ProfessorProfile" p ON p."userId" = u.id
            LEFT JOIN "Department" d ON d.id = p."departmentId"
            WHERE u.role = 'PROFESSOR' AND u.status = 'ACTIVE'
            """);
        if (truth(r.q("search"))) {
            query.append(" AND (u.name LIKE ? OR u.email LIKE ? OR p.\"teacherCode\" LIKE ? OR p.\"researchAreas\" LIKE ?)");
            for (int i = 0; i < 4; i++) args.add("%" + r.q("search") + "%");
        }
        if (filter(r.q("department"))) {
            query.append(" AND d.name = ?");
            args.add(r.q("department"));
        }
        query.append(switch (or(r.q("sort"), "")) {
            case "name_desc" -> " ORDER BY u.name DESC";
            case "recent" -> " ORDER BY u.\"createdAt\" DESC";
            default -> " ORDER BY u.name ASC";
        });
        return db.query(query.toString(), args.toArray()).stream().map(user -> professorCard(user, false)).toList();
    }

    private Object professor(Req r) {
        var user = db.get("User", r.p("id"));
        require(user != null && eq(user.get("role"), "PROFESSOR"), 404, "Professor not found");
        var response = professorCard(user, false);
        response.put("timetable", db.list("TimetableEntry", "WHERE \"ownerId\" = ?", r.p("id")));
        var profile = accounts.professorProfile(r.p("id"));
        response.put("blockedDates", profile == null ? List.of() : db.list("BlockedDate", "WHERE \"professorId\" = ?", profile.get("id")));
        return response;
    }

    private Object editProfessor(Req r) {
        var data = r.body();
        for (String field : List.of("bio", "researchAreas", "research", "officeLocation")) string(data, field, true, 0, "");
        if (data.containsKey("isOnline") && !(data.get("isOnline") instanceof Boolean)) throw invalidType("isOnline", "boolean", data);
        var fields = pick(data, "bio", "officeLocation", "isOnline");
        String areas = or(data.get("researchAreas"), s(data, "research"));
        if (areas != null) fields.put("researchAreas", areas);
        var profile = accounts.professorProfile(r.id());
        require(profile != null, 500, "Failed to update professor profile");
        db.update("ProfessorProfile", profile.get("id"), fields);
        web.audit(r, "PROFESSOR_PROFILE_UPDATED", "ProfessorProfile", profile.get("id"), "Professor updated their public academic profile");
        return professorCard(r.user, false);
    }

    Map<String, Object> professorCard(Map<String, Object> user, boolean admin) {
        var p = accounts.professorProfile(user.get("id"));
        var values = p == null ? Map.<String, Object>of() : p;
        var hours = p == null ? List.<Map<String, Object>>of() : accounts.officeHours(p.get("id"));
        var response = pick(user, "id", "email", "name", "avatarUrl", "status");
        response.put("role", "professor");
        response.put("avatar", user.get("avatarUrl"));
        String research = or(values.get("researchAreas"), "");
        var profile = map("teacherCode", or(values.get("teacherCode"), admin ? "" : "TCH-001"),
            "department", accounts.departmentName(p), "designation", or(values.get("designation"), admin ? "ASSISTANT" : "ASSOCIATE"),
            "officeLocation", or(values.get("officeLocation"), admin ? "" : "Block C, Faculty Wing"), "bio", or(values.get("bio"), ""),
            "research", research, "isOnline", values.getOrDefault("isOnline", true),
            "officeHours", p == null && !admin ? "Mon & Wed: 03:00 PM - 05:00 PM" : Accounts.hourText(hours));
        if (admin) response.put("createdAt", user.get("createdAt"));
        else profile.putAll(map("officeHoursList", hours, "researchAreas", research));
        response.put("profile", profile);
        return response;
    }

    private Object classrooms(Req r) {
        noCache(r);
        var parts = new ArrayList<String>();
        var args = new ArrayList<Object>();
        if (truth(r.q("search"))) {
            parts.add("(name LIKE ? OR code LIKE ? OR block LIKE ? OR location LIKE ?)");
            for (int i = 0; i < 4; i++) args.add("%" + r.q("search") + "%");
        }
        if (filter(r.q("block"))) {
            parts.add("block LIKE ?");
            args.add("%" + r.q("block") + "%");
        }
        if (filter(r.q("type"))) {
            parts.add("type LIKE ?");
            args.add("%" + type(r.q("type")) + "%");
        }
        String order = switch (or(r.q("sort"), "")) {
            case "capacity_desc" -> "capacity DESC";
            case "capacity_asc" -> "capacity ASC";
            case "name" -> "name ASC";
            default -> "code ASC";
        };
        return db.list("Classroom", (parts.isEmpty() ? "" : "WHERE " + String.join(" AND ", parts)) + " ORDER BY " + order,
            args.toArray()).stream().map(room -> room(room, false)).toList();
    }

    Map<String, Object> room(Map<String, Object> row, boolean admin) {
        var result = pick(row, "id", "name", "block", "floor", "capacity", "code", "imageUrl");
        result.put("type", s(row, "type").replaceFirst("_", " "));
        result.put("location", or(row.get("location"), row.get("block") + " • Room " + row.get("code")));
        result.put("image", or(row.get("imageUrl"), ROOM_IMAGE));
        if (admin) result.put("imageUrl", or(row.get("imageUrl"), ROOM_IMAGE));
        Object amenities = List.of();
        String raw = s(row, "amenities");
        if (truth(raw)) {
            try {
                amenities = raw.startsWith("[") ? web.json.readValue(raw, Object.class)
                    : java.util.Arrays.stream(raw.split(",", -1)).map(String::strip).toList();
            } catch (Exception error) {
                amenities = List.of("Smart Board", "Air Conditioned");
            }
        }
        result.put("amenities", amenities);
        result.put("directions", or(row.get("directions"), "Navigate to " + row.get("block") + ", " + row.get("floor") + ". Look for door plate " + row.get("code") + "."));
        return result;
    }

    Object createClassroom(Req r, boolean admin) {
        var b = r.body();
        String name = or(b.get("name"), "").strip();
        require(!name.isEmpty(), 400, "Classroom name is required");
        try {
            var saved = db.write(() -> {
                String code = or(b.get("code"), "").strip().toUpperCase(Locale.ROOT);
                if (!code.isEmpty()) {
                    var existing = db.first("Classroom", "WHERE code = ?", code);
                    if (existing != null) throw error(409, "A classroom with code \"" + code + "\" already exists (" + existing.get("name") + "). Please choose a unique room code.");
                } else {
                    String base = or(name.replaceAll("[^a-zA-Z0-9]", "").toUpperCase(Locale.ROOT), "ROOM");
                    base = base.substring(0, Math.min(4, base.length()));
                    code = base + "-" + ThreadLocalRandom.current().nextInt(100, 1000);
                    while (db.first("Classroom", "WHERE code = ?", code) != null) code = base + "-" + ThreadLocalRandom.current().nextInt(1000, 10000);
                }
                String block = or(b.get("block"), "Block B");
                return db.insert("Classroom", map("name", name, "code", code, "block", block.strip(),
                    "floor", or(b.get("floor"), "Ground Floor").strip(), "capacity", parseInt(or(b.get("capacity"), "60")),
                    "type", type(or(b.get("type"), "CLASSROOM")), "imageUrl", or(b.get("imageUrl"), ROOM_IMAGE),
                    "location", or(b.get("location"), block + " • Room " + code),
                    "amenities", b.get("amenities") instanceof String ? b.get("amenities") : web.json(truth(b.get("amenities")) ? b.get("amenities") : List.of("Projector", "Air Conditioned")),
                    "directions", or(b.get("directions"), "Navigate to " + block + ", look for " + code + ".")));
            });
            if (admin) web.audit(r, "CLASSROOM_CREATED", "Classroom", saved.get("id"), "Created classroom " + saved.get("name") + " (" + saved.get("code") + ")");
            return r.status(201, room(saved, admin));
        } catch (ApiError error) {
            throw error;
        } catch (DuplicateKeyException error) {
            String code = truth(b.get("code")) ? " \"" + b.get("code") + "\"" : "";
            throw error(409, "A classroom with code" + code + " already exists. Please choose a unique room code.");
        } catch (Exception error) {
            throw error(500, "Failed to save classroom details. Please verify your input.");
        }
    }

    static int parseInt(String value) {
        var match = java.util.regex.Pattern.compile("^[+-]?\\d+").matcher(value.stripLeading());
        if (!match.find()) throw new NumberFormatException(value);
        return Integer.parseInt(match.group());
    }

    static String type(String name) { return name.replaceAll("\\s+", "_").toUpperCase(Locale.ROOT); }

    static void noCache(Req r) {
        r.response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, proxy-revalidate");
        r.response.setHeader("Pragma", "no-cache");
        r.response.setHeader("Expires", "0");
    }
}
