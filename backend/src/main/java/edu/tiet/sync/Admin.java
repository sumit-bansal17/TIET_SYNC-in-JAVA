package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.dao.DuplicateKeyException;

final class Admin {
    private static final String STUDENT_AVATAR = "https://images.unsplash.com/photo-1534528741775-53994a69daeb?w=150&auto=format&fit=crop&q=80";
    private static final String PROFESSOR_AVATAR = "https://images.unsplash.com/photo-1507003211169-0a1dd7228f2d?w=150&auto=format&fit=crop&q=80";
    private static final String BRANCH = "Computer Science & Engineering";
    private final Web web;
    private final Database db;
    private final Schedule schedule;
    private final Directories directories;

    Admin(Web web, Schedule schedule) {
        this.web = web;
        db = web.db;
        this.schedule = schedule;
        directories = new Directories(web);
    }

    void routes() {
        web.route("GET", "/api/students", r -> users(false), "PROFESSOR", "ADMIN");
        for (String base : List.of("/api/admin", "/api")) {
            route("GET", base + "/students", r -> users(false), "Failed to fetch students");
            route("POST", base + "/students", r -> createUser(r, false), "Failed to create student. Please verify the provided details.");
            route("POST", base + "/students/import", this::importStudents, "Failed to import CSV");
            route("DELETE", base + "/students/:id", r -> removeUser(r, false), "Failed to delete student");
            route("POST", base + "/students/:id/reset-password", this::resetPassword, "Failed to reset password");
            route("GET", base + "/professors", r -> users(true), "Failed to fetch professors");
            route("POST", base + "/professors", r -> createUser(r, true), "Failed to add professor. Please check the details and try again.");
            route("DELETE", base + "/professors/:id", r -> removeUser(r, true), "Failed to delete professor");
            route("GET", base + "/classrooms", r -> {
                Directories.noCache(r);
                return db.list("Classroom", "ORDER BY code ASC").stream().map(row -> directories.room(row, true)).toList();
            }, "Failed to fetch classrooms");
            route("POST", base + "/classrooms", r -> {
                Directories.noCache(r);
                return directories.createClassroom(r, true);
            }, "Failed to save classroom details. Please verify your input.");
            route("DELETE", base + "/classrooms/:id", r -> remove(r, "Classroom", "Classroom deleted"), "Failed to delete classroom");
            route("GET", base + "/departments", r -> departments(), "Failed to fetch departments");
            route("POST", base + "/departments", this::createDepartment, "Failed to create department. Please verify the input.");
            route("DELETE", base + "/departments/:id", r -> remove(r, "Department", "Department removed"), "Failed to delete department");
            route("GET", base + "/requests", this::requests, "Failed to fetch admin requests");
            route("PATCH", base + "/requests/:id/override-cancel", this::overrideCancel, "Failed to override-cancel request");
            route("GET", base + "/timetables/:userId", r -> map("userId", r.p("userId"), "timeSlots", Schedule.SLOTS,
                "entries", schedule.entries(r.p("userId"))), "Failed to fetch timetable");
            route("PUT", base + "/timetables/:userId", this::replaceTimetable, "Failed to update user timetable");
            route("GET", base + "/audit-logs", r -> db.list("AuditLog", "ORDER BY \"createdAt\" DESC LIMIT 100"), "Failed to fetch audit logs");
            route("POST", base + "/system/reset", r -> success("Database reset and seeded state preserved."), "Failed to reset system");
            for (String method : List.of("PUT", "PATCH")) {
                route(method, base + "/students/:id", r -> updateUser(r, false), "Failed to update student");
                route(method, base + "/professors/:id", r -> updateUser(r, true), "Failed to update professor");
                route(method, base + "/classrooms/:id", this::updateClassroom, "Failed to update classroom. Please verify the input details.");
                route(method, base + "/departments/:id", this::updateDepartment, "Failed to update department");
            }
        }
    }

    private void route(String method, String path, Handler handler, String failure) {
        web.route(method, path, r -> {
            try { return handler.handle(r); }
            catch (ApiError error) { throw error; }
            catch (Exception error) {
                LOG.warn(failure, error);
                throw error(500, failure);
            }
        }, "ADMIN");
    }

    private List<Map<String, Object>> users(boolean professor) {
        return db.list("User", "WHERE role = ? AND status = 'ACTIVE' ORDER BY \"createdAt\" DESC", professor ? "PROFESSOR" : "STUDENT")
            .stream().map(row -> professor ? directories.professorCard(row, true) : student(row)).toList();
    }

    private Map<String, Object> student(Map<String, Object> user) {
        var row = pick(user, "id", "email", "name", "avatarUrl", "status", "createdAt");
        var profile = web.accounts.studentProfile(user.get("id"));
        var values = profile == null ? Map.<String, Object>of() : profile;
        row.putAll(map("role", "student", "avatar", user.get("avatarUrl"), "profile",
            map("rollNo", or(values.get("rollNo"), ""), "branch", or(values.get("branch"), ""), "year", or(values.get("year"), "3rd Year"))));
        return row;
    }

    private Object createUser(Req r, boolean professor) {
        var b = r.body();
        require(truth(b.get("name")) && truth(b.get("email")), 400, professor ? "Name and email required" : "Name and email are required");
        String email = s(b, "email").strip().toLowerCase(Locale.ROOT);
        String name = s(b, "name").strip();
        String hash = Accounts.hash(or(b.get("password"), "demo123"), 10);
        var row = db.write(() -> {
            require(web.accounts.findEmail(email) == null, 409, "A user with email \"" + email + "\" already exists.");
            if (professor) {
                String code = uniqueProfileValue("ProfessorProfile", "teacherCode", or(b.get("teacherCode"), "").strip(),
                    "A faculty member with teacher code \"%s\" already exists.", "TCH-");
                var department = department(or(b.get("department"), "CSED"));
                var user = insertUser(name, email, hash, true);
                db.insert("ProfessorProfile", map("userId", user.get("id"), "teacherCode", code, "departmentId", department.get("id"),
                    "designation", or(b.get("designation"), "ASSISTANT"), "officeLocation", or(b.get("officeLocation"), "Block C, Faculty Wing"),
                    "bio", or(b.get("bio"), "Faculty member."), "researchAreas", or(b.get("research"), "Academic Research"), "isOnline", true));
                return directories.professorCard(user, true);
            }
            String roll = uniqueProfileValue("StudentProfile", "rollNo", or(b.get("rollNo"), "").strip(),
                "A student with roll number \"%s\" already exists.", "10230");
            var user = insertStudent(name, email, hash, roll, or(b.get("branch"), BRANCH).strip(),
                or(b.get("year"), "3rd Year (Batch 2023-2027)").strip());
            return student(user);
        });
        String code = s(object(row.get("profile")), professor ? "teacherCode" : "rollNo");
        web.audit(r, professor ? "PROFESSOR_ADDED" : "STUDENT_ADDED", professor ? "Professor" : "Student", row.get("id"),
            (professor ? "Added new professor " : "Added student ") + row.get("name") + " (" + code + ")");
        return r.status(201, row);
    }

    private Map<String, Object> insertUser(String name, String email, String hash, boolean professor) {
        return db.insert("User", map("name", name, "email", email, "passwordHash", hash, "role", professor ? "PROFESSOR" : "STUDENT",
            "avatarUrl", professor ? PROFESSOR_AVATAR : STUDENT_AVATAR, "status", "ACTIVE"));
    }

    private Map<String, Object> insertStudent(String name, String email, String hash, String roll, String branch, String year) {
        var user = insertUser(name, email, hash, false);
        db.insert("StudentProfile", map("userId", user.get("id"), "rollNo", roll, "branch", branch, "year", year));
        return user;
    }

    private String uniqueProfileValue(String table, String column, String value, String message, String prefix) {
        String query = "WHERE " + Database.quote(column) + " = ?";
        if (!value.isEmpty()) {
            require(db.first(table, query, value) == null, 409, message.formatted(value));
            return value;
        }
        if (prefix.equals("TCH-")) {
            String candidate = prefix + String.format(Locale.ROOT, "%04d", System.currentTimeMillis() % 10000);
            if (db.first(table, query, candidate) == null) return candidate;
        }
        String candidate;
        do { candidate = prefix + ThreadLocalRandom.current().nextInt(1000, 10000); }
        while (db.first(table, query, candidate) != null);
        return candidate;
    }

    private Object updateUser(Req r, boolean professor) {
        String id = r.p("id");
        var body = r.body();
        var profile = object(body.get("profile"));
        return db.write(() -> {
            var old = professor ? web.accounts.professorProfile(id) : web.accounts.studentProfile(id);
            require(old != null, 500, professor ? "Failed to update professor" : "Failed to update student");
            var userFields = truthy(body, "name");
            if (truth(body.get("email"))) userFields.put("email", s(body, "email").toLowerCase(Locale.ROOT));
            var fields = map();
            for (String key : professor ? List.of("designation", "officeLocation", "teacherCode", "bio", "research")
                : List.of("rollNo", "branch", "year")) {
                String value = or(body.get(key), s(profile, key));
                if (truth(value)) fields.put(key.equals("research") ? "researchAreas" : key, value);
            }
            if (professor) {
                String department = or(body.get("department"), s(profile, "department"));
                if (truth(department)) fields.put("departmentId", department(department).get("id"));
            }
            var user = db.update("User", id, userFields);
            db.update(professor ? "ProfessorProfile" : "StudentProfile", old.get("id"), fields);
            return professor ? directories.professorCard(user, true) : student(user);
        });
    }

    private Object removeUser(Req r, boolean professor) {
        String id = r.p("id");
        String label = professor ? "Professor" : "Student";
        var pending = new ArrayList<Map<String, Object>>();
        boolean soft = db.write(() -> {
            var user = db.get("User", id);
            require(user != null && eq(user.get("role"), label.toUpperCase(Locale.ROOT)), 404, label + " not found");
            String column = professor ? "\"professorId\"" : "\"studentId\"";
            boolean history = db.number("SELECT COUNT(*) FROM \"MeetingRequest\" WHERE " + column + " = ?", id) != 0;
            if (!history) {
                db.delete("User", id);
                return false;
            }
            db.update("User", id, map("status", "INACTIVE"));
            if (professor) {
                pending.addAll(db.list(Meetings.TABLE, "WHERE \"professorId\" = ? AND status = 'PENDING'", id));
                for (var meeting : pending) {
                    db.update(Meetings.TABLE, meeting.get("id"), map("status", "CANCELLED", "professorRemark", "Faculty member is no longer available."));
                }
            }
            return true;
        });
        if (professor) {
            for (var meeting : pending) {
                web.notify(meeting.get("studentId"), "REQUEST", "Consultation Cancelled",
                    "Your pending consultation request was cancelled because the faculty member was deactivated.", "/requests");
            }
            web.audit(r, soft ? "PROFESSOR_DEACTIVATED" : "PROFESSOR_DELETED", "Professor", id,
                soft ? "Soft-deleted professor #" + id + " due to existing request history" : "Hard-deleted professor #" + id + " (no request history)");
        }
        return map("success", true, "mode", soft ? "soft-deleted" : "hard-deleted",
            "message", soft ? label + " deactivated (history preserved)." : professor ? "Professor completely removed." : "Student deleted");
    }

    private Object importStudents(Req r) {
        Object data = r.body().get("csvData");
        require(truth(data), 400, "CSV data string required");
        if (!(data instanceof String csv)) throw error(500, "Failed to import CSV");
        String hash = Accounts.hash("demo123", 10);
        var created = db.write(() -> {
            var rows = new ArrayList<Map<String, Object>>();
            for (String line : csv.strip().split("\\R")) {
                var parts = Arrays.stream(line.split(",", -1)).map(String::strip).toList();
                if (parts.size() < 2 || parts.get(0).isEmpty() || parts.get(1).isEmpty()) continue;
                String name = parts.get(0);
                String email = parts.get(1).toLowerCase(Locale.ROOT);
                if (name.equalsIgnoreCase("name") && email.equals("email") || web.accounts.findEmail(email) != null) continue;
                String roll = parts.size() > 2 ? parts.get(2) : "";
                if (!truth(roll)) roll = uniqueProfileValue("StudentProfile", "rollNo", "", "", "10230");
                String branch = parts.size() > 3 ? or(parts.get(3), BRANCH) : BRANCH;
                rows.add(student(insertStudent(name, email, hash, roll, branch, "3rd Year")));
            }
            return rows;
        });
        web.audit(r, "STUDENTS_CSV_IMPORT", "Student", null, "Batch imported " + created.size() + " students via CSV");
        return map("count", created.size(), "students", created);
    }

    private Object resetPassword(Req r) {
        var user = db.update("User", r.p("id"), map("passwordHash", Accounts.hash("demo123", 10)));
        require(user != null, 500, "Failed to reset password");
        return success("Password reset to \"demo123\"");
    }

    private Object updateClassroom(Req r) {
        String id = r.p("id");
        var b = r.body();
        try {
            return db.write(() -> {
                String code = or(b.get("code"), "").strip().toUpperCase(Locale.ROOT);
                var fields = truthy(b, "imageUrl", "location", "directions", "amenities");
                if (truth(code)) {
                    var conflict = db.first("Classroom", "WHERE code = ? AND id <> ?", code, id);
                    require(conflict == null, 409, "Room code \"" + code + "\" is already in use"
                        + (conflict == null ? "." : " by classroom \"" + conflict.get("name") + "\"."));
                    fields.put("code", code);
                }
                for (String key : List.of("name", "block", "floor")) if (truth(b.get(key))) fields.put(key, s(b, key).strip());
                if (b.containsKey("capacity")) fields.put("capacity", Directories.parseInt(s(b, "capacity")));
                if (truth(b.get("type"))) fields.put("type", Directories.type(s(b, "type")));
                if (fields.containsKey("amenities") && !(fields.get("amenities") instanceof String)) fields.put("amenities", web.json(fields.get("amenities")));
                var row = db.update("Classroom", id, fields);
                require(row != null, 500, "Failed to update classroom. Please verify the input details.");
                return directories.room(row, true);
            });
        } catch (DuplicateKeyException error) {
            String code = truth(b.get("code")) ? " \"" + b.get("code") + "\"" : "";
            throw error(409, "Room code" + code + " is already in use by another classroom.");
        }
    }

    private Object remove(Req r, String table, String message) {
        if (!db.delete(table, r.p("id"))) throw new IllegalStateException("Missing " + table);
        return success(message);
    }

    private Map<String, Object> department(String name) {
        var dept = db.first("Department", "WHERE name = ?", name);
        return dept == null ? db.insert("Department", map("name", name)) : dept;
    }

    private Object departments() {
        return db.query("""
            SELECT d.*, (SELECT COUNT(*) FROM "ProfessorProfile" p WHERE p."departmentId" = d.id) AS "professorsCount"
            FROM "Department" d ORDER BY d.name ASC
            """).stream().map(dept -> {
                String name = s(dept, "name");
                dept.put("fullName", or(dept.get("fullName"), name));
                dept.put("code", or(dept.get("code"), shortCode(name).toUpperCase(Locale.ROOT)));
                return dept;
            }).toList();
    }

    private Object createDepartment(Req r) {
        var body = r.body();
        String name = or(body.get("name"), "").strip();
        require(!name.isEmpty(), 400, "Department name required");
        try {
            return db.write(() -> {
                require(db.first("Department", "WHERE name = ?", name) == null, 409, "Department \"" + name + "\" already exists.");
                return r.status(201, db.insert("Department", map("name", name, "fullName", or(body.get("fullName"), name).strip(),
                    "code", or(body.get("code"), shortCode(name)).strip().toUpperCase(Locale.ROOT))));
            });
        } catch (DuplicateKeyException error) {
            throw error(409, "A department with this name already exists.");
        }
    }

    private Object updateDepartment(Req r) {
        var row = db.update("Department", r.p("id"), truthy(r.body(), "name", "fullName", "code"));
        require(row != null, 500, "Failed to update department");
        return row;
    }

    private Object requests(Req r) {
        var parts = new ArrayList<String>();
        var values = new ArrayList<Object>();
        for (String field : List.of("professorId", "studentId", "status")) {
            String value = r.q(field);
            if (!truth(value) || field.equals("status") && value.equals("all")) continue;
            parts.add(Database.quote(field) + " = ?");
            values.add(field.equals("status") ? value.toUpperCase(Locale.ROOT) : value);
        }
        return db.list(Meetings.TABLE, (parts.isEmpty() ? "" : "WHERE " + String.join(" AND ", parts)) + " ORDER BY \"createdAt\" DESC",
            values.toArray()).stream().map(meeting -> {
                var student = db.get("User", meeting.get("studentId"));
                var professor = db.get("User", meeting.get("professorId"));
                var profile = web.accounts.studentProfile(meeting.get("studentId"));
                var result = pick(meeting, "id", "studentId", "professorId", "date", "timeSlot", "reason", "professorRemark", "createdAt");
                result.putAll(map("studentName", student.get("name"), "professorName", professor.get("name"), "type", meeting.get("meetingType"),
                    "status", s(meeting, "status").toLowerCase(Locale.ROOT)));
                if (profile != null) result.put("studentRoll", profile.get("rollNo"));
                return result;
            }).toList();
    }

    private Object overrideCancel(Req r) {
        Object reason = r.body().get("reason");
        var row = db.write(() -> db.update(Meetings.TABLE, r.p("id"), map("status", "CANCELLED", "professorRemark",
            "Admin Override: " + or(reason, "Cancelled by Academic Administration"))));
        require(row != null, 500, "Failed to override-cancel request");
        web.notify(row.get("studentId"), "REQUEST", "Meeting Cancelled by Admin",
            "Your consultation request #" + r.p("id") + " was cancelled by administrator: " + or(reason, "Administrative reschedule"), "/requests");
        web.audit(r, "ADMIN_REQUEST_OVERRIDE_CANCEL", "MeetingRequest", r.p("id"),
            "Admin cancelled request #" + r.p("id") + ": " + (r.body().containsKey("reason") ? reason : "undefined"));
        for (String role : List.of("student", "professor")) {
            var user = db.get("User", row.get(role + "Id"));
            if (user != null) user.remove("passwordHash");
            row.put(role, user);
        }
        return map("success", true, "request", row);
    }

    private Object replaceTimetable(Req r) {
        Object entries = r.body().get("entries");
        require(entries instanceof List, 400, "entries array required");
        String user = r.p("userId");
        var created = schedule.replace(user, array(entries), "Class");
        web.audit(r, "ADMIN_TIMETABLE_UPDATE", "Timetable", user,
            "Admin replaced timetable for user " + user + " with " + created.size() + " entries");
        return map("success", true, "count", created.size(), "entries", created);
    }

    private static Map<String, Object> truthy(Map<String, Object> source, String... keys) {
        var result = map();
        for (String key : keys) if (truth(source.get(key))) result.put(key, source.get(key));
        return result;
    }

    private static String shortCode(String name) { return name.substring(0, Math.min(3, name.length())); }
}
